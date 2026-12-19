#include "core/inline_hook_registry.h"

#include <cassert>\n#include <atomic>
#include <cstdint>
#include <vector>
#include <utility>\n#include <thread>

using namespace vector::native;

int main() {
    InlineHookRegistry<int> registry;
    constexpr uintptr_t target = 0x1000;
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

    assert(registry.InstallHook(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(0, 33);
           }) == 0);
    assert(registry.InstallHook(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(-1, 99);
           }) == -1);
    assert(registry.InstallHook(0x3000, InlineHookBackendKind::kDobby, [] {
               return std::make_pair(-1, 0);
           }) == -1);
    assert(registry.UnhookLast(0x3000, remove) == InlineHookUnhookResult::kNotFound);
    assert(registry.UnhookLast(target, [](const auto &) { return false; }) ==
           InlineHookUnhookResult::kFailed);
    int retried_stub = 0;
    assert(registry.UnhookLast(target, [&](const auto &record) {
               retried_stub = record.stub;
               return true;
           }) == InlineHookUnhookResult::kRemoved);
    assert(retried_stub == 33);

    assert(registry.InstallHook(target, InlineHookBackendKind::kShadowHook, [] {
               return std::make_pair(0, 44);
           }) == 0);
    assert(registry.InstallHook(target, InlineHookBackendKind::kDobby, [] {
               return std::make_pair(0, 0);
           }) == 0);
    std::vector<InlineHookBackendKind> backends;
    auto remove_backend = [&](const auto &record) {
        backends.push_back(record.backend);
        return true;
    };
    assert(registry.UnhookLast(target, remove_backend) == InlineHookUnhookResult::kRemoved);
    assert(registry.UnhookLast(target, remove_backend) == InlineHookUnhookResult::kRemoved);
    assert(backends.size() == 2);
    assert(backends[0] == InlineHookBackendKind::kDobby);
    assert(backends[1] == InlineHookBackendKind::kShadowHook);

    assert(registry.InstallHook(0x2000, InlineHookBackendKind::kDobby, [] {
               return std::make_pair(0, 0);
           }) == 0);
    assert(registry.UnhookLast(target, remove_backend) == InlineHookUnhookResult::kNotFound);
    assert(registry.UnhookLast(0x2000, remove_backend) == InlineHookUnhookResult::kRemoved);

    // Stress install/unhook serialization on one target, matching ShadowHook MULTI usage.
    // Every successful install must be paired with exactly one backend-matched removal.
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
                const int status = registry.InstallHook(
                    target, InlineHookBackendKind::kShadowHook,
                    [stub] { return std::make_pair(0, stub); });
                assert(status == 0);
                installed.fetch_add(1, std::memory_order_relaxed);
                const auto result = registry.UnhookLast(
                    target, [&](const InlineHookRegistry<int>::Record &record) {
                        if (record.backend != InlineHookBackendKind::kShadowHook) {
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
