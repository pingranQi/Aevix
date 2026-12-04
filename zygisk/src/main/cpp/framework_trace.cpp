// zygisk/src/main/cpp/framework_trace.cpp
#include "framework_trace.h"

#include <link.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <string_view>

#include <common/logging.h>

namespace vector::native::trace {
namespace {

struct ScanContext {
    const char *stage;
    std::uint32_t found;
    std::array<char, 256> first_path{};
};

constexpr bool IsPathSeparator(char c) noexcept {
    return c == '/' || c == '_' || c == '-' || c == '.';
}

char AsciiLower(char c) noexcept {
    return (c >= 'A' && c <= 'Z') ? static_cast<char>(c + ('a' - 'A')) : c;
}

// Match a complete path/name token; avoids matching unrelated names such as "not-aevix-toolkit".
bool ContainsToken(std::string_view text, std::string_view token) noexcept {
    if (token.empty() || token.size() > text.size()) return false;
    for (std::size_t i = 0; i <= text.size() - token.size(); ++i) {
        if (i != 0 && !IsPathSeparator(text[i - 1])) continue;
        if (i + token.size() < text.size() && !IsPathSeparator(text[i + token.size()])) {
            continue;
        }
        bool equal = true;
        for (std::size_t j = 0; j < token.size(); ++j) {
            if (AsciiLower(text[i + j]) != AsciiLower(token[j])) {
                equal = false;
                break;
            }
        }
        if (equal) return true;
    }
    return false;
}

bool ContainsLibraryName(std::string_view path, std::string_view name) noexcept {
    // Case-insensitive ASCII comparison; library names are normally lowercase but paths need not be.
    if (name.empty() || name.size() > path.size()) return false;
    for (std::size_t i = 0; i <= path.size() - name.size(); ++i) {
        bool equal = true;
        for (std::size_t j = 0; j < name.size(); ++j) {
            if (AsciiLower(path[i + j]) != AsciiLower(name[j])) {
                equal = false;
                break;
            }
        }
        if (equal) return true;
    }
    return false;
}

int VisitProgramHeader(dl_phdr_info *info, std::size_t, void *opaque) {
    auto *context = static_cast<ScanContext *>(opaque);
    if (info == nullptr || info->dlpi_name == nullptr || info->dlpi_name[0] == '\0') {
        return 0;
    }

    // Keep this callback allocation-free and logging-free while the linker is iterating.
    const std::string_view path(info->dlpi_name);
    std::uint32_t matched = 0;

    // LSPosed's native daemon/library naming. Do not classify shared LSPlant as LSPosed:
    // Vector and Aevix also build on LSPlant.
    if (ContainsToken(path, "lsposed") || ContainsToken(path, "lspd") ||
        ContainsLibraryName(path, "liblspd.so") ||
        ContainsLibraryName(path, "liblsposed.so")) {
        matched |= kLsposedMarker;
    }

    // Vector and Aevix are descendants of the LSPosed code lineage, not unrelated frameworks.
    // Aevix currently retains module id "zygisk_vector", so its ELF path is indistinguishable
    // from a Vector build here; this bit is therefore a lineage/name hint, not an identity proof.
    if (ContainsToken(path, "vector") || ContainsLibraryName(path, "libvector.so")) {
        matched |= kVectorMarker;
    }
    if (ContainsToken(path, "aevix") || ContainsLibraryName(path, "libaevix.so")) {
        matched |= kAevixMarker;
    }

    if (matched != 0) {
        context->found |= matched;
        if (context->first_path[0] == '\0') {
            std::snprintf(context->first_path.data(), context->first_path.size(), "%s",
                          info->dlpi_name);
        }
    }
    return 0;
}

}  // namespace

std::uint32_t InspectLoadedFrameworks(const char *stage) {
    ScanContext context{
        .stage = (stage == nullptr || stage[0] == '\0') ? "unspecified" : stage,
        .found = 0,
        .first_path = {},
    };

    // Public Bionic API; no private soinfo offsets or linker-list mutation.
    dl_iterate_phdr(VisitProgramHeader, &context);

    if (context.found == 0) {
        LOGV("No LSPosed/Vector/Aevix path markers found at stage='{}'.", context.stage);
    } else {
        // Debug-only: do not publish framework paths to release logcat.
        LOGD("Framework path marker mask=0x{:x} stage='{}' first='{}'.", context.found,
             context.stage, context.first_path.data());
    }
    return context.found;
}

}  // namespace vector::native::trace
