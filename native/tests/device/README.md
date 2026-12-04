# Aevix inline-hook and Manager device smoke matrix

This checklist requires rooted Android devices with the Aevix Zygisk module installed. Host CI
builds and contract tests do not prove ART mapping or Zygisk process-injection behavior.

## ABI matrix

The current Gradle ABI filter builds arm64-v8a only. Run all scenarios on a rooted arm64-v8a device;
do not treat armeabi-v7a as a supported install target for this branch. Record Android API level,
build fingerprint, module commit, Manager version hash, and selected backend.

## Hook and module scenarios

1. Install this branch build, reboot, and verify daemon/Manager connectivity.
2. Select Dobby; enable a test module that hooks a known Java method; verify before/after callbacks.
3. Disable that module and verify its hook is removed. Repeat with ShadowHook selected.
4. Install two hooks at the same native target, remove them in reverse order, and verify each
   original-call trampoline remains valid until its matching unhook succeeds.
5. Force an unhook failure in a test build; verify the stub remains registered for retry and that
   DobbyDestroy is not called for a ShadowHook record.
6. Keep ART compatibility disabled (default), then opt in a non-system test app. Verify the
   invalidation start and completion logs.
7. Inject a failure after one executable segment is replaced. Compare original bytes and
   /proc/self/maps before/after rollback; confirm the process remains usable.

## Manager workflow

1. Install the matching Manager APK and reboot.
2. Launch org.aevix.manager; verify the home screen appears and the process remains alive.
3. Open System Status; verify daemon connection, protocol version, and module state.
4. Change the inline-hook backend, navigate away and back, and verify the selection persists.
5. Enable/disable ART compatibility for a test app; verify package/process selection persists.
6. Force-stop and relaunch Manager; repeat the home, System Status, and configuration checks.

Suggested capture:

    adb logcat -c
    adb shell monkey -p org.aevix.manager 1
    adb logcat -d -b crash
    adb shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'


## Frida linker cleanup smoke test

This path is deliberately scoped: it runs only after the daemon returns a Binder for an app, and
does not run in the Manager or system_server.

1. Test on Android 10, 12, 14, 15, and 16 where available; record API level, build fingerprint,
   ABI, Frida version, and Aevix commit.
2. Launch a scoped app with a Frida agent already present in the zygote-derived process. Capture
   `dl_iterate_phdr` output before and after the Aevix specialization pass.
3. Confirm the Frida agent no longer appears in linker enumeration when the result is
   `kHidden`; confirm its `/proc/self/maps` mapping remains present (this feature does not rewrite
   maps).
4. Confirm ordinary libraries, app startup, JNI loading, and repeated app launches remain intact.
5. Test a TLS-bearing agent, unsupported linker symbols, and an agent with a shared/non-root load
   group; the expected result is a logged skip with no metadata mutation.
6. Confirm an agent whose recorded soinfo::size differs from its page-aligned PT_LOAD span is
   skipped before any linker metadata is written.
7. Confirm an agent that reports is_linked=false or can_unload=false is skipped before ownership
   and reference-count helpers are called; verify NODELETE libraries remain usable.
8. Launch an ordinary scoped app with no Frida agent and confirm the handler returns through its
   read-only program-header fast path without resolving private linker symbols.
9. Record dlpi_adds/dlpi_subs before and after cleanup; confirm the inherited load and cleanup
   unload are balanced without 32-bit truncation on either ELF class.
10. Exercise a synthetic linker-layout fixture with overlapping inferred fields; the handler must
    return unsupported before writing any linker metadata.
6. Repeat on 32-bit app processes where the platform provides them. Do not infer 32-bit support from
   a successful arm64-only build.

Capture logs and crashes:

    adb logcat -c
    adb shell monkey -p <scoped.package> 1
    adb logcat -d | grep -E 'Frida linker cleanup|Frida agent|Fatal signal'
    adb logcat -d -b crash
    adb shell cat /proc/<pid>/maps | grep -i frida

A passing host build is not evidence that private linker offsets match a device. Keep this feature
under review until the device matrix above is completed.
