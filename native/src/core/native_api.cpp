#include "core/native_api.h"

#include <sys/mman.h>
#include <android/dlext.h>

#include <new>
#include <vector>
#include <condition_variable>
#include <thread>
#include <link.h>
#include <string_view>

#include <yukiplt.h>

#include <algorithm>
#include <functional>
#include <list>
#include <memory>
#include <mutex>
#include <unordered_map>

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
struct NativeModuleCallbackEntry {
    NativeOnModuleLoaded callback{};
    uintptr_t owner_load_bias{};
};
using ModuleCallbackSnapshot = std::vector<NativeModuleCallbackEntry>;
std::shared_ptr<const ModuleCallbackSnapshot> g_module_loaded_callbacks =
    std::make_shared<const ModuleCallbackSnapshot>();

// Match registered libraries before the original linker call and apply RTLD_NODELETE.
std::list<std::string> g_module_native_libs;
struct ModuleInitialization {
    enum class State : uint8_t { kInitializing, kComplete };
    State state{State::kInitializing};
    std::thread::id owner;
};
// Load bias is stable while RTLD_NODELETE is set; opaque dlopen handles may be reused.
std::unordered_map<uintptr_t, ModuleInitialization> g_module_initializations;
std::condition_variable g_module_initialization_cv;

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
    enum class Kind : uint8_t { kYukiPlt, kInline };
    Kind kind{Kind::kYukiPlt};
    yukiplt_c_handle handle{};
    void *inline_target{};
    void *loader_handle{};  // Pins the image/dependency graph for an inline fallback.
};

std::mutex g_plt_rules_mutex;
yukiplt_c_rules g_plt_rules{};
std::atomic<bool> g_plt_rules_initialized{false};
std::atomic<bool> g_plt_rules_suspended{false};
thread_local bool g_refreshing_plt_rules = false;

bool EnsurePltRules() {
    if (g_plt_rules_initialized.load(std::memory_order_relaxed)) return true;
    if (!yukiplt_c_has_feature(YUKIPLT_C_FEATURE_RULES)) return false;
    const yukiplt_c_error error = yukiplt_c_rules_create(&g_plt_rules);
    if (error.code != YUKIPLT_C_SUCCESS) {
        LOGE("YukiPLT RuleSet creation failed: {}", yukiplt_c_error_name(error.code));
        return false;
    }
    g_plt_rules_initialized.store(true, std::memory_order_release);
    return true;
}

void DestroyRuleReport(yukiplt_c_rule_report *report) {
    if (report != nullptr && report->token != 0) {
        const yukiplt_c_error error = yukiplt_c_rule_report_destroy(report);
        if (error.code != YUKIPLT_C_SUCCESS)
            LOGE("YukiPLT rule report destruction failed: {}", yukiplt_c_error_name(error.code));
    }
}

void LogRuleReport(const char *operation, const yukiplt_c_error &result,
                   yukiplt_c_rule_report *report) {
    if (report == nullptr || report->token == 0) return;
    yukiplt_c_rule_report_info info{};
    const yukiplt_c_error query = yukiplt_c_rule_report_get_info(report, &info);
    if (query.code == YUKIPLT_C_SUCCESS) {
        if (info.summary.failed != 0 || info.summary.retained != 0) {
            LOGW("YukiPLT rules {}: attempted={} succeeded={} failed={} retained={}",
                 operation, info.summary.attempted, info.summary.succeeded,
                 info.summary.failed, info.summary.retained);
        } else {
            LOGD("YukiPLT rules {}: attempted={} succeeded={} failed={} retained={}",
                 operation, info.summary.attempted, info.summary.succeeded,
                 info.summary.failed, info.summary.retained);
        }
        if (info.preparation_error.code != YUKIPLT_C_SUCCESS)
            LOGW("YukiPLT rules {} preparation: {} (errno={})", operation,
                 yukiplt_c_error_name(info.preparation_error.code),
                 info.preparation_error.sys_errno);
        if (info.operation_error.code != YUKIPLT_C_SUCCESS)
            LOGW("YukiPLT rules {} operation: {} (errno={})", operation,
                 yukiplt_c_error_name(info.operation_error.code),
                 info.operation_error.sys_errno);
    } else {
        LOGW("YukiPLT rules {} report query failed: {}", operation,
             yukiplt_c_error_name(query.code));
    }
    if (result.code != YUKIPLT_C_SUCCESS)
        LOGW("YukiPLT rules {} returned: {} (errno={})", operation,
             yukiplt_c_error_name(result.code), result.sys_errno);
    DestroyRuleReport(report);
}

bool SupportsFunctionImports(uint32_t sources, uint32_t types) {
    if (!yukiplt_c_has_feature(YUKIPLT_C_FEATURE_FUNCTION_IMPORTS)) return false;
    if ((types & YUKIPLT_C_TYPE_GLOB_DAT) != 0 && !YUKIPLT_HAS_GLOB_DAT) return false;
    constexpr uint32_t rel_sources = YUKIPLT_C_SOURCE_REL | YUKIPLT_C_SOURCE_ANDROID_REL;
    return (sources & rel_sources) == 0 ||
           yukiplt_c_has_feature(YUKIPLT_C_FEATURE_REL_IMPORTS);
}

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

int HookPltFunction(const char *image, const char *symbol, void *replace, void **backup,
                    uint32_t sources, uint32_t types, void **out_handle) {
    if (image == nullptr || image[0] == '\0' || symbol == nullptr || symbol[0] == '\0' ||
        replace == nullptr || out_handle == nullptr || *out_handle != nullptr ||
        backup == out_handle || sources == 0 || types == 0) return YUKIPLT_C_INVALID_ARGUMENT;
    if (!SupportsFunctionImports(sources, types)) return YUKIPLT_C_UNSUPPORTED_FORMAT;

    auto *owner = new (std::nothrow) PltHookOwner{};
    if (owner == nullptr) return YUKIPLT_C_OUT_OF_MEMORY;
    yukiplt_c_image target{};
    yukiplt_c_error error = yukiplt_c_image_from_soname(image, &target);
    if (error.code == YUKIPLT_C_SUCCESS) {
        yukiplt_c_function_selector selector = YUKIPLT_C_FUNCTION_SELECTOR(symbol);
        selector.sources = sources;
        selector.types = types;
        error = yukiplt_c_hook_function(&target, &selector, replace, backup, &owner->handle, nullptr);
    }
    if (owner->handle.token != 0) *out_handle = owner;
    else delete owner;
    if (error.code != YUKIPLT_C_SUCCESS)
        LOGE("YukiPLT function-import hook failed for {}:{}: {}", image, symbol,
             yukiplt_c_error_name(error.code));
    return static_cast<int>(error.code);
}

int HookPltBatch(const char *image, const NativePltBatchRequest *requests, size_t count,
                 void **out_handle) {
    if (image == nullptr || image[0] == '\0' || requests == nullptr || count == 0 || count > 64 ||
        out_handle == nullptr || *out_handle != nullptr) return YUKIPLT_C_INVALID_ARGUMENT;
    std::vector<yukiplt_c_function_request> batch;
    try {
        batch.reserve(count);
        for (size_t i = 0; i < count; ++i) {
            const auto &request = requests[i];
            if (request.symbol == nullptr || request.symbol[0] == '\0' || request.replace == nullptr ||
                request.backup == out_handle || request.relocationSources == 0 ||
                request.relocationTypes == 0)
                return YUKIPLT_C_INVALID_ARGUMENT;
            if (!SupportsFunctionImports(request.relocationSources, request.relocationTypes))
                return YUKIPLT_C_UNSUPPORTED_FORMAT;
            yukiplt_c_function_request item{};
            item.target = YUKIPLT_C_FUNCTION_SELECTOR(request.symbol);
            item.target.sources = request.relocationSources;
            item.target.types = request.relocationTypes;
            item.replacement = request.replace;
            item.out_original = request.backup;
            batch.push_back(item);
        }
    } catch (const std::bad_alloc &) {
        return YUKIPLT_C_OUT_OF_MEMORY;
    }

    auto *owner = new (std::nothrow) PltHookOwner{};
    if (owner == nullptr) return YUKIPLT_C_OUT_OF_MEMORY;
    yukiplt_c_image target{};
    yukiplt_c_error error = yukiplt_c_image_from_soname(image, &target);
    if (error.code == YUKIPLT_C_SUCCESS)
        error = yukiplt_c_hook_functions(&target, batch.data(), batch.size(), &owner->handle, nullptr);
    if (owner->handle.token != 0) *out_handle = owner;
    else delete owner;
    if (error.code != YUKIPLT_C_SUCCESS)
        LOGE("YukiPLT batch hook failed for {} ({} requests): {}", image, count,
             yukiplt_c_error_name(error.code));
    return static_cast<int>(error.code);
}

int HookPltWithFallback(const char *image, const char *symbol, void *replace, void **backup,
                        uint32_t fallback_flags, void **out_handle) {
    if (image == nullptr || image[0] == '\0' || symbol == nullptr || symbol[0] == '\0' ||
        replace == nullptr || out_handle == nullptr || *out_handle != nullptr ||
        backup == out_handle ||
        (fallback_flags & ~kNativePltAllowInlineFallback) != 0 ||
        ((fallback_flags & kNativePltAllowInlineFallback) != 0 && backup == nullptr))
        return YUKIPLT_C_INVALID_ARGUMENT;
    const uint32_t sources = YUKIPLT_C_SOURCE_JMPREL | YUKIPLT_C_SOURCE_NATIVE_DYNAMIC |
                             YUKIPLT_C_SOURCE_NATIVE_ANDROID_PACKED;
    const int plt_status = HookPltFunction(image, symbol, replace, backup, sources,
                                           YUKIPLT_C_TYPE_NATIVE_FUNCTIONS,
                                           out_handle);
    if (plt_status == YUKIPLT_C_SUCCESS || fallback_flags == kNativePltNoInlineFallback ||
        *out_handle != nullptr ||
        (plt_status != YUKIPLT_C_SYMBOL_NOT_FOUND &&
         plt_status != YUKIPLT_C_NO_HASH_TABLE)) return plt_status;

    // Explicit opt-in only: inline fallback affects every caller of the resolved function.
    void *loader_handle = dlopen(image, RTLD_NOW | RTLD_NOLOAD);
    if (loader_handle == nullptr) return plt_status;
    void *target = dlsym(loader_handle, symbol);
    Dl_info target_info{};
    if (target == nullptr || !dladdr(target, &target_info) ||
        !IsSymbolOwnedByImage(image, target_info)) {
        LOGW("Inline fallback rejected for {}:{} because dlsym did not resolve inside the requested image.",
             image, symbol);
        dlclose(loader_handle);
        return plt_status;
    }

    auto *owner = new (std::nothrow) PltHookOwner{};
    if (owner == nullptr) {
        dlclose(loader_handle);
        return YUKIPLT_C_OUT_OF_MEMORY;
    }
    owner->kind = PltHookOwner::Kind::kInline;
    owner->inline_target = target;
    owner->loader_handle = loader_handle;
    const int inline_status = HookInline(target, replace, backup);
    if (inline_status != 0) {
        dlclose(loader_handle);
        delete owner;
        return inline_status;
    }
    *out_handle = owner;
    LOGW("PLT fallback enabled for {}:{}; inline hook has process-wide impact", image, symbol);
    return YUKIPLT_C_SUCCESS;
}

int AddPltRule(const NativePltRuleConfig *config, uint64_t *out_rule_id) {
    if (config == nullptr || out_rule_id == nullptr || config->structSize != sizeof(*config) ||
        config->imageName == nullptr || config->imageName[0] == '\0' ||
        config->symbol == nullptr || config->symbol[0] == '\0' || config->replace == nullptr ||
        (config->imageMatch != kNativePltImagePath &&
         config->imageMatch != kNativePltImageBasename) ||
        config->relocationSources == 0 || config->relocationTypes == 0 ||
        (config->originalCapacity != 0 && config->originals == nullptr))
        return YUKIPLT_C_INVALID_ARGUMENT;
    if (!SupportsFunctionImports(config->relocationSources, config->relocationTypes))
        return YUKIPLT_C_UNSUPPORTED_FORMAT;

    if (!yukiplt_c_has_feature(YUKIPLT_C_FEATURE_RULES))
        return YUKIPLT_C_UNSUPPORTED_FORMAT;
    std::lock_guard<std::mutex> lock(g_plt_rules_mutex);
    if (!EnsurePltRules()) return YUKIPLT_C_OUT_OF_MEMORY;
    yukiplt_c_image_selector image_selector{};
    image_selector.struct_size = sizeof(image_selector);
    image_selector.match = config->imageMatch;
    image_selector.name = config->imageName;
    yukiplt_c_function_selector selector = YUKIPLT_C_FUNCTION_SELECTOR(config->symbol);
    selector.sources = config->relocationSources;
    selector.types = config->relocationTypes;
    const yukiplt_c_error error = yukiplt_c_rules_add_function(
        &g_plt_rules, &image_selector, &selector, config->replace, config->originals,
        config->originalCapacity, out_rule_id);
    if (error.code != YUKIPLT_C_SUCCESS)
        LOGE("YukiPLT rule registration failed for {}:{}: {}", config->imageName, config->symbol,
             yukiplt_c_error_name(error.code));
    return static_cast<int>(error.code);
}

int RemovePltRule(uint64_t rule_id) {
    if (rule_id == 0) return YUKIPLT_C_INVALID_ARGUMENT;
    std::lock_guard<std::mutex> lock(g_plt_rules_mutex);
    if (!g_plt_rules_initialized.load(std::memory_order_relaxed)) return YUKIPLT_C_INVALID_ARGUMENT;
    yukiplt_c_rule_report report{};
    const yukiplt_c_error error = yukiplt_c_rules_remove(&g_plt_rules, rule_id, &report);
    LogRuleReport("remove", error, &report);
    return static_cast<int>(error.code);
}

int RefreshPltRulesInternal(bool resume_suspended) {
    if (g_refreshing_plt_rules) return YUKIPLT_C_SUCCESS;
    std::lock_guard<std::mutex> lock(g_plt_rules_mutex);
    if (!g_plt_rules_initialized.load(std::memory_order_relaxed)) return YUKIPLT_C_SUCCESS;

    // Explicit refresh may resume rules; loader-triggered refresh must respect unhook-all.
    if (resume_suspended) {
        g_plt_rules_suspended.store(false, std::memory_order_release);
    } else if (g_plt_rules_suspended.load(std::memory_order_acquire)) {
        return YUKIPLT_C_SUCCESS;
    }

    g_refreshing_plt_rules = true;
    yukiplt_c_rule_report report{};
    const yukiplt_c_error error = yukiplt_c_rules_refresh(&g_plt_rules, &report);
    LogRuleReport("refresh", error, &report);
    g_refreshing_plt_rules = false;
    if (error.code != YUKIPLT_C_SUCCESS)
        LOGW("YukiPLT rule refresh reported: {}", yukiplt_c_error_name(error.code));
    return static_cast<int>(error.code);
}

int RefreshPltRules() {
    return RefreshPltRulesInternal(true);
}

int UnhookAllPltRules() {
    std::lock_guard<std::mutex> lock(g_plt_rules_mutex);
    // Suspend even before the first rule set exists; later registrations stay dormant until explicit refresh.
    g_plt_rules_suspended.store(true, std::memory_order_release);
    if (!g_plt_rules_initialized.load(std::memory_order_relaxed)) return YUKIPLT_C_SUCCESS;
    yukiplt_c_rule_report report{};
    const yukiplt_c_error error = yukiplt_c_rules_unhook(&g_plt_rules, &report);
    LogRuleReport("unhook-all", error, &report);
    if (error.code == YUKIPLT_C_SUCCESS) {
        size_t removed = 0;
        (void)yukiplt_c_rules_prune_history(&g_plt_rules, &removed);
    }
    return static_cast<int>(error.code);
}

int UnhookPlt(void **opaque_handle) {
    if (opaque_handle == nullptr || *opaque_handle == nullptr)
        return YUKIPLT_C_INVALID_ARGUMENT;
    auto *owner = static_cast<PltHookOwner *>(*opaque_handle);
    if (owner->kind == PltHookOwner::Kind::kInline) {
        const int status = UnhookInline(owner->inline_target);
        if (status == 0) {
            if (owner->loader_handle != nullptr) dlclose(owner->loader_handle);
            delete owner;
            *opaque_handle = nullptr;
        }
        return status;
    }
    const yukiplt_c_error error = yukiplt_c_unhook(&owner->handle, nullptr, 0);
    // Success and IMAGE_INVALIDATED consume the token; failures retain it for retry.
    if (owner->handle.token == 0) {
        delete owner;
        *opaque_handle = nullptr;
    }
    if (error.code != YUKIPLT_C_SUCCESS)
        LOGE("YukiPLT PLT unhook failed: {}", yukiplt_c_error_name(error.code));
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
        .version = 4,
        .hookFunc = &HookInline,
        .unhookFunc = &UnhookInline,
        .hookPltFunc = &HookPlt,
        .unhookPltFunc = &UnhookPlt,
        .hookPltFunctionFunc = &HookPltFunction,
        .hookPltBatchFunc = &HookPltBatch,
        .hookPltWithFallbackFunc = &HookPltWithFallback,
        .addPltRuleFunc = &AddPltRule,
        .removePltRuleFunc = &RemovePltRule,
        .refreshPltRulesFunc = &RefreshPltRules,
        .unhookAllPltRulesFunc = &UnhookAllPltRules,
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
    return fullString.size() >= ending.size() &&
           fullString.compare(fullString.size() - ending.size(), ending.size(), ending) == 0;
}

bool IsRegisteredNativeModule(const char *name) {
    if (name == nullptr) return false;
    const std::string_view loaded_name{name};
    std::lock_guard<std::mutex> lock(g_module_registry_mutex);
    return std::any_of(g_module_native_libs.begin(), g_module_native_libs.end(),
                       [&](const std::string &registered) {
                           return HasEnding(loaded_name, registered);
                       });
}

bool BeginModuleInitialization(uintptr_t load_bias) {
    std::unique_lock<std::mutex> lock(g_module_registry_mutex);
    const auto [it, inserted] = g_module_initializations.try_emplace(
        load_bias, ModuleInitialization{ModuleInitialization::State::kInitializing,
                                        std::this_thread::get_id()});
    if (inserted) return true;
    if (it->second.state == ModuleInitialization::State::kInitializing &&
        it->second.owner == std::this_thread::get_id()) {
        // Recursive dlopen from native_init must not wait on itself.
        return false;
    }
    g_module_initialization_cv.wait(lock, [&] {
        const auto current = g_module_initializations.find(load_bias);
        return current == g_module_initializations.end() ||
               current->second.state == ModuleInitialization::State::kComplete;
    });
    return false;
}

void CompleteModuleInitialization(uintptr_t load_bias) {
    {
        std::lock_guard<std::mutex> lock(g_module_registry_mutex);
        const auto it = g_module_initializations.find(load_bias);
        if (it != g_module_initializations.end()) {
            it->second.state = ModuleInitialization::State::kComplete;
            it->second.owner = {};
        }
    }
    g_module_initialization_cv.notify_all();
}

void PublishModuleCallback(NativeOnModuleLoaded callback, uintptr_t owner_load_bias,
                           const char *library_name) {
    if (callback == nullptr) return;
    std::lock_guard<std::mutex> lock(g_module_registry_mutex);
    const auto current =
        std::atomic_load_explicit(&g_module_loaded_callbacks, std::memory_order_acquire);
    if (std::any_of(current->begin(), current->end(), [&](const auto &entry) {
            return entry.owner_load_bias == owner_load_bias;
        })) {
        return;
    }
    auto next = std::make_shared<ModuleCallbackSnapshot>(*current);
    next->push_back({callback, owner_load_bias});
    std::atomic_store_explicit(
        &g_module_loaded_callbacks,
        std::shared_ptr<const ModuleCallbackSnapshot>(std::move(next)),
        std::memory_order_release);
    LOGI("Initialized native module '{}' (load_bias={:#x}) and registered its callback.",
         library_name, owner_load_bias);
}

struct LoadedImageIdentity {
    std::string_view requested;
    uintptr_t load_bias{};
    size_t matches{};
};

std::string_view ImageBasename(std::string_view path) {
    const size_t separator = path.find_last_of('/');
    return separator == std::string_view::npos ? path : path.substr(separator + 1);
}

bool MatchesLoadedImage(std::string_view requested, std::string_view loaded) {
    if (requested.empty() || loaded.empty()) return false;
    if (requested.find('/') == std::string_view::npos)
        return ImageBasename(requested) == ImageBasename(loaded);
    return requested == loaded;
}

int FindLoadedImageCallback(dl_phdr_info *info, size_t, void *opaque) {
    auto *identity = static_cast<LoadedImageIdentity *>(opaque);
    if (info == nullptr || info->dlpi_name == nullptr || info->dlpi_name[0] == '\0')
        return 0;
    if (MatchesLoadedImage(identity->requested, info->dlpi_name)) {
        ++identity->matches;
        identity->load_bias = static_cast<uintptr_t>(info->dlpi_addr);
    }
    return 0;
}

bool IsSymbolOwnedByImage(const char *requested_image, const Dl_info &symbol_info) {
    if (requested_image == nullptr || symbol_info.dli_fbase == nullptr) return false;
    LoadedImageIdentity identity{requested_image};
    (void)dl_iterate_phdr(FindLoadedImageCallback, &identity);
    return identity.matches == 1 &&
           reinterpret_cast<void *>(identity.load_bias) == symbol_info.dli_fbase;
}

inline static auto do_dlopen_hook =
    "__dl__Z9do_dlopenPKciPK17android_dlextinfoPKv"_sym.hook->*
    []<lsplant::Backup auto backup>(const char *name, int flags, const void *extinfo,
                                    const void *caller_addr) static -> void * {
    // Set NODELETE before the first load. This preserves callback code in the original
    // linker namespace without reopening the library from Aevix's namespace.
    const bool registered_module = IsRegisteredNativeModule(name);
    const int effective_flags = registered_module ? (flags | RTLD_NODELETE) : flags;
    void *handle = backup(name, effective_flags, extinfo, caller_addr);
    const std::string lib_name = (name != nullptr) ? name : "null";
    LOGV("do_dlopen hook triggered for library: '{}'", lib_name.c_str());

    if (handle == nullptr) return nullptr;

    if (registered_module) {
        void *init_sym = dlsym(handle, "native_init");
        Dl_info owner_info{};
        if (init_sym == nullptr || !dladdr(init_sym, &owner_info) ||
            !IsSymbolOwnedByImage(name, owner_info)) {
            LOGW("Cannot identify native_init owner for '{}'; callback registration skipped.",
                 lib_name.c_str());
        } else {
            const uintptr_t load_bias = reinterpret_cast<uintptr_t>(owner_info.dli_fbase);
            bool initialize_module = false;
            try {
                initialize_module = BeginModuleInitialization(load_bias);
            } catch (const std::bad_alloc &) {
                LOGE("Cannot allocate module-generation state for '{}'.", lib_name.c_str());
            }
            if (initialize_module) {
                NativeOnModuleLoaded callback = nullptr;
                try {
                    auto native_init = reinterpret_cast<NativeInit>(init_sym);
                    callback = native_init(g_native_api_entries);
                    PublishModuleCallback(callback, load_bias, lib_name.c_str());
                } catch (...) {
                    LOGE("native_init for '{}' raised an exception.", lib_name.c_str());
                }
                CompleteModuleInitialization(load_bias);
            }
        }
    }

    // Callbacks are reentrant and may run concurrently on loader threads; no global dispatch lock.
    const auto callbacks =
        std::atomic_load_explicit(&g_module_loaded_callbacks, std::memory_order_acquire);
    for (const auto &entry : *callbacks) {
        if (entry.callback == nullptr) continue;
        try {
            entry.callback(name, handle);
        } catch (...) {
            LOGE("Native module callback from load_bias={:#x} threw an exception.",
                 entry.owner_load_bias);
        }
    }

    if (g_plt_rules_initialized.load(std::memory_order_acquire) &&
        !g_plt_rules_suspended.load(std::memory_order_acquire))
        (void)RefreshPltRulesInternal(false);
    return handle;
};


bool InstallNativeAPI(const lsplant::HookHandler &handler) { return handler(do_dlopen_hook); }

}  // namespace vector::native
