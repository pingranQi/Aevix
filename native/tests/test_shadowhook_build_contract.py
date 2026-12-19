#!/usr/bin/env python3
"""Static regression guards for Aevix's vendored ShadowHook build integration."""

from pathlib import Path

cmake = Path("external/CMakeLists.txt").read_text()
workflow = Path(".github/workflows/core.yml").read_text()

# Build only the selected ABI implementation and keep Aevix's linker adaptation explicit.
assert 'set(SHADOWHOOK_ARCH "arm64")' in cmake
assert 'set(SHADOWHOOK_ARCH "arm")' in cmake
assert 'list(REMOVE_ITEM SHADOWHOOK_SOURCES ${SHADOWHOOK_SRC}/sh_linker.c)' in cmake
assert '${CMAKE_CURRENT_SOURCE_DIR}/patches/shadowhook/sh_linker.c' in cmake
assert "add_library(shadowhook STATIC ${SHADOWHOOK_SOURCES})" in cmake

# Match upstream's C11/size-oriented compilation for the static integration.
assert "C_STANDARD 11" in cmake
assert "C_STANDARD_REQUIRED ON" in cmake
assert "POSITION_INDEPENDENT_CODE ON" in cmake
assert "-Os" in cmake
assert "-ffunction-sections" in cmake
assert "-fdata-sections" in cmake
assert "target_link_options(shadowhook INTERFACE -Wl,--gc-sections)" in cmake

# Upstream requires 16 KiB maximum page size for arm64 ELF load segments.
assert (
    'if (ANDROID_ABI STREQUAL "arm64-v8a")\\n'
    "        target_link_options(shadowhook INTERFACE -Wl,-z,max-page-size=16384)\\n"
    "    endif ()"
) in cmake

# Pushes to this isolated branch must run the same core regression/build workflow.
assert "optimization/shadowhook-hardening" in workflow
