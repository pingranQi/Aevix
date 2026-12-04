// zygisk/src/main/cpp/framework_trace.h
#pragma once

#include <cstdint>

namespace vector::native::trace {

// Public-API-only inventory of loaded framework ELF names.
// Returns a bitmask: bit 0 = LSPosed-family, bit 1 = Vector, bit 2 = Aevix.
std::uint32_t InspectLoadedFrameworks(const char *stage);

}  // namespace vector::native::trace
