#pragma once

namespace vector::native {

enum class FridaHidingResult {
    kNoAgent,
    kHidden,
    kUnsupportedLinker,
    kUnsafeLinkerState,
};

// Removes a loaded Frida agent from the Android linker's soinfo enumeration.
// The agent mapping itself is intentionally left mapped, matching the linker-list
// hiding model; /proc/self/maps is not modified by this function.
FridaHidingResult HideFridaAgentFromLinker();

}  // namespace vector::native
