#!/usr/bin/env python3
"""Static guards for the v4 owner-scoped inline hook API."""

from pathlib import Path

header = Path("native/include/core/native_api.h").read_text()
registry = Path("native/include/core/inline_hook_registry.h").read_text()
native_api = Path("native/src/core/native_api.cpp").read_text()

assert "HookWithTokenFunType" in header
assert "UnhookWithTokenFunType" in header
assert "hookWithTokenFunc" in header
assert "unhookWithTokenFunc" in header
assert "version = 4" in native_api
assert "HookInlineWithToken" in header
assert "UnhookInlineToken" in header
assert "InstallHookWithToken" in registry
assert "UnhookToken" in registry
assert "UnhookLast" in registry  # v3 compatibility only
assert "UnhookInlineToken" in native_api
