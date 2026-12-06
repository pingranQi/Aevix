#!/usr/bin/env python3
"""Guard native-library ownership for modules scoped to their own app process."""
from pathlib import Path

source = Path("xposed/src/main/kotlin/org/aevix/impl/core/AevixModuleManager.kt").read_text()
stage_start = source.index("private fun stageGeneration(")
stage_end = source.index("\n    fun hotReload(", stage_start)
stage = source[stage_start:stage_end]
instantiate_start = source.index("fun instantiate(): Pair<Generation, List<XposedModule>>?")
instantiate_end = source.index("\n    /**", instantiate_start)
instantiate = source[instantiate_start:instantiate_end]

# Self-scope is identified against the actual process UID and the module's declared app processes.
assert "private fun isModuleOwnProcess(module: LoadedModule, processName: String): Boolean" in source
assert "module.appId != Process.myUid() % UID_PER_USER_RANGE" in source
assert "processName == base || processName.startsWith(\"$base:\")" in source

# The module APK must not become the isolated loader's native-library search path in its own app.
assert "val selfScoped = isModuleOwnProcess(module, processName)" in stage
assert "} else if (!selfScoped) {" in stage
assert 'append(module.apkPath).append("!/lib/")' in stage
assert "preloadNativeLibrariesInHostLoader = selfScoped && !isSystemServer" in stage

# Register native entrypoints before loading through the host PathClassLoader, then construct entries.
record = instantiate.index("NativeAPI.recordNativeEntrypoint(libraryName)")
preload = instantiate.index("System.loadLibrary(libraryName)")
construct = instantiate.index("constructor.newInstance()")
assert record < preload < construct
assert "AevixModuleManager::class.java.classLoader === hostLoader" in instantiate
assert "removePrefix(\"lib\").removeSuffix(\".so\")" in instantiate
