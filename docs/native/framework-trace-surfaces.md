# Framework trace surfaces: linker, procfs, and file access

Status: research/design note. No procfs filtering or libc hooks are enabled by this document.

## Scope and invariant

This note covers how a process can observe loaded framework libraries through three surfaces:

1. Android dynamic-linker enumeration.
2. Kernel-generated process mapping views, especially `/proc/self/maps`.
3. Filesystem path probes through Bionic/libc and direct syscalls.

The native module must not unload or detach a library while ART/JNI trampolines, callbacks, TLS destructors, JNI references, or return addresses can still point into it. Aevix installs ART and JNI hooks before framework entry and intentionally prevents Zygisk from unloading its module afterward. Any future concealment work must preserve this lifetime invariant.

## 1. Linker enumeration

### Public surface

Use `dl_iterate_phdr()` as the supported inventory API. Its callback receives a `dl_phdr_info` snapshot, including `dlpi_name`, load bias, program-header pointer, and program-header count. Treat the callback data as borrowed and valid only for the callback's duration.

AOSP Bionic's implementation walks its internal loaded-object list and constructs `dl_phdr_info` records from linker-managed `soinfo` objects. This explains why public enumeration and private linker state are correlated; it does not make private `soinfo` layout a stable ABI.

### Do not do

- Do not hard-code `soinfo` field offsets or assume one structure layout across Android releases.
- Do not unlink nodes from the linker list or alter `link_map` pointers.
- Do not decrement reference counts or call private unload routines to make an active library disappear.
- Do not assume `dlpi_name` is a canonical path or a unique framework identity.

### Aevix implementation direction

- Keep the current allocation-free, log-free `dl_iterate_phdr` callback.
- Collect only bounded, fixed-size observations during enumeration; log after iteration.
- Correlate names with module metadata and maps records. Aevix's module id is currently `zygisk_vector`, so a Vector-like path token alone cannot distinguish the two projects.
- If an inventory is needed after startup, run it at explicit lifecycle checkpoints rather than hooking the linker itself.

## 2. `/proc/self/maps` and related procfs paths

### What the kernel reports

A maps line describes a VMA: address range, permissions, file offset, device, inode, and optional pathname. Anonymous mappings may have no pathname. File-backed mappings whose file was deleted may carry a ` (deleted)` suffix. Kernels may also expose named anonymous/shared mappings such as `[anon:name]` and `[anon_shmem:name]`.

Consequently, a path-only matcher is incomplete. A robust diagnostic parser should retain the address range, permissions, offset, device, inode, and full trailing pathname independently. It must not assume that the pathname is present or that spaces terminate it.

### Access paths to account for

- `/proc/self/maps`
- `/proc/<pid>/maps`, including the current PID
- `/proc/thread-self/maps` where supported
- An already-open maps file descriptor inherited, duplicated, or passed to another component
- Reads through `read`, `pread`, `readv`, stdio wrappers, or a mapping of the proc file
- Direct syscalls that bypass libc interposition

Intercepting only `openat` is therefore not a complete maps-observation control. Intercepting only `read` is also incomplete because the descriptor may be mapped or read through another interface.

### Design constraints for any future reader-side transformation

A correct stream transformation would need to preserve partial-read semantics and byte offsets across calls, including `lseek`, `pread`, duplicated descriptors, descriptor reuse, close, fork, and concurrent readers. It must not corrupt unrelated procfs files or ordinary files with similar names. A per-FD state table introduces synchronization and lifecycle complexity; allocating or taking contended locks on hot read paths is undesirable.

Before implementing such a layer, add tests for:
- fragmented reads with one-byte and irregular buffer sizes;
- repeated reads, EOF, rewind, and positional reads;
- duplicated and closed descriptors, including FD reuse;
- `readv`, stdio, and mmap access;
- paths containing spaces and the kernel's deleted/anonymous mapping forms;
- 32-bit and 64-bit processes.

For the current phase, prefer a read-only diagnostic pass over procfs rather than altering the process's mapping view.

## 3. Filesystem path probes

### Bionic entry points

Relevant entry points include:
- `openat` (with `open` commonly routed through it)
- `faccessat` and the platform-supported `faccessat2` syscall where present
- `newfstatat` on LP64 and `fstatat64` on older 32-bit ABI paths
- `readlinkat` (with `readlink` commonly routed through it)
- FD-based probes such as `fstat`, which do not carry a pathname

Bionic's generated syscall table is ABI-sensitive. Resolve actual exported symbols and syscall availability from the NDK/API level being built and the device runtime; do not assume every symbol exists on every Android release.

### Why a single hook is insufficient

- A caller may use a direct syscall instead of a libc wrapper.
- Relative paths depend on `dirfd`; string comparison alone does not resolve them.
- `stat`-family wrappers and their ABI-specific aliases differ across 32-bit and 64-bit builds.
- `readlinkat` can reveal the backing path of `/proc/self/fd/N` even when the original path is no longer available.
- FD-based checks can continue after the original pathname is gone.
- Linker namespaces affect symbol visibility and which implementation a caller resolves.

### Recommended implementation order

1. Build a diagnostic call-surface inventory and verify the exact Bionic symbols on target API levels.
2. Add unit tests for path classification, `dirfd` handling, `AT_FDCWD`, symlinks, deleted paths, and procfs aliases.
3. Introduce a hook backend only after confirming its behavior in the relevant linker namespaces and both ABIs.
4. Keep wrappers semantically transparent for non-target paths: preserve `errno`, return values, flags, mode arguments, and buffer-length rules.
5. Treat direct syscalls and FD-based operations as explicit coverage limitations rather than claiming complete interception.

## 4. Hooking and lifecycle constraints

- PLT/GOT hooks affect only call sites that use the patched relocation; they do not intercept direct syscalls or all intra-library calls.
- Inline hooks have instruction-set, relocation, page-protection, and concurrent-execution constraints.
- Hooking libc too early can run before the process has reached a stable specialization phase.
- Hooking after ART/JNI initialization still requires the hook library and trampoline storage to remain resident.
- Never remove an ELF mapping or release trampoline storage while any live ART/JNI hook can branch into it.
- Keep hot-path callbacks allocation-free and avoid blocking locks.

## 5. Verification matrix

For every implementation stage, verify:

- Android API levels: oldest supported, one intermediate release, and latest supported.
- ABIs: `arm64-v8a` and `armeabi-v7a` where the project supports 32-bit.
- Process types: ordinary app, manager app, and `system_server`.
- Access methods: libc wrapper, direct syscall test harness, FD duplication, stdio, and mmap.
- Failure behavior: SELinux denial, missing procfs entry, permission denial, interrupted reads, and low-memory conditions.
- Lifecycle: injection success, framework entry failure, process shutdown, and repeated fork/specialize cycles.

Useful device-side observations:

```sh
adb shell su -c 'cat /proc/$(pidof target.package)/maps | grep -Ei "aevix|vector|lsposed|lspd"'
adb logcat -d -s Aevix:V Zygisk:V
adb shell su -c 'dmesg | grep -iE "avc: denied|zygisk|aevix"'
```

These commands are diagnostics, not proof that every process-observation path has been covered.

## References

- AOSP Bionic linker implementation: https://android.googlesource.com/platform/bionic/
- AOSP Bionic syscall table: https://android.googlesource.com/platform/bionic/+/master/libc/SYSCALLS.TXT
- Linux procfs documentation: https://www.kernel.org/doc/html/latest/filesystems/proc.html
- `proc_pid_maps(5)`: https://www.man7.org/linux/man-pages/man5/proc_pid_maps.5.html
