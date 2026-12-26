#!/usr/bin/env python3
"""Static guards for the YukiPLT Native API integration contract."""

from pathlib import Path

header = Path("native/include/core/native_api.h").read_text()
source = Path("native/src/core/native_api.cpp").read_text()
external = Path("external/CMakeLists.txt").read_text()
native_cmake = Path("native/CMakeLists.txt").read_text()
readme = Path("native/README.md").read_text()

# Native API v3 is append-only: existing inline entry-point offsets stay unchanged.
assert "using HookPltFunType" in header
assert "using UnhookPltFunType" in header
assert header.index("HookFunType hookFunc") < header.index("HookPltFunType hookPltFunc")
assert header.index("UnhookFunType unhookFunc") < header.index("UnhookPltFunType unhookPltFunc")
assert ".version = 3" in source

# PLT hooks use YukiPLT C ABI and retain indeterminate recovery handles.
assert "#include <yukiplt.h>" in source
assert "yukiplt_c_image_from_soname" in source
assert "yukiplt_c_hook(" in source
assert "backup == out_handle" in source
assert "yukiplt_c_unhook(" in source
assert "owner->handle.token != 0" in source
assert "if (owner->handle.token == 0)" in source
assert "yukiplt_c_error_name(error.code)" in source

# Re-entrant dlopen must suppress native_init for any active frame of the same handle.
assert "LoadFrame::Contains(handle)" in source
assert "if (reentered) return handle;" in source
assert "(callback == nullptr || frame->callback == callback)" in source
assert "LoadFrame frame(handle, callback)" in source

# Build one static YukiPLT copy into the framework native library.
assert "add_subdirectory(yukiplt)" in external
assert "set(YUKIPLT_LIBRARY_TYPE STATIC" in external
assert "set(YUKIPLT_LTO OFF" in external
assert "    yukiplt" in native_cmake
assert "Native API v3" in readme
