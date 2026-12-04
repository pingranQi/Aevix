#!/usr/bin/env python3
"""Static guards for the YukiPLT Native API integration contract."""

from pathlib import Path

header = Path("native/include/core/native_api.h").read_text()
source = Path("native/src/core/native_api.cpp").read_text()
external = Path("external/CMakeLists.txt").read_text()
native_cmake = Path("native/CMakeLists.txt").read_text()
readme = Path("native/README.md").read_text()

# Native API remains append-only: existing inline entry-point offsets stay unchanged.
assert "using HookPltFunType" in header
assert "using UnhookPltFunType" in header
assert header.index("HookFunType hookFunc") < header.index("HookPltFunType hookPltFunc")
assert header.index("UnhookFunType unhookFunc") < header.index("UnhookPltFunType unhookPltFunc")
assert ".version = 4" in source

# PLT hooks use YukiPLT C ABI and retain indeterminate recovery handles.
assert "#include <yukiplt.h>" in source
assert "yukiplt_c_image_from_soname" in source
assert "yukiplt_c_hook(" in source
assert "backup == out_handle" in source
assert "yukiplt_c_unhook(" in source
assert "owner->handle.token != 0" in source
assert "if (owner->handle.token == 0)" in source
assert "yukiplt_c_error_name(error.code)" in source

# Build one static YukiPLT copy into the framework native library.
assert "add_subdirectory(yukiplt)" in external
assert "set(YUKIPLT_LIBRARY_TYPE STATIC" in external
assert "set(YUKIPLT_LTO OFF" in external
assert "    yukiplt" in native_cmake
assert "Native API v4" in readme


# Native API v4 exposes function imports, batches, explicit fallback and rule management.
for entry in (
    "hookPltFunctionFunc", "hookPltBatchFunc", "hookPltWithFallbackFunc",
    "addPltRuleFunc", "removePltRuleFunc", "refreshPltRulesFunc", "unhookAllPltRulesFunc",
):
    assert entry in header
for symbol in (
    "yukiplt_c_hook_function(", "yukiplt_c_hook_functions(",
    "yukiplt_c_rules_add_function(", "yukiplt_c_rules_refresh(",
    "yukiplt_c_rules_remove(", "yukiplt_c_rules_unhook(",
    "YUKIPLT_C_FEATURE_FUNCTION_IMPORTS", "YUKIPLT_C_FEATURE_REL_IMPORTS", "YUKIPLT_C_FEATURE_RULES",
):
    assert symbol in source
assert "YUKIPLT_C_SOURCE_NATIVE_ANDROID_PACKED" in source
assert "YUKIPLT_C_TYPE_GLOB_DAT" in source
assert "RTLD_NOLOAD" in source
assert "int RefreshPltRules()" in source
assert ".version = 4" in source

assert "loader_handle = loader_handle" in source
assert "dlclose(owner->loader_handle)" in source

# Loader callbacks and module initialization must execute outside the registry lock.
assert "g_initialized_module_handles.insert(handle).second" in source
assert "std::shared_ptr<const ModuleCallbackSnapshot> g_module_loaded_callbacks" in source
assert "std::atomic_load_explicit(&g_module_loaded_callbacks, std::memory_order_acquire)" in source
assert "std::atomic_store_explicit(&g_module_loaded_callbacks" in source
assert "const android_dlextinfo *extinfo" in source
assert "for (const auto &callback : *callbacks) callback(name, handle);" in source
assert "callbacks.assign(" not in source
assert "std::recursive_mutex g_module_dispatch_mutex" in source
assert "std::lock_guard<std::recursive_mutex> dispatch_lock(g_module_dispatch_mutex)" in source
assert "std::atomic<bool> g_plt_rules_initialized{false}" in source
assert "g_plt_rules_initialized.load(std::memory_order_acquire)" in source
assert "for (const auto &callback : *callbacks) callback(name, handle);" in source
assert "g_plt_rules_suspended.store(true, std::memory_order_release);" in source
unhook_all = source[source.index("int UnhookAllPltRules()"):source.index("int UnhookPlt(")]
assert unhook_all.index("g_plt_rules_suspended.store(true, std::memory_order_release);") < unhook_all.index("if (!g_plt_rules_initialized.load(std::memory_order_relaxed))")
assert "YUKIPLT_C_UNSUPPORTED_FORMAT &&" not in source
fallback = source[source.index("int HookPltWithFallback"):source.index("int AddPltRule")]
assert "YUKIPLT_C_UNSUPPORTED_FORMAT" not in fallback
assert "YUKIPLT_C_UNSUPPORTED_RELOCATION" not in fallback
assert "if ((types & YUKIPLT_C_TYPE_GLOB_DAT) != 0 && !YUKIPLT_HAS_GLOB_DAT)" in source
assert "YUKIPLT_C_TYPE_NATIVE_FUNCTIONS" in source
assert "((fallback_flags & kNativePltAllowInlineFallback) != 0 && backup == nullptr)" in source
assert "yukiplt_c_rule_report_get_info(report, &info)" in source
assert "info.summary.failed" in source
assert 'LogRuleReport("refresh", error, &report)' in source
assert 'LogRuleReport("unhook-all", error, &report)' in source
assert "int RefreshPltRulesInternal(bool resume_suspended)" in source
assert "RefreshPltRulesInternal(true)" in source
assert "RefreshPltRulesInternal(false)" in source
assert "else if (g_plt_rules_suspended.load(std::memory_order_acquire))" in source
assert "if (info.summary.failed != 0 || info.summary.retained != 0)" in source

