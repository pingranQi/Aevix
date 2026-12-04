#!/usr/bin/env python3
"""Static guards for the fail-closed Frida linker cleanup contract."""

from pathlib import Path

header = Path("native/include/core/frida_hiding.h").read_text()
source = Path("native/src/core/frida_hiding.cpp").read_text()
module = Path("zygisk/src/main/cpp/module.cpp").read_text()
readme = Path("native/README.md").read_text()

# The implementation must resolve linker internals at runtime, not hardcode offsets.
assert "ElfSymbolCache::GetLinker()" in source
assert "__dl__ZNK6soinfo12get_realpathEv" in source
assert "__dl__Z15solist_get_headv" in source
assert "__dl__Z21solist_get_executablev" in source
assert "__dl__Z17solist_get_linkerv" in source
assert "__dl__ZN6soinfo9to_handleEv" in source
assert "FindUniqueLinkMapOffset" in source
assert "FindUniqueNextOffset" in source
assert "dl_iterate_phdr(FindImageSpan, &query)" in source
assert "process_vm_readv(getpid()" in source
assert "TryReadField(current, next_offset, &next)" in source
assert "std::atoi(sdk_text) < 23" in source
assert "FindUniqueImageSizeOffset" in source
assert "bool RangesOverlap(" in source
assert "RangesOverlap(size_offset, sizeof(size_t), link_map_offset, sizeof(link_map))" in source
assert "RangesOverlap(next_offset, sizeof(void *), constructors_offset, sizeof(bool))" in source
assert "dl_iterate_phdr(FindFridaAgentCallback, &presence)" in source
assert "presence.has_tls" in source
assert "info->dlpi_tls_modid != 0" in source
assert "target_load_bias != presence.load_bias" in source
assert "old_size != agent_span_query.span" in source
assert ".expected_path = presence.path" in source

# Never call soinfo_unload unless ownership and reference state are unambiguous.
assert "__dl__ZNK6soinfo20get_local_group_rootEv" in source
assert "__dl__ZNK6soinfo13get_ref_countEv" in source
assert "__dl__ZNK6soinfo9is_linkedEv" in source
assert "__dl__ZNK6soinfo10can_unloadEv" in source
assert 'getSymbAddress<uint64_t *>("__dl__ZL21g_module_load_counter")' in source
assert 'getSymbAddress<uint64_t *>("__dl__ZL23g_module_unload_counter")' in source
assert "uint64_t *load_counter" in source
assert "uint64_t *unload_counter" in source
assert "local_group_root != target" in source
assert "ref_count != 1" in source
assert source.index("if (!symbols.is_linked(target) || !symbols.can_unload(target))") < source.index("symbols.get_local_group_root(target)")
assert "ScopedProtectedData guard" in source
assert "dlclose(handle)" in source
assert "symbols.unload(target)" not in source

# The implementation only removes linker enumeration; it must not claim maps are hidden.
assert "its memory mapping remains intact" in source
assert "does **not** hide" in readme
assert "kUnsupportedLinker" in header
assert "kUnsafeLinkerState" in header

# Only scoped app processes are touched, after the daemon grants a Binder.
post = module[module.index("void AevixModule::postAppSpecialize"):]
binder_check = post.index("if (!binder)")
cleanup_call = post.index("HideFridaAgentFromLinker()")
manager_guard = post.rfind("if (!is_manager_app_)", 0, cleanup_call)
assert binder_check < cleanup_call
assert manager_guard != -1
assert "HideFridaAgentFromLinker()" not in module[module.index("void AevixModule::preAppSpecialize"):module.index("void AevixModule::postAppSpecialize")]
