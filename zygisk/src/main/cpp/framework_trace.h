// zygisk/src/main/cpp/framework_trace.h
#pragma once

#include <cstdint>

namespace vector::native::trace {

// Diagnostic-only path marker mask; a bit is a name hint, not proof of active framework state.
// LSPosed, Vector and Aevix share ancestry/dependencies, so shared libraries (e.g. LSPlant)
// are deliberately not used as framework identity markers.
constexpr std::uint32_t kLsposedMarker = 1u << 0;
constexpr std::uint32_t kVectorMarker  = 1u << 1;
constexpr std::uint32_t kAevixMarker   = 1u << 2;

std::uint32_t InspectLoadedFrameworks(const char *stage);

}  // namespace vector::native::trace
