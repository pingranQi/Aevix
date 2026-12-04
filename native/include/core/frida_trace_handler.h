#pragma once

#include <cstdint>

namespace vector::native {

// Result is intentionally explicit: unsupported linker layouts are a no-op.
enum class FridaTraceStatus : uint8_t {
    kNotPresent,
    kHandled,
    kUnsupported,
    kInvalidState,
};

// Handle an inherited Frida agent entry in the current process' linker list.
// Call only after fork (postAppSpecialize), never from the Zygote parent.
FridaTraceStatus HandleFridaLinkerTrace();

}  // namespace vector::native
