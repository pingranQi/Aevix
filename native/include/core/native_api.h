#pragma once

#include <dlfcn.h>
#if defined(__aarch64__) || defined(__arm__)
#include <shadowhook.h>
#endif
#include <dobby.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <utility>
#include <utils/hook_helper.hpp>

#include "core/inline_hook_registry.h"
#include "common/config.h"
#include "common/logging.h"

/**
 * @file native_api.h
 * @brief Stable native-module API and inline-hook backend dispatch.
 */

// Existing v3 function types are retained for binary compatibility.
using HookFunType = int (*)(void *func, void *replace, void **backup);
using UnhookFunType = int (*)(void *func);
using NativeOnModuleLoaded = void (*)(const char *name, void *handle);
using HookPltFunType = int (*)(const char *image, const char *symbol, void *replace,
                               void **backup, void **out_handle);
using UnhookPltFunType = int (*)(void **handle);

// v4 token API: every successful installation returns an owner-specific opaque token.
using HookWithTokenFunType = int (*)(void *func, void *replace, void **backup,
                                     uint64_t *out_token);
using UnhookWithTokenFunType = int (*)(uint64_t token);

struct NativeAPIEntries {
    uint32_t version;
    HookFunType hookFunc;
    UnhookFunType unhookFunc;
    HookPltFunType hookPltFunc;
    UnhookPltFunType unhookPltFunc;
    // Appended in v4. Existing v3 consumers keep the same field offsets and prefix layout.
    HookWithTokenFunType hookWithTokenFunc;
    UnhookWithTokenFunType unhookWithTokenFunc;
};

namespace vector::native {

inline constexpr int kInlineHookBackendDobby = 0;
inline constexpr int kInlineHookBackendShadowHook = 1;

inline std::atomic<int> g_inline_hook_backend{kInlineHookBackendDobby};
inline InlineHookRegistry<void *> g_inline_hook_registry;

inline void SetInlineHookBackend(int backend) {
#if defined(__aarch64__) || defined(__arm__)
    backend = backend == kInlineHookBackendShadowHook
                  ? kInlineHookBackendShadowHook
                  : kInlineHookBackendDobby;
#else
    backend = kInlineHookBackendDobby;
#endif
    g_inline_hook_backend.store(backend, std::memory_order_relaxed);
    LOGD("Inline hook backend set to {}",
         backend == kInlineHookBackendShadowHook ? "ShadowHook" : "Dobby");
}

#if defined(__aarch64__) || defined(__arm__)
inline std::once_flag g_shadowhook_init_once;
inline int g_shadowhook_init_result = -1;

inline bool ShadowHookInit() {
    std::call_once(g_shadowhook_init_once, [] {
        g_shadowhook_init_result = shadowhook_init(SHADOWHOOK_MODE_MULTI, false);
        if (g_shadowhook_init_result == 0) {
            LOGD("ShadowHook engine ready (multi mode).");
        } else {
            LOGE("ShadowHook init failed: %s",
                 shadowhook_to_errmsg(shadowhook_get_init_errno()));
        }
    });
    return g_shadowhook_init_result == 0;
}
#endif

inline void LogInlineHook(int backend, void *address, bool installing) {
    if constexpr (kIsDebugBuild) {
        Dl_info info;
        if (dladdr(address, &info)) {
            LOGD("{} {} {} ({}) from {} ({})",
                 backend == kInlineHookBackendShadowHook ? "ShadowHook" : "Dobby",
                 installing ? "hooking" : "unhooking",
                 info.dli_sname ? info.dli_sname : "(unknown symbol)",
                 info.dli_saddr ? info.dli_saddr : address,
                 info.dli_fname ? info.dli_fname : "(unknown file)", info.dli_fbase);
        }
    }
}

using NativeInit = NativeOnModuleLoaded (*)(const NativeAPIEntries *entries);

bool InstallNativeAPI(const lsplant::HookHandler &handler);
void RegisterNativeLib(const std::string &library_name);

inline int HookInlineWithToken(void *original, void *replace, void **backup,
                               InlineHookToken *out_token) {
#if defined(__aarch64__) || defined(__arm__)
    if (g_inline_hook_backend.load(std::memory_order_relaxed) == kInlineHookBackendShadowHook) {
        if (ShadowHookInit()) {
            // ShadowHook MULTI requires a persistent orig_addr output slot for every install.
            if (backup == nullptr) {
                LOGE("ShadowHook MULTI mode requires a non-null backup slot for %p", original);
                return -1;
            }
            LogInlineHook(kInlineHookBackendShadowHook, original, true);
            const int status = g_inline_hook_registry.InstallHookWithToken(
                reinterpret_cast<uintptr_t>(original), InlineHookBackendKind::kShadowHook, [&] {
                    void *stub = shadowhook_hook_func_addr(original, replace, backup);
                    return std::make_pair(stub == nullptr ? -1 : 0, stub);
                }, out_token);
            if (status != 0) {
                LOGE("ShadowHook failed for %p: %s", original,
                     shadowhook_to_errmsg(shadowhook_get_errno()));
            }
            return status;
        }
        // Only initialization failure may fall back to Dobby.
        LOGW("ShadowHook initialization unavailable; using Dobby for %p", original);
    }
#endif

    LogInlineHook(kInlineHookBackendDobby, original, true);
    return g_inline_hook_registry.InstallHookWithToken(
        reinterpret_cast<uintptr_t>(original), InlineHookBackendKind::kDobby, [&] {
            const int status = DobbyHook(original, reinterpret_cast<dobby_dummy_func_t>(replace),
                                         reinterpret_cast<dobby_dummy_func_t *>(backup));
            return std::make_pair(status, static_cast<void *>(nullptr));
        }, out_token);
}

inline int HookInline(void *original, void *replace, void **backup) {
    // v3 compatibility: registry still assigns an internal token; v3 unhook consumes global LIFO.
    return HookInlineWithToken(original, replace, backup, nullptr);
}

inline int UnhookRecord(const InlineHookRegistry<void *>::Record &record) {
    void *original = reinterpret_cast<void *>(record.target);
    if (record.backend == InlineHookBackendKind::kShadowHook) {
#if defined(__aarch64__) || defined(__arm__)
        if (shadowhook_unhook(record.stub) == 0) {
            LogInlineHook(kInlineHookBackendShadowHook, original, false);
            return 0;
        }
        LOGE("ShadowHook unhook failed for %p: %s", original,
             shadowhook_to_errmsg(shadowhook_get_errno()));
        return -1;
#else
        LOGE("ShadowHook record encountered on an ABI without ShadowHook support");
        return -1;
#endif
    }

    LogInlineHook(kInlineHookBackendDobby, original, false);
    const int status = DobbyDestroy(original);
    if (status != 0) LOGE("Dobby unhook failed for %p: %d", original, status);
    return status;
}

inline int UnhookInlineToken(InlineHookToken token) {
    const auto result = g_inline_hook_registry.UnhookToken(
        token, [](const InlineHookRegistry<void *>::Record &record) {
            return UnhookRecord(record) == 0;
        });
    if (result == InlineHookUnhookResult::kRemoved) return 0;
    if (result == InlineHookUnhookResult::kFailed) return -1;
    LOGE("Unknown or already-consumed inline hook token: {}", token);
    return -1;
}

inline int UnhookInline(void *original) {
    const auto result = g_inline_hook_registry.UnhookLast(
        reinterpret_cast<uintptr_t>(original),
        [](const InlineHookRegistry<void *>::Record &record) {
            return UnhookRecord(record) == 0;
        });
    if (result == InlineHookUnhookResult::kRemoved) return 0;
    if (result == InlineHookUnhookResult::kFailed) return -1;
    LOGE("No recorded inline hook for %p; v3 LIFO unhook refused", original);
    return -1;
}

}  // namespace vector::native
