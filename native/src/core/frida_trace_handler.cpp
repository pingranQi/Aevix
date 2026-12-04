#include "core/frida_trace_handler.h"

#include <link.h>
#include <unistd.h>

#include <cstddef>
#include <cstdint>
#include <cstring>

#include "common/logging.h"
#include "elf/elf_image.h"
#include "elf/symbol_cache.h"

namespace vector::native {
namespace {

using Soinfo = void;
using ProtectedDataFn = void (*)();
using GetRealpathFn = const char *(*)(const Soinfo *);
using GetSoinfoFn = Soinfo *(*)();
using SoinfoUnloadFn = void (*)(Soinfo *);
using SoinfoBoolFn = bool (*)(const Soinfo *);
using SoinfoRootFn = Soinfo *(*)(const Soinfo *);
using SoinfoRefCountFn = size_t (*)(const Soinfo *);
using SoinfoIncrementRefCountFn = size_t (*)(Soinfo *);

constexpr size_t kSoinfoScanBytes = 1024;
constexpr size_t kMaxSoinfoEntries = 4096;
constexpr size_t kInvalidOffset = static_cast<size_t>(-1);

template <typename T>
bool ReadField(const void *object, size_t offset, T *value) {
    if (object == nullptr || value == nullptr || offset > kSoinfoScanBytes - sizeof(T)) {
        return false;
    }
    std::memcpy(value, static_cast<const char *>(object) + offset, sizeof(T));
    return true;
}

template <typename T>
bool WriteField(void *object, size_t offset, const T &value) {
    if (object == nullptr || offset > kSoinfoScanBytes - sizeof(T)) {
        return false;
    }
    std::memcpy(static_cast<char *>(object) + offset, &value, sizeof(T));
    return true;
}

bool SamePath(const char *left, const char *right) {
    if (left == nullptr || right == nullptr) return false;
    if (std::strcmp(left, right) == 0) return true;
    if (left[0] == '/' && std::strcmp(left + 1, right) == 0) return true;
    return right[0] == '/' && std::strcmp(left, right + 1) == 0;
}

bool IsFridaAgentPath(const char *path) {
    return SamePath(path, "/memfd:frida-agent-64.so") ||
           SamePath(path, "/memfd:frida-agent-32.so");
}

struct FridaPresence {
    bool found = false;
    bool has_tls = false;
};

int FindFridaAgentPhdrCallback(dl_phdr_info *info, size_t, void *opaque) {
    auto *presence = static_cast<FridaPresence *>(opaque);
    if (info != nullptr && presence != nullptr && IsFridaAgentPath(info->dlpi_name)) {
        presence->found = true;
        presence->has_tls = presence->has_tls || info->dlpi_tls_modid != 0;
    }
    return 0;
}

FridaPresence FindFridaAgentInProgramHeaders() {
    FridaPresence presence;
    dl_iterate_phdr(FindFridaAgentPhdrCallback, &presence);
    return presence;
}

bool AlignUp(uintptr_t value, uintptr_t alignment, uintptr_t *result) {
    if (result == nullptr || alignment == 0 || (alignment & (alignment - 1)) != 0 ||
        value > UINTPTR_MAX - (alignment - 1)) {
        return false;
    }
    *result = (value + alignment - 1) & ~(alignment - 1);
    return true;
}

struct ImageSizeQuery {
    const char *path = nullptr;
    uintptr_t load_bias = 0;
    size_t page_size = 0;
    size_t image_size = 0;
    bool found = false;
};

int FindImageSizeCallback(dl_phdr_info *info, size_t, void *opaque) {
    auto *query = static_cast<ImageSizeQuery *>(opaque);
    if (query == nullptr || info == nullptr || query->found ||
        static_cast<uintptr_t>(info->dlpi_addr) != query->load_bias) {
        return 0;
    }

    if (query->path != nullptr &&
        (info->dlpi_name == nullptr || !SamePath(info->dlpi_name, query->path))) {
        return 0;
    }

    uintptr_t min_vaddr = UINTPTR_MAX;
    uintptr_t max_vaddr = 0;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr) &phdr = info->dlpi_phdr[i];
        if (phdr.p_type != PT_LOAD || phdr.p_memsz == 0) continue;

        const uintptr_t start = static_cast<uintptr_t>(phdr.p_vaddr);
        const uintptr_t length = static_cast<uintptr_t>(phdr.p_memsz);
        if (length > UINTPTR_MAX - start) return 0;

        const uintptr_t segment_start = start & ~(query->page_size - 1);
        uintptr_t segment_end = 0;
        if (!AlignUp(start + length, query->page_size, &segment_end)) return 0;

        if (segment_start < min_vaddr) min_vaddr = segment_start;
        if (segment_end > max_vaddr) max_vaddr = segment_end;
    }

    if (min_vaddr == UINTPTR_MAX || max_vaddr <= min_vaddr) return 0;
    query->image_size = static_cast<size_t>(max_vaddr - min_vaddr);
    query->found = query->image_size != 0;
    return query->found ? 1 : 0;
}

bool GetLoadedImageSize(const char *path, uintptr_t load_bias, size_t *image_size) {
    if (image_size == nullptr) return false;
    const long page_size = sysconf(_SC_PAGESIZE);
    if (page_size <= 0 || (page_size & (page_size - 1)) != 0) return false;

    ImageSizeQuery query{
        .path = path,
        .load_bias = load_bias,
        .page_size = static_cast<size_t>(page_size),
    };
    dl_iterate_phdr(FindImageSizeCallback, &query);
    if (!query.found) return false;

    *image_size = query.image_size;
    return true;
}

bool FindUniqueSizeOffset(const Soinfo *somain, size_t main_image_size, size_t *offset) {
    bool found = false;
    size_t candidate = kInvalidOffset;

    for (size_t current = 0; current + sizeof(size_t) <= kSoinfoScanBytes;
         current += alignof(size_t)) {
        size_t value = 0;
        if (!ReadField(somain, current, &value) || value != main_image_size) continue;
        if (found) return false;
        found = true;
        candidate = current;
    }

    if (!found) return false;
    *offset = candidate;
    return true;
}

bool FindUniqueNextOffset(const Soinfo *head, const Soinfo *somain, const Soinfo *solinker,
                          const Soinfo *vdso, size_t *offset) {
    bool found = false;
    size_t candidate = kInvalidOffset;

    for (size_t current = 0; current + sizeof(void *) <= kSoinfoScanBytes;
         current += alignof(void *)) {
        void *value = nullptr;
        if (!ReadField(head, current, &value)) return false;
        if (value != somain && value != solinker && (vdso == nullptr || value != vdso)) continue;
        if (found && candidate != current) return false;
        found = true;
        candidate = current;
    }

    if (!found) return false;
    *offset = candidate;
    return true;
}

bool FindUniqueConstructorsOffset(const Soinfo *solinker, const char *solinker_path,
                                  size_t *link_map_offset, size_t *constructors_offset) {
    uintptr_t link_map_tail = 0;
    if (!AlignUp(sizeof(struct link_map), alignof(void *), &link_map_tail)) return false;

    bool found = false;
    size_t candidate_map = kInvalidOffset;
    size_t candidate_flag = kInvalidOffset;
    for (size_t current = 0; current + link_map_tail + sizeof(uint8_t) <= kSoinfoScanBytes;
         current += alignof(void *)) {
        const char *link_map_name = nullptr;
        if (!ReadField(solinker, current + offsetof(struct link_map, l_name), &link_map_name) ||
            link_map_name != solinker_path) {
            continue;
        }

        uint8_t constructors_called = 0;
        const size_t flag_offset = current + static_cast<size_t>(link_map_tail);
        if (!ReadField(solinker, flag_offset, &constructors_called) || constructors_called > 1) {
            continue;
        }
        if (found) return false;
        found = true;
        candidate_map = current;
        candidate_flag = flag_offset;
    }

    if (!found) return false;
    *link_map_offset = candidate_map;
    *constructors_offset = candidate_flag;
    return true;
}

bool RangesOverlap(size_t left, size_t left_size, size_t right, size_t right_size) {
    return left < right + right_size && right < left + left_size;
}

bool FindFridaAgent(Soinfo *head, size_t next_offset, GetRealpathFn get_realpath,
                    Soinfo **agent, const char **agent_path) {
    *agent = nullptr;
    *agent_path = nullptr;

    Soinfo *current = head;
    for (size_t count = 0; current != nullptr && count < kMaxSoinfoEntries; ++count) {
        const char *path = get_realpath(current);
        if (IsFridaAgentPath(path)) {
            if (*agent != nullptr) return false;  // Multiple matching entries: fail closed.
            *agent = current;
            *agent_path = path;
        }

        Soinfo *next = nullptr;
        if (!ReadField(current, next_offset, &next)) return false;
        current = next;
    }

    return current == nullptr;
}

class ProtectedDataScope {
public:
    ProtectedDataScope(ProtectedDataFn unprotect, ProtectedDataFn protect)
        : protect_(protect) {
        unprotect();
    }

    ~ProtectedDataScope() {
        protect_();
    }

    ProtectedDataScope(const ProtectedDataScope &) = delete;
    ProtectedDataScope &operator=(const ProtectedDataScope &) = delete;

private:
    ProtectedDataFn protect_;
};

}  // namespace

FridaTraceStatus HandleFridaLinkerTrace() {
    // Avoid private-symbol resolution and linker metadata scans in the overwhelmingly common
    // no-Frida case. dl_iterate_phdr is used only as a read-only presence check here.
    const FridaPresence presence = FindFridaAgentInProgramHeaders();
    if (!presence.found) return FridaTraceStatus::kNotPresent;
    if (presence.has_tls) {
        LOGW("Frida trace handler: agent has a TLS module; refusing linker unload.");
        return FridaTraceStatus::kUnsupported;
    }

    const auto linker = ElfSymbolCache::GetLinker();
    if (!linker || !linker->IsValid()) {
        LOGW("Frida trace handler: linker ELF image is unavailable.");
        return FridaTraceStatus::kUnsupported;
    }

    // Resolve every private linker entry point before touching linker-owned memory.
    auto protect = linker->getSymbAddress<ProtectedDataFn>(
        "__dl__ZN18ProtectedDataGuardD2Ev");
    if (protect == nullptr) {
        protect = linker->getSymbAddress<ProtectedDataFn>(
            "__dl__ZN18ProtectedDataGuardD1Ev");
    }

    auto unprotect = linker->getSymbAddress<ProtectedDataFn>(
        "__dl__ZN18ProtectedDataGuardC2Ev");
    if (unprotect == nullptr) {
        unprotect = linker->getSymbAddress<ProtectedDataFn>(
            "__dl__ZN18ProtectedDataGuardC1Ev");
    }

    const auto get_realpath = linker->getSymbAddress<GetRealpathFn>(
        "__dl__ZNK6soinfo12get_realpathEv");
    const auto is_linked =
        linker->getSymbAddress<SoinfoBoolFn>("__dl__ZNK6soinfo9is_linkedEv");
    const auto can_unload =
        linker->getSymbAddress<SoinfoBoolFn>("__dl__ZNK6soinfo10can_unloadEv");
    const auto get_local_group_root =
        linker->getSymbAddress<SoinfoRootFn>("__dl__ZNK6soinfo20get_local_group_rootEv");
    const auto get_ref_count =
        linker->getSymbAddress<SoinfoRefCountFn>("__dl__ZNK6soinfo13get_ref_countEv");
    const auto increment_ref_count =
        linker->getSymbAddress<SoinfoIncrementRefCountFn>("__dl__ZN6soinfo19increment_ref_countEv");
    const auto soinfo_unload =
        linker->getSymbPrefixFirstAddress<SoinfoUnloadFn>("__dl__ZL13soinfo_unloadP6soinfo");
    const auto get_head =
        linker->getSymbAddress<GetSoinfoFn>("__dl__Z15solist_get_headv");
    const auto get_vdso =
        linker->getSymbAddress<GetSoinfoFn>("__dl__Z15solist_get_vdsov");
    auto *somain_storage =
        linker->getSymbPrefixFirstAddress<Soinfo **>("__dl__ZL6somain");
    auto *solinker_storage =
        linker->getSymbPrefixFirstAddress<Soinfo **>("__dl__ZL8solinker");

    if (protect == nullptr || unprotect == nullptr || get_realpath == nullptr ||
        is_linked == nullptr || can_unload == nullptr || get_local_group_root == nullptr ||
        get_ref_count == nullptr || increment_ref_count == nullptr || soinfo_unload == nullptr ||
        get_head == nullptr || get_vdso == nullptr || somain_storage == nullptr ||
        solinker_storage == nullptr) {
        LOGW("Frida trace handler: required private linker symbols are unavailable; skipped.");
        return FridaTraceStatus::kUnsupported;
    }

    Soinfo *head = get_head();
    Soinfo *somain = *somain_storage;
    Soinfo *solinker = *solinker_storage;
    Soinfo *vdso = get_vdso();
    if (head == nullptr || somain == nullptr || solinker == nullptr) {
        LOGW("Frida trace handler: linker list roots are invalid; skipped.");
        return FridaTraceStatus::kInvalidState;
    }

    const char *somain_path = get_realpath(somain);
    const char *solinker_path = get_realpath(solinker);
    if (somain_path == nullptr || solinker_path == nullptr) {
        LOGW("Frida trace handler: linker root paths are invalid; skipped.");
        return FridaTraceStatus::kInvalidState;
    }

    size_t link_map_offset = kInvalidOffset;
    size_t constructors_offset = kInvalidOffset;
    if (!FindUniqueConstructorsOffset(solinker, solinker_path, &link_map_offset,
                                      &constructors_offset)) {
        LOGW("Frida trace handler: link_map layout validation failed; no changes made.");
        return FridaTraceStatus::kUnsupported;
    }

    uintptr_t main_load_bias = 0;
    if (!ReadField(somain, link_map_offset + offsetof(struct link_map, l_addr), &main_load_bias)) {
        return FridaTraceStatus::kInvalidState;
    }

    size_t main_image_size = 0;
    if (!GetLoadedImageSize(nullptr, main_load_bias, &main_image_size)) {
        LOGW("Frida trace handler: could not validate the main executable mapping.");
        return FridaTraceStatus::kUnsupported;
    }

    size_t next_offset = kInvalidOffset;
    size_t size_offset = kInvalidOffset;
    if (!FindUniqueNextOffset(head, somain, solinker, vdso, &next_offset) ||
        !FindUniqueSizeOffset(somain, main_image_size, &size_offset) ||
        RangesOverlap(next_offset, sizeof(void *), size_offset, sizeof(size_t)) ||
        RangesOverlap(next_offset, sizeof(void *), constructors_offset, sizeof(uint8_t)) ||
        RangesOverlap(size_offset, sizeof(size_t), constructors_offset, sizeof(uint8_t))) {
        LOGW("Frida trace handler: linker layout validation failed; no changes made.");
        return FridaTraceStatus::kUnsupported;
    }

    Soinfo *agent = nullptr;
    const char *agent_path = nullptr;
    if (!FindFridaAgent(head, next_offset, get_realpath, &agent, &agent_path)) {
        LOGW("Frida trace handler: linker list is ambiguous or malformed; skipped.");
        return FridaTraceStatus::kInvalidState;
    }
    if (agent == nullptr) {
        return FridaTraceStatus::kNotPresent;
    }
    if (agent == somain || agent == solinker || agent == vdso) {
        LOGW("Frida trace handler: refusing to modify a linker root entry.");
        return FridaTraceStatus::kInvalidState;
    }

    uintptr_t agent_load_bias = 0;
    if (!ReadField(agent, link_map_offset + offsetof(struct link_map, l_addr), &agent_load_bias)) {
        return FridaTraceStatus::kInvalidState;
    }

    size_t agent_image_size = 0;
    size_t recorded_agent_size = 0;
    uint8_t original_constructors_called = 0;
    if (!GetLoadedImageSize(agent_path, agent_load_bias, &agent_image_size) ||
        !ReadField(agent, size_offset, &recorded_agent_size) ||
        recorded_agent_size != agent_image_size ||
        !ReadField(agent, constructors_offset, &original_constructors_called) ||
        original_constructors_called > 1) {
        LOGW("Frida trace handler: agent mapping metadata does not validate; skipped.");
        return FridaTraceStatus::kUnsupported;
    }

    const bool agent_is_linked = is_linked(agent);
    if (agent_is_linked &&
        (get_local_group_root(agent) != agent || !can_unload(agent) || get_ref_count(agent) != 1)) {
        LOGW("Frida trace handler: agent is linked, shared, or NODELETE/GLOBAL; skipped.");
        return FridaTraceStatus::kUnsupported;
    }

    size_t *load_counter =
        linker->getSymbPrefixFirstAddress<size_t *>("__dl__ZL21g_module_load_counter");
    size_t *unload_counter =
        linker->getSymbPrefixFirstAddress<size_t *>("__dl__ZL23g_module_unload_counter");
    const size_t load_count_before = load_counter != nullptr ? *load_counter : 0;
    const size_t unload_count_before = unload_counter != nullptr ? *unload_counter : 0;

    // Keep the mapping alive (size=0), suppress its destructor, then let bionic unlink/free
    // the soinfo node. This mirrors the linker metadata operation, not a dlclose of agent code.
    const size_t empty_size = 0;
    const uint8_t constructors_not_called = 0;
    {
        ProtectedDataScope protected_data(unprotect, protect);
        if (!WriteField(agent, size_offset, empty_size) ||
            !WriteField(agent, constructors_offset, constructors_not_called)) {
            LOGE("Frida trace handler: failed to update validated linker metadata.");
            return FridaTraceStatus::kInvalidState;
        }
        soinfo_unload(agent);
    }

    // soinfo_unload may only decrement an internal reference count. Verify that the node
    // actually left the list; if it did not, restore the exact metadata we changed.
    Soinfo *remaining_agent = nullptr;
    const char *remaining_path = nullptr;
    if (!FindFridaAgent(get_head(), next_offset, get_realpath, &remaining_agent, &remaining_path)) {
        LOGE("Frida trace handler: linker list became invalid during unload.");
        return FridaTraceStatus::kInvalidState;
    }
    if (remaining_agent != nullptr) {
        ProtectedDataScope protected_data(unprotect, protect);
        const bool restored_size = WriteField(remaining_agent, size_offset, recorded_agent_size);
        const bool restored_constructors =
            WriteField(remaining_agent, constructors_offset, original_constructors_called);
        if (agent_is_linked) increment_ref_count(remaining_agent);
        if (!restored_size || !restored_constructors) {
            LOGE("Frida trace handler: failed to roll back retained agent metadata.");
            return FridaTraceStatus::kInvalidState;
        }
        LOGW("Frida trace handler: linker retained the agent; metadata was restored.");
        return FridaTraceStatus::kUnsupported;
    }

    // Restore the visible add/sub counters for every soinfo removed as part of this unload.
    // The dependency walk can remove more than one entry, so use the actual unload delta.
    size_t removed_count = 1;
    if (unload_counter != nullptr && *unload_counter >= unload_count_before) {
        const size_t unload_delta = *unload_counter - unload_count_before;
        if (unload_delta > 0) removed_count = unload_delta;
        *unload_counter = unload_count_before;
    }
    if (load_counter != nullptr && load_count_before >= removed_count) {
        *load_counter = load_count_before - removed_count;
    }

    LOGI("Frida trace handler: removed Frida agent linker metadata.");
    return FridaTraceStatus::kHandled;
}

}  // namespace vector::native
