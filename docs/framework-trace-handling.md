# Framework trace handling research

Status: research/design note for `feature/framework-trace-handling`.

## Scope

This note covers three distinct observation surfaces:

1. Bionic linker enumeration (`dl_iterate_phdr`).
2. Kernel VMAs exposed through `/proc/self/maps` and `/proc/self/smaps`.
3. Filesystem/procfs access paths used to inspect module artifacts and process mappings.

The current implementation in `zygisk/src/main/cpp/framework_trace.cpp` is inventory-only. It uses the public Bionic API and does not mutate linker internals, VMAs, or file contents.

## 1. Linker enumeration

### Facts

- Bionic exposes `dl_iterate_phdr()` through `<link.h>`; its public declaration is available from API 21 on 32-bit ARM and in the public Bionic header for other ABIs.
- The callback receives a `dl_phdr_info` record, including `dlpi_name`, load bias, program headers, and program-header count.
- Bionic's implementation takes the dynamic-linker mutex while iterating. Treat the callback as running inside a linker critical section: do not perform nested loader operations, invoke `dlopen/dlclose`, perform blocking I/O, or emit complex logs from the callback.
- `dl_iterate_phdr()` reports linker-known ELF objects. It is not a complete view of all VMAs: anonymous executable mappings, manually mapped ELF images, JIT regions, and mappings outside the loader's object list require a different observation surface.

### Design decision

Keep this API as a read-only diagnostic inventory. Do not replace the callback, alter its `dlpi_name`, or mutate private `soinfo`/solist structures in this phase. Private linker layouts and internal symbols vary across Android releases and vendor builds.

The current callback should remain allocation-free and log-free. Collect bounded results, then emit diagnostics after `dl_iterate_phdr()` returns.

## 2. `/proc/self/maps` and `smaps`

### Facts

The kernel generates these files from the process's current VMAs. A maps record contains:

```text
address-range perms offset device inode pathname
```

The pathname is optional. File-backed mappings may show a pathname with a ` (deleted)` suffix; anonymous mappings and special mappings may have no ordinary file path. Consequently:

- Hiding a name from the linker's enumeration does not remove or rename the corresponding VMA.
- Renaming a file or unlinking it does not erase an already-established mapping; the mapping can remain visible, often with a deleted marker.
- `smaps` exposes additional per-VMA accounting and is not interchangeable with `maps`.
- A maps reader may use stdio, raw file descriptors, positional reads, duplicated descriptors, or mapping-based access. A single pathname hook is not a complete coverage strategy.

### Design decision

Do not rewrite kernel VMA state and do not unmap executable regions that contain live code. Do not claim that a linker-only change affects procfs output.

Any future procfs compatibility work must first be scoped to a controlled test process and must preserve file-descriptor semantics, offsets, partial reads, EOF behavior, and concurrent access. It must also account for descriptor aliasing through `dup/dup2/dup3` and `fcntl(F_DUPFD*)`, as well as `read`, `pread64`, `readv`, `lseek`, `mmap`, and close/reuse races. This is not safe to add as a one-function `openat` hook.

## 3. File access paths

Potential inspection paths include procfs mapping files, procfs fd symlinks, and on-disk module artifacts. Relevant libc interfaces are not a single linear chain:

- Path resolution/open: `open`, `openat`, `fopen`, `freopen`.
- Metadata: `stat`, `lstat`, `fstatat`, `access`, `faccessat`.
- Symlink resolution: `readlink`, `readlinkat`, `realpath`.
- Descriptor reads: `read`, `pread64`, `readv`, `mmap`.
- Descriptor lifecycle/aliasing: `close`, `dup`, `dup2`, `dup3`, `fcntl`.

Hooking only PLT/GOT imports misses direct syscalls, symbols resolved outside the patched relocation tables, and calls made through other linker namespaces or already-cached function pointers. Inline hooks introduce their own ABI, instruction-relocation, and platform-version constraints.

### Design decision

Before implementing any file-access interception, add an observation-only test harness that records which APIs are actually reached on supported Android versions and ABIs. Keep hooks out of hot paths until the project has verified:

- Hook backend availability and symbol resolution in the target linker namespace.
- Correct handling of API-level differences and 32/64-bit processes.
- No recursion when the hook implementation itself opens or reads procfs.
- No locks or heap allocations on high-frequency read paths.
- Correct fd bookkeeping under duplication, close, and descriptor reuse.

Do not infer that a missing PLT relocation means a path cannot be observed.

## 4. Aevix lifetime constraints

Aevix's module installs ART inline hooks through `MakeArtHookInitInfo()`. Its inline-hook callback records invalidation targets, and its specialization path calls `SetAllowUnload(false)` after framework entry. The source comments explicitly state that ART/JNI hook trampolines point into this module.

Therefore the following are out of scope:

- Calling `dlclose()` or private `soinfo_unload()` on the active Aevix/Vector/LSPosed library.
- Removing a live ELF from private linker lists while its code or data remains referenced.
- `munmap()` of executable segments containing active hook trampolines, JNI entrypoints, callback functions, unwind metadata, or static state.
- Treating the shared `liblsplant.so` dependency as a unique framework identity marker.

A future unload operation would require a complete quiescence protocol: stop new entry, detach all hooks, prove no in-flight calls remain, release JNI/global references and callbacks, handle TLS/destructors, and only then release mappings. Aevix does not currently expose such a general-purpose protocol.

## 5. Implementation sequence

1. Keep `dl_iterate_phdr` as diagnostic-only inventory.
2. Add test fixtures for path-token classification and linker inventory.
3. Add an observation-only procfs/file-access harness, separately gated to debug builds.
4. Verify Android NDK builds for `arm64-v8a` and `armeabi-v7a`, then device behavior across supported API levels.
5. Only after coverage and lifetime behavior are proven, consider narrowly scoped compatibility hooks. Never couple trace handling to unloading active framework libraries.

## References

- Bionic public `link.h`: https://android.googlesource.com/platform/bionic/+/008dc0d50b7ffac05959eeb1ef249368844532ef/libc/include/link.h
- Bionic `dl_iterate_phdr`/linker entry points: https://android.googlesource.com/platform/bionic/+/50640170c652966c439a107d01a5e109cc496194/linker/dlfcn.cpp
- Bionic linker unload/refcount implementation: https://android.googlesource.com/platform/bionic/+/refs/heads/android14-security-release/linker/linker.cpp
- Linux `/proc/pid/maps` documentation: https://www.man7.org/linux/man-pages/man5/proc_pid_maps.5.html
- Kernel procfs documentation: https://www.kernel.org/doc/html/latest/filesystems/proc.html
