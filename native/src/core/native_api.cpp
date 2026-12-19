#include "core/native_api.h"

#include <sys/mman.h>

#include <new>

#include <yukiplt.h>

#include <algorithm>
#include <functional>
#include <list>
#include <memory>
#include <mutex>

#include "common/logging.h"
#include "elf/elf_image.h"
#include "elf/symbol_cache.h"

using lsplant::operator""_sym;

namespace vector::native {

namespace {
std::mutex g_module_registry_mutex;
std::list<NativeOnModuleLoaded> g_module_loaded_callbacks;
std::list<std::string> g_module_native_libs;

std::unique_ptr<void, std::function<void(void *)>> g_api_page(
    mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_ANONYMOUS | MAP_PRIVATE, -1, 0), [](void *ptr) {
        if (ptr != MAP_FAILED) munmap(ptr, 4096);
    });
}  // namespace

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

const NativeAPIEntries *g_native_api_entries = nullptr;

void InitializeApiEntries() {
    if (g_api_page.get() == MAP_FAILED) {
        LOGF("Failed to allocate memory for native API entries.");
        LOGD("Release the memory page pointer %p", g_api_page.release());
        return;
    }
    auto *entries = new (g_api_page.get()) NativeAPIEntries{
        .version = 4,
        .hookFunc = &HookInline,
        .unhookFunc = &UnhookInline,
        .hookPltFunc = &HookPlt,
        .unhookPltFunc = &UnhookPlt,
        .hookWithTokenFunc = &HookInlineWithToken,
        .unhookWithTokenFunc = &UnhookInlineToken,
    };
    if (mprotect(g_api_page.get(), 4096, PROT_READ) != 0) {
        PLOGE("Failed to mprotect API page to read-only");
    }
    g_native_api_entries = entries;
    LOGI("Native API entries v4 initialized and protected.");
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
        return fullString.compare(fullString.length() - ending.length(), std::string_view::npos,
                                  ending) == 0;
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

    std::lock_guard<std::mutex> lock(g_module_registry_mutex);
    for (std::string_view module_lib : g_module_native_libs) {
        if (HasEnding(lib_name, module_lib)) {
            LOGI("Detected registered native module being loaded: '{}'", lib_name.c_str());
            void *init_sym = dlsym(handle, "native_init");
            if (init_sym == nullptr) {
                LOGW("Library '{}' matches a module name but does not export 'native_init'.",
                     lib_name.c_str());
                break;
            }
            auto native_init = reinterpret_cast<NativeInit>(init_sym);
            if (auto callback = native_init(g_native_api_entries)) {
                g_module_loaded_callbacks.push_back(callback);
                LOGI("Initialized native module '{}' and registered its callback.", lib_name.c_str());
            }
            break;
        }
    }
    for (const auto &callback : g_module_loaded_callbacks) callback(name, handle);
    return handle;
};

bool InstallNativeAPI(const lsplant::HookHandler &handler) { return handler(do_dlopen_hook); }

}  // namespace vector::native
