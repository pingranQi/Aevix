#!/usr/bin/env python3
"""Static contract checks for the guarded Frida linker handler."""

from pathlib import Path

header = Path("native/include/core/frida_trace_handler.h").read_text()
source = Path("native/src/core/frida_trace_handler.cpp").read_text()
module = Path("zygisk/src/main/cpp/module.cpp").read_text()
readme = Path("native/README.md").read_text()

# The handler is a post-fork operation and reports unsupported layouts explicitly.
assert "enum class FridaTraceStatus" in header
assert "FridaTraceStatus HandleFridaLinkerTrace()" in header
assert "HandleFridaLinkerTrace()" in module
post = module[module.index("void AevixModule::postAppSpecialize"):
              module.index("void AevixModule::preServerSpecialize")]
assert post.index("if (!should_inject_)") < post.index("HandleFridaLinkerTrace()")
pre = module[module.index("void AevixModule::preAppSpecialize"):
             module.index("void AevixModule::postAppSpecialize")]
assert "HandleFridaLinkerTrace()" not in pre

# No-agent processes take a read-only fast path; only the two known memfd names match.
assert "FindFridaAgentInProgramHeaders()" in source
assert "if (!presence.found) return FridaTraceStatus::kNotPresent;" in source
assert "if (presence.has_tls)" in source
assert "info->dlpi_tls_modid != 0" in source
assert '"/memfd:frida-agent-64.so"' in source
assert '"/memfd:frida-agent-32.so"' in source

# All private linker entry points must resolve before metadata is touched.
for symbol in (
    "__dl__ZN18ProtectedDataGuardD2Ev",
    "__dl__ZN18ProtectedDataGuardC2Ev",
    "__dl__ZNK6soinfo12get_realpathEv",
    "__dl__ZNK6soinfo9is_linkedEv",
    "__dl__ZNK6soinfo10can_unloadEv",
    "__dl__ZNK6soinfo20get_local_group_rootEv",
    "__dl__ZNK6soinfo13get_ref_countEv",
    "__dl__ZN6soinfo19increment_ref_countEv",
    "__dl__ZL13soinfo_unloadP6soinfo",
    "__dl__Z15solist_get_headv",
    "__dl__Z15solist_get_vdsov",
    "__dl__ZL6somain",
    "__dl__ZL8solinker",
):
    assert symbol in source

# Validate unique layout offsets and both ELF mapping sizes before any writes.
assert "FindUniqueNextOffset" in source
assert "FindUniqueSizeOffset" in source
assert "FindUniqueConstructorsOffset" in source
assert "link_map_offset + offsetof(struct link_map, l_addr)" in source
assert source.index("FindUniqueConstructorsOffset(solinker") < source.index("ReadField(somain, link_map_offset")
assert "recorded_agent_size != agent_image_size" in source
assert source.index("recorded_agent_size != agent_image_size") < source.index("WriteField(agent, size_offset")
assert "RangesOverlap(next_offset" in source
assert "get_ref_count(agent) != 1" in source
assert "get_local_group_root(agent) != agent" in source
assert "increment_ref_count(remaining_agent)" in source
assert "ProtectedDataScope protected_data(unprotect, protect);" in source
assert "soinfo_unload(agent);" in source
assert "linker retained the agent; metadata was restored" in source
assert "removed Frida agent linker metadata" in source

# The documented limitations are part of the feature contract.
normalized_readme = " ".join(readme.split())
assert "does not handle a Frida gadget loaded after specialization" in normalized_readme
assert "fail closed" in readme
assert "AGPL-3.0" in readme
