#include "core/native_api.h"

#include <sys/mman.h>

#include <new>

#include <yukiplt.h>

#include <algorithm>
#include <functional>
#include <list>
#include <memory>
#include <mutex>
#include <utility>

#include "common/logging.h"
#include "elf/elf_image.h"
#include "elf/symbol_cache.h"

/**
 * @file native_api.cpp
 * @brief Implementation of the native module loading and API provisioning system.
 */

using lsplant::operator""_sym;
/*
 * ===========================================================================================
 * LSPLANT HOOKING DSL (DOMAIN SPECIFIC LANGUAGE) DOCUMENTATION
 * ===========================================================================================
 *
 * This source file utilizes the 'lsplant' library, which implements a C++20 Hooking DSL.
 * Unlike traditional C-style hooking (which relies on void* casting, manual trampolines,
 * and global function pointers), this DSL uses compile-time metaprogramming to ensure
 * type safety and encapsulate hooking logic.
 *
 * -------------------------------------------------------------------------------------------
 * 1. SYNTAX ANATOMY
 * -------------------------------------------------------------------------------------------
 * The hooking syntax follows this pattern:
 *    "SYMBOL_NAME"_sym .hook ->* [] <auto backup> (args...) { ...body... };
 *
 *  A. "SYMBOL_NAME"_sym
 *     - This is a C++ User-Defined Literal (UDL). It converts the string literal into a
 *       compile-time 'Symbol' type.
 *     - For C++ mangled names (common in Android system libs), you must provide the full
 *       mangled signature (e.g., "__dl__Z9do_dlopen...").
 *
 *  B. Multi-Architecture Support (| Operator)
 *     - Android often requires different symbol names for 32-bit (ARM) and 64-bit (ARM64).
 *     - The DSL supports the pipe operator '|' to select the correct symbol at compile time:
 *       ("Sym32"_sym | "Sym64"_sym)
 *
 *  C. .hook ->*
 *     - '.hook' accesses the hook injection mechanism.
 *     - '->*' (Member Pointer Operator) is overloaded to bind the symbol to the lambda.
 *
 *  D. The Template Lambda (The Replacement)
 *     - Syntax: [] <lsplant::Backup auto backup> (Type arg1, Type arg2...) { ... }
 *     - This is a C++20 Template Lambda.
 *     - 'backup': Represents the ORIGINAL function (trampoline).
 *                 You call this to execute the original system logic.
 *     - 'args...': Must match the signature of the target function exactly.
 *
 * -------------------------------------------------------------------------------------------
 * 2. EXAMPLE USAGE
 * -------------------------------------------------------------------------------------------
 * inline static auto my_hook =
 *     "__open"_sym.hook ->* []<auto backup>(const char* path, int flags) {
 *         // 1. Pre-processing (Before original)
 *         LOGD("Opening file: %s", path);
 *
 *         // 2. Call Original (The "Backup")
 *         int result = backup(path, flags);
 *
 *         // 3. Post-processing (After original)
 *         return result;
 *     };
 *
 * -------------------------------------------------------------------------------------------
 * 3. REGISTRATION
 * -------------------------------------------------------------------------------------------
 * Defining the hook variable does not apply it.
 * You must pass the variable to the HookHandler to modify memory: handler(my_hook).
 * ===========================================================================================
 */

namespace vector::native {

namespace {
// Mutex to protect access to the global module lists.
std::mutex g_module_registry_mutex;
// List of callback functions provided by loaded native modules.
std::list<NativeOnModuleLoaded> g_module_loaded_callbacks;
// List of native library filenames that are registered as modules.
std::list<std::string> g_module_native_libs;

struct LoadFrame {
    static thread_local const LoadFrame *current;
    const LoadFrame *previous;
    void *handle;
    NativeOnModuleLoaded callback;

    explicit LoadFrame(void *handle, NativeOnModuleLoaded callback = nullptr)
        : previous(std::exchange(current, this)), handle(handle), callback(callback) {}

    ~LoadFrame() { current = previous; }

    static bool Contains(void *handle, NativeOnModuleLoaded callback = nullptr) {
        for (auto frame = current; frame; frame = frame->previous) {
            if (frame->handle == handle && (callback == nullptr || frame->callback == callback)) return true;
        }
        return false;
    }
};

thread_local const LoadFrame *LoadFrame::current = nullptr;

// A smart pointer to a memory page that will hold the NativeAPIEntries struct.
std::unique_ptr<void, std::function<void(void *)>> g_api_page(
    mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_ANONYMOUS | MAP_PRIVATE, -1, 0), [](void *ptr) {
        if (ptr != MAP_FAILED) {
            munmap(ptr, 4096);
        }
    });
}  // namespace

// Each opaque handle owns YukiPLT recovery state until unhook consumes it.
struct PltHookOwner {
    yukiplt_c_handle handle{};
};

namespace {

int HookPlt(const char *image, const char *symbol, void *replace, void **backup,
            void **out_handle) {
    if (image == nullptr || symbol == nullptr || symbol[0] == '\0' || replace == nullptr ||
        out_handle == nullptr || *out_handle != nullptr || backup == out_handle) {
        return YUKIPLT_C_INVALID_ARGUMENT;
    }

    auto *owner = new (std::nothrow) PltHookOwner{};
    if (owner == nullptr) return YUKIPLT_C_OUT_OF_MEMORY;

    yukiplt_c_image target{};
    yukiplt_c_error error = yukiplt_c_image_from_soname(image, &target);
    if (error.code == YUKIPLT_C_SUCCESS) {
        const yukiplt_c_selector selector = YUKIPLT_C_SELECTOR(symbol);
        error = yukiplt_c_hook(&target, &selector, replace, backup, &owner->handle, nullptr);
    }

    // INDETERMINATE still owns recovery state; never discard that token.
    if (owner->handle.token != 0) {
        *out_handle = owner;
    } else {
        delete owner;
    }

    if (error.code != YUKIPLT_C_SUCCESS) {
        LOGE("YukiPLT PLT hook failed for {}:{}: {}", image, symbol,
             yukiplt_c_error_name(error.code));
    }
    return static_cast<int>(error.code);
}

int UnhookPlt(void **opaque_handle) {
    if (opaque_handle == nullptr || *opaque_handle == nullptr) {
        return YUKIPLT_C_INVALID_ARGUMENT;
    }

    auto *owner = static_cast<PltHookOwner *>(*opaque_handle);
    const yukiplt_c_error error = yukiplt_c_unhook(&owner->handle, nullptr, 0);
    // Success and IMAGE_INVALIDATED consume the token. All other failures retain it for retry.
    if (owner->handle.token == 0) {
        delete owner;
        *opaque_handle = nullptr;
    }

    if (error.code != YUKIPLT_C_SUCCESS) {
        LOGE("YukiPLT PLT unhook failed: {}", yukiplt_c_error_name(error.code));
    }
    return static_cast<int>(error.code);
}

}  // namespace

// The read-only, statically available Native API entry points for modules.
const NativeAPIEntries *g_native_api_entries = nullptr;

/**
 * @brief Initializes the Native API entries struct and makes it read-only.
 */
void InitializeApiEntries() {
    if (g_api_page.get() == MAP_FAILED) {
        LOGF("Failed to allocate memory for native API entries.");
        LOGD("Release the memory page pointer %p", g_api_page.release());
        return;
    }
    auto *entries = new (g_api_page.get()) NativeAPIEntries{
        .version = 3,
        .hookFunc = &HookInline,
        .unhookFunc = &UnhookInline,
        .hookPltFunc = &HookPlt,
        .unhookPltFunc = &UnhookPlt,
    };
    if (mprotect(g_api_page.get(), 4096, PROT_READ) != 0) {
        PLOGE("Failed to mprotect API page to read-only");
    }
    g_native_api_entries = entries;
    LOGI("Native API entries initialized and protected.");
}

void RegisterNativeLib(const std::string &library_name) {
    static bool is_initialized = []() {
        InitializeApiEntries();
        return InstallNativeAPI(lsplant::InitInfo{
            .inline_hooker =
                [](void *target, void *replacement) {
                    void *backup = nullptr;
                    return HookInline(target, replacement, &backup) == 0 ? backup : nullptr;
                },
            .art_symbol_resolver =
                [](auto symbol) {
                    // LSPlant retains this resolver for the process lifetime; keep one shared
                    // cache handle rather than incrementing its reference count for every lookup.
                    static const auto linker = ElfSymbolCache::GetLinker();
                    return linker ? linker->getSymbAddress(symbol) : nullptr;
                },
        });
    }();

    if (!is_initialized) {
        LOGE("Cannot register module '{}' because native API failed to initialize.",
             library_name.c_str());
        return;
    }

    std::lock_guard<std::mutex> lock(g_module_registry_mutex);
    // The list is walked on every dlopen in the process and never shrinks - there is no
    // unregistration, and hot reload records a module's names again for each new generation - so
    // without this it grows without bound and every dlopen pays for the duplicates.
    if (std::find(g_module_native_libs.begin(), g_module_native_libs.end(), library_name) !=
        g_module_native_libs.end()) {
        LOGD("Native module library '{}' is already registered.", library_name.c_str());
        return;
    }
    g_module_native_libs.push_back(library_name);
    LOGD("Native module library '{}' has been registered.", library_name.c_str());
}

bool HasEnding(std::string_view fullString, std::string_view ending) {
    if (fullString.length() >= ending.length()) {
        return (fullString.compare(fullString.length() - ending.length(), std::string_view::npos,
                                   ending) == 0);
    }
    return false;
}

inline static auto do_dlopen_hook =
    "__dl__Z9do_dlopenPKciPK17android_dlextinfoPKv"_sym.hook->*
    []<lsplant::Backup auto backup>(const char *name, int flags, const void *extinfo,
                                    const void *caller_addr) static -> void * {
    void *handle = backup(name, flags, extinfo, caller_addr);
    const std::string lib_name = (name != nullptr) ? name : "null";
    LOGV("do_dlopen hook triggered for library: '{}'", lib_name.c_str());

    if (handle == nullptr) return nullptr;

    const bool reentered = LoadFrame::Contains(handle);
    LoadFrame load_frame(handle);
    // A nested dlopen of the same handle must not replay any module callback.
    if (reentered) return handle;

    std::unique_lock lock(g_module_registry_mutex);
    NativeOnModuleLoaded new_callback = nullptr;
    if (std::any_of(g_module_native_libs.begin(), g_module_native_libs.end(),
                    [&](std::string_view module_lib) { return HasEnding(lib_name, module_lib); })) {
        lock.unlock();
        LOGI("Detected registered native module being loaded: '{}'", lib_name.c_str());
        if (void *init_sym = dlsym(handle, "native_init")) {
            new_callback = reinterpret_cast<NativeInit>(init_sym)(g_native_api_entries);
        } else {
            LOGW("Library '{}' matches a module name but does not export 'native_init'.",
                 lib_name.c_str());
        }
        lock.lock();
        if (new_callback) {
            g_module_loaded_callbacks.push_back(new_callback);
        }
    }
    const auto callbacks = g_module_loaded_callbacks;
    lock.unlock();

    if (new_callback) {
        LOGI("Initialized native module '{}' and registered its callback.", lib_name.c_str());
    }

    for (const auto &callback : callbacks) {
        if (LoadFrame::Contains(handle, callback)) continue;
        LoadFrame frame(handle, callback);
        callback(name, handle);
    }

    return handle;
};

bool InstallNativeAPI(const lsplant::HookHandler &handler) { return handler(do_dlopen_hook); }

}  // namespace vector::native
