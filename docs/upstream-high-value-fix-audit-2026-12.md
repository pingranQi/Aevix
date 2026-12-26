# Upstream high-value fix audit (2026-12-26)

Base: `pingranQi/Aevix:master` at `9a7051ac285b63a6d6f0b90a26aba36779c7fee4`.
Compared with: `LxyaoX/Aevix:master` (17 commits ahead / 188 behind at audit time).

This is a selective audit, not a merge or rebase. No minSdk or dependency/CMake changes are imported. In particular, `e922ed5` and `df55374` are excluded to preserve Android 10–13 support; the listed duplicate CMake/dependency commits are excluded as requested.

## Commit decisions

| Commit | Finding in pingranQi/Aevix | Decision |
|---|---|---|
| `eaab3f8` | `native/src/jni/resources_hook.cpp:437-455`: `START_TAG` already has its own block around initialized locals such as `attrsSpan`. | 已修复可跳过 |
| `914456f` | `daemon/.../ManagerService.kt:161-170`: `postStartManager(pid, uid)` checks both values; `requireManager()` checks the live Binder UID. Privileged entry points call it (for example lines 309-317, 400-402, 434-436, 455-462, 701-703, 720-722 and 737-739). The companion hardening is also present: `CliSocketServer.kt` chmods the socket to 0600 and `XposedBridge.java` synchronizes `initXResources()`. | 已修复可跳过 |
| `a5526e4` | `daemon/.../ManagerService.kt:309-317`: both mutators return the AIDL Boolean result and perform `requireManager()` before mutation. | 已修复可跳过 |
| `3f9f3c4` | `zygisk/.../ParasiticManagerSystemHooker.kt:68-76`: all declared `resolveActivity` overloads are hooked. The current code also handles ROM result wrappers containing `activityInfo` (roughly lines 85-140). | 已修复可跳过 |
| `49c75bd` | The Android 17 fallback route is present in `zygisk/.../core/Main.kt` (system-server init polling thread); `SystemServerHookers.kt` has synchronized/idempotent initialization and contained callbacks; `ParasiticManagerSystemHooker.kt` handles wrapped ActivityInfo results. `ManagerService.kt` also implements the four-argument IServiceConnection callback used by Android 17. | 已修复可跳过 |
| `a87fad1` | `ModuleDatabase.kt:271-280` and subsequent statement sites use `SQLiteStatement.use`; `FileSystem.kt` closes already-created SharedMemory handles on failed module loads; `CliSocketServer.kt` closes streamed log FDs with `use`; `native/src/jni/hook_bridge.cpp:980+` validates JNI class/array allocations before use. | 已修复可跳过 |
| `7030212` | `zygisk/module/daemon` has the corrected whitespace in the zygote polling condition; `daemon/.../Cli.kt:160-166` returns cleanly for empty table rows. The ConfigCache package lookup has an explicit null guard before dereferencing applicationInfo. | 已修复可跳过 |
| `bf679cc` | `AevixStartup.kt` isolates startup stages with failure containment and separates late system-server injection; `SystemServerHookers.kt` contains system-server hook failures and serializes initialization; `AevixNativeHooker.kt` preserves the original invocation/result if a later hook fails, avoiding a second execution. Current manager resolution also guards ActivityInfo reflection. | 已修复可跳过 |
| `9d1c824` | The cache is warmed asynchronously and has a bounded readiness wait in `daemon/.../data/ConfigCache.kt` and `AevixDaemon.kt`. `zygisk/.../service/BridgeService.kt` dispatches attach calls off the Binder transaction thread with a bounded executor (4–8 workers, queue 16) and a 2s timeout. This is already bounded more tightly than the upstream cached thread pool. | 已修复可跳过 |

## Important non-port

The PID comparison added to upstream `AevixService.attachProcess` in `a87fad1` must **not** be copied literally. In this branch, app-process identity is forwarded by `system_server`: the Binder caller is system UID, while the `pid` argument identifies the target app process. Comparing `Binder.getCallingPid()` with that argument would reject legitimate app attachments. The current service authenticates the system-server caller by UID and routes the system-server registration separately; manager hand-off PID+UID validation remains in `ManagerService.postStartManager`.

## Validation plan for any future change in these areas

- Daemon restart/reconnect: kill/restart the daemon while system_server remains alive; verify Binder death clears the old connection, the replacement daemon re-registers system_server, and app attach requests recover without a system_server restart.
- Multi-user: test manager UID/PID validation across user 0 and a secondary user; verify module scope and package queries do not cross user boundaries.
- Android 10–13: build and boot API 29/30/33 images; verify no minSdk increase and exercise manager launch, module attach, and daemon reconnect.
- Android 17: verify the manager launch resolves to the Aevix manager process rather than Shell BugreportWarningActivity; inspect `AevixDiag` logs for fallback initialization and each resolveActivity overload.
- Runtime regressions: exercise empty CLI tables, repeated module enable/disable, streamed log FD delivery, failed module DEX loading, and concurrent cold-cache app starts.

## Outcome

No functional patch from the nine requested commits is missing in the audited paths. Cherry-picking them would be redundant or, for the forwarded-PID check, behavior-breaking. This branch therefore records the audit only; it intentionally changes no runtime code and preserves the existing Android 10–13 compatibility floor.
