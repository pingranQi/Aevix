#include "core/inline_hook_registry.h"

#include <atomic>
#include <cassert>
#include <cstdint>
#include <thread>
#include <utility>
#include <vector>

using namespace vector::native;

int main() {
    InlineHookRegistry<int> registry;
    constexpr uintptr_t target = 0x1000;

    // Legacy v3 LIFO compatibility and backend-specific dispatch.
    assert(registry.InstallHook(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(0, 11);
           }) == 0);
    assert(registry.InstallHook(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(0, 22);
           }) == 0);
    std::vector<int> removed;
    auto remove = [&](const InlineHookRegistry<int>::Record &record) {
        removed.push_back(record.stub);
        return true;
    };
    assert(registry.UnhookLast(target, remove) == InlineHookUnhookResult::kRemoved);
    assert(registry.UnhookLast(target, remove) == InlineHookUnhookResult::kRemoved);
    assert((removed == std::vector<int>{22, 11}));
    assert(registry.UnhookLast(target, remove) == InlineHookUnhookResult::kNotFound);

    // Failed install must not publish a token or leave an empty target bucket.
    InlineHookToken failed_token = 99;
    assert(registry.InstallHookWithToken(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(-1, 99);
           }, &failed_token) == -1);
    assert(failed_token == 0);
    assert(registry.UnhookLast(target, remove) == InlineHookUnhookResult::kNotFound);

    // Two independent owners hook the same target. Owner A can remove its own hook while B
    // remains installed; removal order is no longer coupled to global LIFO.
    InlineHookToken owner_a = 0;
    InlineHookToken owner_b = 0;
    assert(registry.InstallHookWithToken(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(0, 101);
           }, &owner_a) == 0);
    assert(registry.InstallHookWithToken(target, InlineHookBackendKind::kDobby, [] {
               return std::make_pair(0, 202);
           }, &owner_b) == 0);
    assert(owner_a != 0 && owner_b != 0 && owner_a != owner_b);

    std::vector<InlineHookToken> token_removed;
    auto remove_token = [&](const auto &record) {
        token_removed.push_back(record.token);
        return true;
    };
    assert(registry.UnhookToken(owner_a, remove_token) == InlineHookUnhookResult::kRemoved);
    assert((token_removed == std::vector<InlineHookToken>{owner_a}));
    assert(registry.UnhookToken(owner_a, remove_token) == InlineHookUnhookResult::kNotFound);
    assert(registry.UnhookToken(owner_b, remove_token) == InlineHookUnhookResult::kRemoved);
    assert((token_removed == std::vector<InlineHookToken>{owner_a, owner_b}));

    // Failed token-based removal retains exactly that owner's record for retry.
    InlineHookToken retry_token = 0;
    assert(registry.InstallHookWithToken(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(0, 303);
           }, &retry_token) == 0);
    assert(registry.UnhookToken(retry_token, [](const auto &) { return false; }) ==
           InlineHookUnhookResult::kFailed);
    int retried_stub = 0;
    assert(registry.UnhookToken(retry_token, [&](const auto &record) {
               retried_stub = record.stub;
               return true;
           }) == InlineHookUnhookResult::kRemoved);
    assert(retried_stub == 303);

    // Mixed backend records are dispatched by the token's own record, not by current config.
    InlineHookToken shadow_token = 0;
    InlineHookToken dobby_token = 0;
    assert(registry.InstallHookWithToken(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(0, 404);
           }, &shadow_token) == 0);
    assert(registry.InstallHookWithToken(target, InlineHookBackendKind::kDobby, [] {
               return std::make_pair(0, 0);
           }, &dobby_token) == 0);
    std::vector<InlineHookBackendKind> backends;
    auto remove_backend = [&](const auto &record) {
        backends.push_back(record.backend);
        return true;
    };
    assert(registry.UnhookToken(shadow_token, remove_backend) == InlineHookUnhookResult::kRemoved);
    assert(registry.UnhookToken(dobby_token, remove_backend) == InlineHookUnhookResult::kRemoved);
    assert(backends.size() == 2);
    assert(backends[0] == InlineHookBackendKind::kShadowHook);
    assert(backends[1] == InlineHookBackendKind::kDobby);

    // Tokens are process-unique across targets.
    InlineHookToken other_target_token = 0;
    assert(registry.InstallHookWithToken(0x2000, InlineHookBackendKind::kDobby, [] {
               return std::make_pair(0, 0);
           }, &other_target_token) == 0);
    assert(other_target_token != shadow_token && other_target_token != dobby_token);
    assert(registry.UnhookToken(other_target_token, remove_backend) ==
           InlineHookUnhookResult::kRemoved);

    // Concurrent independent owners: each thread removes only the token it received.
    constexpr int kThreadCount = 8;
    constexpr int kIterations = 256;
    std::atomic<int> next_stub{1};
    std::atomic<int> installed{0};
    std::atomic<int> removed_count{0};
    std::atomic<int> mismatched_backend{0};
    std::vector<std::thread> workers;
    workers.reserve(kThreadCount);
    for (int thread_index = 0; thread_index < kThreadCount; ++thread_index) {
        workers.emplace_back([&] {
            for (int iteration = 0; iteration < kIterations; ++iteration) {
                const int stub = next_stub.fetch_add(1, std::memory_order_relaxed);
                InlineHookToken token = 0;
                const int status = registry.InstallHookWithToken(
                    target, InlineHookBackendKind::kShadowHook,
                    [stub] { return std::make_pair(0, stub); }, &token);
                assert(status == 0 && token != 0);
                installed.fetch_add(1, std::memory_order_relaxed);
                const auto result = registry.UnhookToken(
                    token, [&](const InlineHookRegistry<int>::Record &record) {
                        if (record.token != token ||
                            record.backend != InlineHookBackendKind::kShadowHook) {
                            mismatched_backend.fetch_add(1, std::memory_order_relaxed);
                            return false;
                        }
                        removed_count.fetch_add(1, std::memory_order_relaxed);
                        return true;
                    });
                assert(result == InlineHookUnhookResult::kRemoved);
            }
        });
    }
    for (auto &worker : workers) worker.join();
    assert(installed.load(std::memory_order_relaxed) == kThreadCount * kIterations);
    assert(removed_count.load(std::memory_order_relaxed) == kThreadCount * kIterations);
    assert(mismatched_backend.load(std::memory_order_relaxed) == 0);
    assert(registry.UnhookLast(target, remove_backend) == InlineHookUnhookResult::kNotFound);
    return 0;
}
