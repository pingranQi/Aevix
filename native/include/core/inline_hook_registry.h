#pragma once

#include <cstdint>
#include <map>
#include <mutex>
#include <type_traits>
#include <utility>
#include <vector>

namespace vector::native {

using InlineHookToken = uint64_t;

enum class InlineHookBackendKind { kDobby, kShadowHook };
enum class InlineHookUnhookResult { kNotFound, kFailed, kRemoved };

/**
 * Tracks every successful install by an opaque, process-unique token.
 *
 * Legacy UnhookLast remains for the v3 API only. New module code must use UnhookToken so
 * one module cannot accidentally remove another module's hook on the same target.
 */
template <typename Stub>
class InlineHookRegistry {
    static_assert(std::is_nothrow_move_assignable_v<Stub>,
                  "hook stub handles must be nothrow move assignable");

public:
    struct Record {
        uintptr_t target;
        InlineHookToken token;
        InlineHookBackendKind backend;
        Stub stub;
    };

    template <typename Install>
    int InstallHook(uintptr_t target, InlineHookBackendKind backend, Install &&install) {
        return InstallHookWithToken(target, backend, std::forward<Install>(install), nullptr);
    }

    template <typename Install>
    int InstallHookWithToken(uintptr_t target, InlineHookBackendKind backend, Install &&install,
                             InlineHookToken *out_token) {
        if (out_token != nullptr) *out_token = 0;

        std::lock_guard<std::mutex> lock(mutex_);
        auto &tokens = target_tokens_[target];
        // Reserve before modifying executable code. push_back cannot allocate after a hook succeeds.
        tokens.reserve(tokens.size() + 1);

        const InlineHookToken token = AllocateTokenLocked();
        auto [record_it, inserted] =
            token_records_.emplace(token, Record{target, token, backend, Stub{}});
        if (!inserted) {
            if (tokens.empty()) target_tokens_.erase(target);
            return -1;
        }

        // Serialize patching and registration with unhook. A token record is allocated first so
        // successful native patching cannot be followed by an allocation failure in the registry.
        auto result = std::forward<Install>(install)();
        if (result.first != 0) {
            token_records_.erase(record_it);
            if (tokens.empty()) target_tokens_.erase(target);
            return result.first;
        }

        record_it->second.stub = std::move(result.second);
        tokens.push_back(token);
        if (out_token != nullptr) *out_token = token;
        return 0;
    }

    template <typename Unhook>
    InlineHookUnhookResult UnhookToken(InlineHookToken token, Unhook &&unhook) {
        if (token == 0) return InlineHookUnhookResult::kNotFound;
        std::lock_guard<std::mutex> lock(mutex_);
        auto record_it = token_records_.find(token);
        if (record_it == token_records_.end()) return InlineHookUnhookResult::kNotFound;
        if (!std::forward<Unhook>(unhook)(record_it->second)) {
            return InlineHookUnhookResult::kFailed;
        }
        EraseRecordLocked(record_it);
        return InlineHookUnhookResult::kRemoved;
    }

    // Compatibility path for Native API v3. This is intentionally global LIFO and must not be
    // used by modules that can share targets with independently-owned hooks.
    template <typename Unhook>
    InlineHookUnhookResult UnhookLast(uintptr_t target, Unhook &&unhook) {
        std::lock_guard<std::mutex> lock(mutex_);
        auto target_it = target_tokens_.find(target);
        if (target_it == target_tokens_.end() || target_it->second.empty()) {
            return InlineHookUnhookResult::kNotFound;
        }
        const InlineHookToken token = target_it->second.back();
        auto record_it = token_records_.find(token);
        if (record_it == token_records_.end()) return InlineHookUnhookResult::kNotFound;
        if (!std::forward<Unhook>(unhook)(record_it->second)) {
            return InlineHookUnhookResult::kFailed;
        }
        EraseRecordLocked(record_it);
        return InlineHookUnhookResult::kRemoved;
    }

private:
    InlineHookToken AllocateTokenLocked() {
        // Zero is reserved as invalid. Handle wraparound without reusing a live token.
        for (;;) {
            InlineHookToken candidate = next_token_++;
            if (candidate == 0) continue;
            if (token_records_.find(candidate) == token_records_.end()) return candidate;
        }
    }

    void EraseRecordLocked(typename std::map<InlineHookToken, Record>::iterator record_it) {
        const uintptr_t target = record_it->second.target;
        const InlineHookToken token = record_it->first;
        auto target_it = target_tokens_.find(target);
        if (target_it != target_tokens_.end()) {
            auto &tokens = target_it->second;
            for (auto it = tokens.begin(); it != tokens.end(); ++it) {
                if (*it == token) {
                    tokens.erase(it);
                    break;
                }
            }
            if (tokens.empty()) target_tokens_.erase(target_it);
        }
        token_records_.erase(record_it);
    }

    std::mutex mutex_;
    InlineHookToken next_token_ = 1;
    std::map<InlineHookToken, Record> token_records_;
    std::map<uintptr_t, std::vector<InlineHookToken>> target_tokens_;
};

}  // namespace vector::native
