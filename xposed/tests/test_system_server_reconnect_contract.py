#!/usr/bin/env python3
"""Guard system_server daemon reattachment without re-running module code."""

from pathlib import Path

root = Path(".")
bridge = (root / "zygisk/src/main/kotlin/org/aevix/service/BridgeService.kt").read_text()
client = (root / "xposed/src/main/kotlin/org/aevix/impl/core/AevixServiceClient.kt").read_text()
manager = (root / "xposed/src/main/kotlin/org/aevix/impl/core/AevixModuleManager.kt").read_text()
context = (root / "xposed/src/main/kotlin/org/aevix/impl/AevixContext.kt").read_text()
prefs = (root / "xposed/src/main/kotlin/org/aevix/impl/AevixRemotePreferences.kt").read_text()
daemon_service = (root / "daemon/src/main/kotlin/org/aevix/daemon/AevixService.kt").read_text()
framework = (root / "daemon/src/main/kotlin/org/aevix/daemon/ipc/FrameworkService.kt").read_text()
config_cache = (root / "daemon/src/main/kotlin/org/aevix/daemon/data/ConfigCache.kt").read_text()
system_server = (root / "daemon/src/main/kotlin/org/aevix/daemon/ipc/SystemServerService.kt").read_text()
aidl = (root / "services/daemon-service/src/main/aidl/org/aevix/ipc/IAevixDaemon.aidl").read_text()
native = (root / "zygisk/src/main/cpp/ipc_bridge.cpp").read_text()
module = (root / "zygisk/src/main/cpp/module.cpp").read_text()

# The bridge must authenticate itself as system_server, retain a stable life token, and only
# publish the daemon connection after the framework channel and module services are restored.
assert "private val systemServerLifeToken = Binder()" in bridge
assert "Process.myUid()" in bridge and "Process.myPid()" in bridge
assert "next.service.attachProcess(" in bridge
assert "AevixServiceClient.reconnectSystemServer(framework, next.service)" in bridge
assert bridge.index("next.service.attachProcess(") < bridge.index("AevixServiceClient.reconnectSystemServer(")
assert bridge.index("AevixServiceClient.reconnectSystemServer(") < bridge.index("next.service.dispatchSystemServerContext(")
assert bridge.index("next.service.dispatchSystemServerContext(") < bridge.index("connection = next")
assert "if (connection === this) connection = null" in bridge

# Reconnection replaces only the Binder connection; it does not reload entry classes or install hooks.
assert "fun reconnectSystemServer(appService: IFrameworkService, daemon: IAevixDaemon): Boolean" in client
assert "AevixModuleManager.reconnectSystemServerServices(daemon)" in client
assert "if (connection === this) connection = null" in client
assert "loadedVersionCode: Long" in manager and "hotReloadable: Boolean" in manager
assert "daemon.reconnectSystemModule(" in manager
assert "generation.context.reconnectService(replacement)" in manager
assert "reconnectService(replacement: IModuleService)" in context

# Existing remote-preference objects must receive a fresh subscription and apply updates that race
# the initial snapshot only after that snapshot has been installed.
assert "pending.add(Bundle(bundle))" in prefs
assert "if (subscription !== this) return" in prefs
assert "map.clear()" in prefs
assert "next.pending.forEach { applyChanges(it) }" in prefs
assert "old?.binder == next.binder && old.ready" in prefs

# The daemon exposes a narrow system_server-only rebind operation and reuses its cache-owned service.
assert "reconnectSystemModule(String packageName, long loadedVersionCode" in aidl
assert "SystemServerService.attachProcess(uid, pid, processName, heartBeat)" in daemon_service
assert 'SystemProperties.get("sys.boot_completed") == "1"' in daemon_service
assert "fun reconnectSystemModule(" in framework
assert "ModuleDatabase.systemServerModuleRows()" in framework
assert "fun getModuleService(packageName: String): IModuleService" in config_cache
assert "ConfigCache.getModuleService(packageName)" in framework
assert "mayBackfillVersion = false" in framework
assert "Binder.getCallingPid() != pid" in system_server
assert "get() = FrameworkService.isSystemServerRegistered()" in system_server

# Native startup must retry until the custom rendezvous returns the authenticated framework binder.
assert "auto framework = RequestManagerBinderFromSystemServer(env, binder.get())" in native
assert "if (framework)" in native
assert "RequestManagerBinderFromSystemServer(env_, system_binder.get())" not in module
assert "FetchInlineHookBackend(env_, effective_binder)" in module
