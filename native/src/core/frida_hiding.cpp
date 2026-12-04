#include "core/frida_hiding.h"

#include <dlfcn.h>
#include <link.h>

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <memory>
#include <sys/system_properties.h>
#include <sys/uio.h>
#include <unistd.h>

#include "common/logging.h"
#include "elf/elf_image.h"
#include "elf/symbol_cache.h"

namespace vector::native {
namespace {

constexpr size_t kSoinfoScanLimit = 1024;
constexpr size_t kMaxSoinfoCount = 4096;
constexpr size_t kMaxImageSize = 1ULL << 30;

using GetRealpath = const char *(*)(void *);
using SoinfoGetter = void *(*)();
using SoinfoToHandle = void *(*)(void *);
using GetLocalGroupRoot = void *(*)(void *);
using GetRefCount = size_t (*)(void *);
using SoinfoBoolFn = bool (*)(void *);
using ProtectedDataGuardFn = void (*)(void *);

struct LinkerSymbols {
    GetRealpath get_realpath = nullptr;
    SoinfoGetter get_head = nullptr;
    SoinfoGetter get_vdso = nullptr;
    SoinfoGetter get_executable = nullptr;
    SoinfoGetter get_linker = nullptr;
    SoinfoToHandle to_handle = nullptr;
    GetLocalGroupRoot get_local_group_root = nullptr;
    GetRefCount get_ref_count = nullptr;
    SoinfoBoolFn is_linked = nullptr;
    SoinfoBoolFn can_unload = nullptr;
    ProtectedDataGuardFn guard_ctor = nullptr;
    ProtectedDataGuardFn guard_dtor = nullptr;
    void *somain = nullptr;
    void *solinker = nullptr;
    uint64_t *load_counter = nullptr;
    uint64_t *unload_counter = nullptr;
};

struct PhdrSpanQuery {
    ElfW(Addr) load_bias = 0;
    const char *expected_path = nullptr;
    size_t span = 0;
    bool found = false;
};

struct FridaAgentPresence {
    size_t count = 0;
    bool has_tls = false;
    ElfW(Addr) load_bias = 0;
    const char *path = nullptr;
};

int FindImageSpan(dl_phdr_info *info, size_t, void *opaque) {
    auto *query = static_cast<PhdrSpanQuery *>(opaque);
    if (info == nullptr || query == nullptr || info->dlpi_addr != query->load_bias) {
        return 0;
    }
    if (query->expected_path != nullptr &&
        (info->dlpi_name == nullptr || std::strcmp(info->dlpi_name, query->expected_path) != 0)) {
        return 0;
    }

    ElfW(Addr) low = std::numeric_limits<ElfW(Addr)>::max();
    ElfW(Addr) high = 0;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const auto &phdr = info->dlpi_phdr[i];
        if (phdr.p_type != PT_LOAD || phdr.p_memsz == 0) continue;
        low = std::min(low, static_cast<ElfW(Addr)>(phdr.p_vaddr));
        high = std::max(high, static_cast<ElfW(Addr)>(phdr.p_vaddr + phdr.p_memsz));
    }

    const long page_size = sysconf(_SC_PAGESIZE);
    if (low != std::numeric_limits<ElfW(Addr)>::max() && high > low && page_size > 0 &&
        (page_size & (page_size - 1)) == 0) {
        const auto page_mask = static_cast<ElfW(Addr)>(page_size - 1);
        low &= ~page_mask;
        if (high > std::numeric_limits<ElfW(Addr)>::max() - page_mask) return 0;
        high = (high + page_mask) & ~page_mask;
        if (high > low) {
            query->span = static_cast<size_t>(high - low);
            query->found = true;
            return 1;
        }
    }
    return 0;
}

bool IsFridaAgentPath(const char *path) {
    if (path == nullptr) return false;
    constexpr char kPrefix[] = "/memfd:frida-agent-";
    constexpr char kSuffix[] = ".so";
    const size_t length = std::strlen(path);
    return length > sizeof(kPrefix) - 1 + sizeof(kSuffix) - 1 &&
           std::strncmp(path, kPrefix, sizeof(kPrefix) - 1) == 0 &&
           std::strcmp(path + length - (sizeof(kSuffix) - 1), kSuffix) == 0;
}

int FindFridaAgentCallback(dl_phdr_info *info, size_t, void *opaque) {
    auto *presence = static_cast<FridaAgentPresence *>(opaque);
    if (info == nullptr || presence == nullptr || !IsFridaAgentPath(info->dlpi_name)) {
        return 0;
    }

    ++presence->count;
    presence->has_tls = presence->has_tls || info->dlpi_tls_modid != 0;
    if (presence->count == 1) {
        presence->load_bias = info->dlpi_addr;
        presence->path = info->dlpi_name;
    }
    return 0;
}

template <typename T>
bool TryReadField(void *object, size_t offset, T *out) {
    if (object == nullptr || out == nullptr) return false;
    const uintptr_t address = reinterpret_cast<uintptr_t>(object) + offset;
    iovec local{.iov_base = out, .iov_len = sizeof(T)};
    iovec remote{.iov_base = reinterpret_cast<void *>(address), .iov_len = sizeof(T)};
    return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) ==
           static_cast<ssize_t>(sizeof(T));
}

template <typename T>
void WriteField(void *object, size_t offset, T value) {
    *reinterpret_cast<T *>(reinterpret_cast<uintptr_t>(object) + offset) = value;
}

bool ResolveSymbols(const std::shared_ptr<const ElfImage> &linker, LinkerSymbols *out) {
    if (!linker || !linker->IsValid() || out == nullptr) return false;

    out->get_realpath =
        linker->getSymbAddress<GetRealpath>("__dl__ZNK6soinfo12get_realpathEv");
    out->get_head = linker->getSymbAddress<SoinfoGetter>("__dl__Z15solist_get_headv");
    out->get_vdso = linker->getSymbAddress<SoinfoGetter>("__dl__Z15solist_get_vdsov");
    // Prefer newer linker accessors; retain legacy globals for older releases.
    out->get_executable =
        linker->getSymbAddress<SoinfoGetter>("__dl__Z21solist_get_executablev");
    out->get_linker = linker->getSymbAddress<SoinfoGetter>("__dl__Z17solist_get_linkerv");
    out->to_handle = linker->getSymbAddress<SoinfoToHandle>("__dl__ZN6soinfo9to_handleEv");
    out->get_local_group_root = linker->getSymbAddress<GetLocalGroupRoot>(
        "__dl__ZNK6soinfo20get_local_group_rootEv");
    out->get_ref_count =
        linker->getSymbAddress<GetRefCount>("__dl__ZNK6soinfo13get_ref_countEv");
    out->is_linked =
        linker->getSymbAddress<SoinfoBoolFn>("__dl__ZNK6soinfo9is_linkedEv");
    out->can_unload =
        linker->getSymbAddress<SoinfoBoolFn>("__dl__ZNK6soinfo10can_unloadEv");

    out->guard_ctor =
        linker->getSymbAddress<ProtectedDataGuardFn>("__dl__ZN18ProtectedDataGuardC2Ev");
    if (out->guard_ctor == nullptr) {
        out->guard_ctor =
            linker->getSymbAddress<ProtectedDataGuardFn>("__dl__ZN18ProtectedDataGuardC1Ev");
    }
    out->guard_dtor =
        linker->getSymbAddress<ProtectedDataGuardFn>("__dl__ZN18ProtectedDataGuardD2Ev");
    if (out->guard_dtor == nullptr) {
        out->guard_dtor =
            linker->getSymbAddress<ProtectedDataGuardFn>("__dl__ZN18ProtectedDataGuardD1Ev");
    }

    auto **somain_slot =
        linker->getSymbPrefixFirstAddress<void **>("__dl__ZL6somain");
    auto **solinker_slot =
        linker->getSymbPrefixFirstAddress<void **>("__dl__ZL8solinker");
    out->somain = out->get_executable ? out->get_executable()
                                       : (somain_slot ? *somain_slot : nullptr);
    out->solinker = out->get_linker ? out->get_linker()
                                    : (solinker_slot ? *solinker_slot : nullptr);

    out->load_counter =
        linker->getSymbAddress<uint64_t *>("__dl__ZL21g_module_load_counter");
    out->unload_counter =
        linker->getSymbAddress<uint64_t *>("__dl__ZL23g_module_unload_counter");

    return out->get_realpath != nullptr && out->get_head != nullptr &&
           out->to_handle != nullptr && out->get_local_group_root != nullptr &&
           out->get_ref_count != nullptr && out->is_linked != nullptr &&
           out->can_unload != nullptr && out->guard_ctor != nullptr &&
           out->guard_dtor != nullptr && out->somain != nullptr &&
           out->solinker != nullptr;
}

bool FindUniqueLinkMapOffset(void *soinfo, const char *realpath, size_t *out_offset) {
    if (soinfo == nullptr || realpath == nullptr || out_offset == nullptr) return false;

    size_t found = 0;
    size_t found_offset = 0;
    constexpr size_t name_offset = offsetof(link_map, l_name);
    for (size_t offset = 0; offset + name_offset + sizeof(const char *) <= kSoinfoScanLimit;
         offset += alignof(void *)) {
        const char *candidate = nullptr;
        if (TryReadField(soinfo, offset + name_offset, &candidate) && candidate == realpath) {
            ++found;
            found_offset = offset;
        }
    }
    if (found != 1) return false;
    *out_offset = found_offset;
    return true;
}

bool FindUniqueNextOffset(void *head, void *somain, void *solinker, void *vdso,
                          size_t *out_offset) {
    if (head == nullptr || out_offset == nullptr) return false;

    size_t found = 0;
    size_t found_offset = 0;
    for (size_t offset = 0; offset + sizeof(void *) <= kSoinfoScanLimit;
         offset += alignof(void *)) {
        void *candidate = nullptr;
        if (!TryReadField(head, offset, &candidate)) continue;
        if (candidate == somain || candidate == solinker || (vdso != nullptr && candidate == vdso)) {
            ++found;
            found_offset = offset;
        }
    }
    if (found != 1) return false;
    *out_offset = found_offset;
    return true;
}

bool FindUniqueImageSizeOffset(void *somain, size_t link_map_offset, size_t *out_offset) {
    if (somain == nullptr || out_offset == nullptr ||
        link_map_offset + offsetof(link_map, l_addr) + sizeof(ElfW(Addr)) > kSoinfoScanLimit) {
        return false;
    }

    ElfW(Addr) load_bias = 0;
    if (!TryReadField(somain, link_map_offset + offsetof(link_map, l_addr), &load_bias)) {
        return false;
    }
    PhdrSpanQuery query{.load_bias = load_bias};
    dl_iterate_phdr(FindImageSpan, &query);
    if (!query.found || query.span < 4096 || query.span > kMaxImageSize) return false;

    size_t found = 0;
    size_t found_offset = 0;
    for (size_t offset = 0; offset + sizeof(size_t) <= kSoinfoScanLimit; offset += alignof(size_t)) {
        size_t candidate = 0;
        if (TryReadField(somain, offset, &candidate) && candidate == query.span) {
            ++found;
            found_offset = offset;
        }
    }
    if (found != 1) return false;
    *out_offset = found_offset;
    return true;
}

bool RangesOverlap(size_t left, size_t left_size, size_t right, size_t right_size) {
    if (left_size == 0 || right_size == 0 ||
        left > SIZE_MAX - left_size || right > SIZE_MAX - right_size) {
        return true;
    }
    return left < right + right_size && right < left + left_size;
}

enum class LinkCheckResult { kFound, kNotFound, kReadError };

LinkCheckResult IsSoinfoStillLinked(SoinfoGetter get_head, size_t next_offset, void *target) {
    void *current = get_head();
    for (size_t i = 0; current != nullptr && i < kMaxSoinfoCount; ++i) {
        if (current == target) return LinkCheckResult::kFound;
        void *next = nullptr;
        if (!TryReadField(current, next_offset, &next)) return LinkCheckResult::kReadError;
        current = next;
    }
    return current == nullptr ? LinkCheckResult::kNotFound : LinkCheckResult::kReadError;
}

class ScopedProtectedData {
public:
    ScopedProtectedData(ProtectedDataGuardFn ctor, ProtectedDataGuardFn dtor)
        : dtor_(dtor) {
        // ProtectedDataGuard has no instance fields in AOSP; keep ABI-aligned storage anyway.
        ctor(storage_.data());
    }

    ~ScopedProtectedData() { dtor_(storage_.data()); }

    ScopedProtectedData(const ScopedProtectedData &) = delete;
    ScopedProtectedData &operator=(const ScopedProtectedData &) = delete;

private:
    alignas(std::max_align_t) std::array<std::byte, sizeof(std::max_align_t)> storage_{};
    ProtectedDataGuardFn dtor_;
};

}  // namespace

FridaHidingResult HideFridaAgentFromLinker() {
    char sdk_text[PROP_VALUE_MAX]{};
    if (__system_property_get("ro.build.version.sdk", sdk_text) <= 0 ||
        std::atoi(sdk_text) < 23) {
        LOGD("Frida linker cleanup skipped: process_vm_readv requires Android API 23 or newer.");
        return FridaHidingResult::kUnsupportedLinker;
    }

    // Cheap read-only path: do not parse private linker symbols for ordinary app processes.
    FridaAgentPresence presence;
    dl_iterate_phdr(FindFridaAgentCallback, &presence);
    if (presence.count == 0) return FridaHidingResult::kNoAgent;
    if (presence.count != 1 || presence.has_tls) {
        LOGW("Frida linker cleanup skipped: multiple agents or a TLS-bearing agent was found.");
        return FridaHidingResult::kUnsafeLinkerState;
    }

    auto linker = ElfSymbolCache::GetLinker();
    LinkerSymbols symbols;
    if (!ResolveSymbols(linker, &symbols)) {
        LOGD("Frida linker cleanup skipped: required private linker symbols are unavailable.");
        return FridaHidingResult::kUnsupportedLinker;
    }

    const char *somain_path = symbols.get_realpath(symbols.somain);
    const char *solinker_path = symbols.get_realpath(symbols.solinker);
    if (somain_path == nullptr || solinker_path == nullptr) {
        LOGW("Frida linker cleanup skipped: linker returned an invalid anchor path.");
        return FridaHidingResult::kUnsafeLinkerState;
    }

    size_t link_map_offset = 0;
    size_t next_offset = 0;
    size_t size_offset = 0;
    if (!FindUniqueLinkMapOffset(symbols.solinker, solinker_path, &link_map_offset) ||
        !FindUniqueNextOffset(symbols.get_head(), symbols.somain, symbols.solinker,
                              symbols.get_vdso ? symbols.get_vdso() : nullptr, &next_offset) ||
        !FindUniqueImageSizeOffset(symbols.somain, link_map_offset, &size_offset)) {
        LOGW("Frida linker cleanup skipped: soinfo layout could not be validated.");
        return FridaHidingResult::kUnsupportedLinker;
    }

    const size_t constructors_offset =
        link_map_offset + sizeof(link_map);
    if (constructors_offset + sizeof(bool) > kSoinfoScanLimit ||
        link_map_offset == 0) {
        LOGW("Frida linker cleanup skipped: derived soinfo offsets are out of range.");
        return FridaHidingResult::kUnsupportedLinker;
    }

    if (RangesOverlap(size_offset, sizeof(size_t), link_map_offset, sizeof(link_map)) ||
        RangesOverlap(size_offset, sizeof(size_t), next_offset, sizeof(void *)) ||
        RangesOverlap(size_offset, sizeof(size_t), constructors_offset, sizeof(bool)) ||
        RangesOverlap(next_offset, sizeof(void *), link_map_offset, sizeof(link_map)) ||
        RangesOverlap(next_offset, sizeof(void *), constructors_offset, sizeof(bool))) {
        LOGW("Frida linker cleanup skipped: derived soinfo fields overlap.");
        return FridaHidingResult::kUnsupportedLinker;
    }

    void *target = nullptr;
    void *current = symbols.get_head();
    for (size_t i = 0; current != nullptr && i < kMaxSoinfoCount; ++i) {
        const char *path = symbols.get_realpath(current);
        if (IsFridaAgentPath(path)) {
            target = current;
            LOGI("Frida agent found in linker list: {}", path);
            break;
        }
        void *next = nullptr;
        if (!TryReadField(current, next_offset, &next)) {
            LOGW("Frida linker cleanup skipped: soinfo chain could not be read safely.");
            return FridaHidingResult::kUnsafeLinkerState;
        }
        current = next;
    }

    if (current != nullptr) {
        LOGW("Frida linker cleanup skipped: soinfo chain exceeded the traversal limit.");
        return FridaHidingResult::kUnsafeLinkerState;
    }
    if (target == nullptr) return FridaHidingResult::kNoAgent;

    size_t old_size = 0;
    uint8_t old_constructors_called = 0;
    if (!TryReadField(target, size_offset, &old_size) ||
        !TryReadField(target, constructors_offset, &old_constructors_called)) {
        LOGW("Frida agent found but its soinfo fields could not be read safely.");
        return FridaHidingResult::kUnsafeLinkerState;
    }
    // Do not ask ownership/refcount helpers about a node the linker does not consider unloadable.
    if (!symbols.is_linked(target) || !symbols.can_unload(target)) {
        LOGW("Frida agent found but linker marks it unlinked or non-unloadable.");
        return FridaHidingResult::kUnsafeLinkerState;
    }
    const void *local_group_root = symbols.get_local_group_root(target);
    const size_t ref_count = symbols.get_ref_count(target);

    // soinfo_unload decrements the local-group root. Refuse ambiguous ownership rather than
    // corrupting a still-referenced agent or an object with an unexpected constructor state.
    ElfW(Addr) target_load_bias = 0;
    if (!TryReadField(target, link_map_offset + offsetof(link_map, l_addr), &target_load_bias) ||
        target_load_bias != presence.load_bias) {
        LOGW("Frida agent soinfo load bias does not match the live program-header entry.");
        return FridaHidingResult::kUnsafeLinkerState;
    }

    PhdrSpanQuery agent_span_query{
        .load_bias = presence.load_bias,
        .expected_path = presence.path,
    };
    dl_iterate_phdr(FindImageSpan, &agent_span_query);
    if (!agent_span_query.found || agent_span_query.span == 0 ||
        agent_span_query.span > kMaxImageSize) {
        LOGW("Frida agent program-header span could not be validated.");
        return FridaHidingResult::kUnsupportedLinker;
    }

    if (old_size == 0 || old_size != agent_span_query.span ||
        old_constructors_called != 1 || local_group_root != target || ref_count != 1) {
        LOGW("Frida agent found but not modified: unexpected soinfo state "
             "(size={}, expected_size={}, ctors={}, linked={}, can_unload={}, refs={}).",
             old_size, agent_span_query.span, old_constructors_called,
             symbols.is_linked(target), symbols.can_unload(target), ref_count);
        return FridaHidingResult::kUnsafeLinkerState;
    }

    void *handle = nullptr;
    {
        ScopedProtectedData guard(symbols.guard_ctor, symbols.guard_dtor);
        // soinfo::to_handle() yields the opaque handle accepted by dlclose(), including on
        // releases where handles are no longer the soinfo address itself.
        handle = symbols.to_handle(target);
        if (handle == nullptr) {
            LOGW("Frida agent found but linker did not provide a valid dlclose handle.");
            return FridaHidingResult::kUnsafeLinkerState;
        }
        WriteField<size_t>(target, size_offset, 0);
        WriteField<uint8_t>(target, constructors_offset, 0);
    }

    // Use the public loader entry so Bionic acquires its own linker lock and ProtectedDataGuard.
    const int close_result = dlclose(handle);
    const LinkCheckResult link_check =
        IsSoinfoStillLinked(symbols.get_head, next_offset, target);
    if (link_check == LinkCheckResult::kFound) {
        // Restore fields only while the object is demonstrably still in the live list.
        ScopedProtectedData guard(symbols.guard_ctor, symbols.guard_dtor);
        WriteField<size_t>(target, size_offset, old_size);
        WriteField<uint8_t>(target, constructors_offset, old_constructors_called);
        LOGW("Frida agent remains linked after dlclose (result={}); restored its metadata.", close_result);
        return FridaHidingResult::kUnsafeLinkerState;
    }
    if (link_check == LinkCheckResult::kReadError) {
        // The target may already have been freed; never dereference it after an inconclusive walk.
        LOGW("Frida linker list could not be revalidated after dlclose.");
        return FridaHidingResult::kUnsafeLinkerState;
    }

    // The inherited agent load is part of the Zygote snapshot; cancel that addition and the
    // unload event produced by dlclose so dl_iterate_phdr reports the pre-agent generation.
    if (symbols.load_counter != nullptr && *symbols.load_counter > 0) {
        --(*symbols.load_counter);
    }
    if (symbols.unload_counter != nullptr && *symbols.unload_counter > 0) {
        --(*symbols.unload_counter);
    }

    if (close_result != 0) {
        LOGW("dlclose returned {} but the Frida soinfo is no longer linked.", close_result);
    }
    LOGI("Frida agent removed from linker enumeration; its memory mapping remains intact.");
    return FridaHidingResult::kHidden;
}

}  // namespace vector::native
