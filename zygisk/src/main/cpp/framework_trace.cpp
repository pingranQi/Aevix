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

constexpr std::uint32_t kLsposed = 1u << 0;
constexpr std::uint32_t kVector  = 1u << 1;
constexpr std::uint32_t kAevix   = 1u << 2;

struct ScanContext {
    const char *stage;
    std::uint32_t found;
    std::array<char, 256> first_path{};
};

bool ContainsAsciiCaseInsensitive(std::string_view text, std::string_view needle) noexcept {
    if (needle.empty() || needle.size() > text.size()) return false;
    for (std::size_t i = 0; i <= text.size() - needle.size(); ++i) {
        bool equal = true;
        for (std::size_t j = 0; j < needle.size(); ++j) {
            unsigned char a = static_cast<unsigned char>(text[i + j]);
            unsigned char b = static_cast<unsigned char>(needle[j]);
            if (a >= 'A' && a <= 'Z') a = static_cast<unsigned char>(a + ('a' - 'A'));
            if (b >= 'A' && b <= 'Z') b = static_cast<unsigned char>(b + ('a' - 'A'));
            if (a != b) {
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

    // Keep the callback allocation-free and logging-free while the linker is iterating.
    const std::string_view path(info->dlpi_name);
    std::uint32_t matched = 0;

    if (ContainsAsciiCaseInsensitive(path, "lsposed") ||
        ContainsAsciiCaseInsensitive(path, "liblspd") ||
        ContainsAsciiCaseInsensitive(path, "/lspd/") ||
        ContainsAsciiCaseInsensitive(path, "libxposed")) {
        matched |= kLsposed;
    }
    if (ContainsAsciiCaseInsensitive(path, "libvector") ||
        ContainsAsciiCaseInsensitive(path, "/vector/")) {
        matched |= kVector;
    }
    if (ContainsAsciiCaseInsensitive(path, "aevix")) {
        matched |= kAevix;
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

    // dl_iterate_phdr is a public Bionic interface; unlike private soinfo access,
    // it does not require Android-version-specific linker offsets or structure layouts.
    dl_iterate_phdr(VisitProgramHeader, &context);

    if (context.found == 0) {
        LOGV("No LSPosed/Vector/Aevix ELF name markers found at stage='{}'.", context.stage);
    } else {
        LOGI("Framework ELF marker mask=0x{:x} stage='{}' first='{}'.", context.found,
             context.stage, context.first_path.data());
    }
    return context.found;
}

}  // namespace vector::native::trace
