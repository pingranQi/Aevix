# Aevix Native Library (`native`)

## Purpose and Design Philosophy

This library provides low-level hooking and modification capabilities for the Android OS.
It is not a standalone application but a collection of components designed to be integrated into a larger loading mechanism, such as a Zygisk module.

## Architectural Breakdown

The library is organized into distinct modules, each with a clear responsibility.

### `core` - The Abstract Engine

This module defines the central abstractions and manages the runtime state. It's the conceptual heart of the library.

-   **`Context`**: An abstract base class that defines the injection lifecycle. It contains pure virtual methods like `LoadDex` and `SetupEntryClass`. The consumer of this library (e.g., the Zygisk module) must inherit from `Context` and provide the concrete implementations for these steps.
-   **`ConfigBridge`**: A simple, native-side singleton that acts as a cache for configuration data (specifically, the obfuscation map) that is fetched and provided by the consumer.
-   **`native_api`**: Hooks `do_dlopen` and calls `native_init` for registered native modules. Native API v3 exposes the existing Dobby/ShadowHook inline-hook functions and YukiPLT-backed PLT/GOT hook/unhook functions. PLT requests select one already-loaded image and one unique `JUMP_SLOT` import by name; ambiguous or unsupported imports fail without inline-hook fallback. The opaque PLT handle retains YukiPLT recovery state and must be passed by address to `unhookPltFunc` until consumed.

### PLT/GOT hooks

Native modules receive `hookPltFunc(image, symbol, replacement, original, &handle)` and
`unhookPltFunc(&handle)` through Native API v3. `image` accepts an already-loaded soname,
basename or exact path. This initial integration exposes YukiPLT's unique name-based
`JUMP_SLOT` operation only; it does not enable automatic image tracking, GLOB_DAT/APS2
selection or inline-hook fallback.

Keep original-output storage and replacement code alive until unhook succeeds, then establish
call-site quiescence before reclaiming either. If hook or unhook returns a non-success
YukiPLT error with a non-null handle, retain it and retry unhook; never discard an indeterminate
recovery handle. Successful unhook does not wait for replacement calls already in flight.

### `elf` - Symbol Resolution

This module is responsible for runtime symbol lookups in shared libraries, a critical function for native hooking.

-   **`ElfImage`**: A parser for ELF files mapped into the current process's memory. It can resolve symbols in stripped binaries by locating, decompressing (using `xz-embedded`), and parsing the `.gnu_debugdata` section. It applies a cascading lookup strategy: GNU hash -> ELF hash -> linear scan of the symbol table.
-   **`ElfSymbolCache`**: A thread-safe, lazy-initialized cache for `ElfImage` instances, providing a safe way to access common libraries like `libart.so` and the `linker`.

### `jni` - The Business Logic Interface

This is the most significant module and represents the library's primary service layer. It contains a set of JNI bridges that expose the core features to the injected Java framework code. The functionality here is the main product of the native library.

-   **`jni_bridge.h`**: Provides a set of helper macros (`AEVIX_NATIVE_METHOD`, `REGISTER_AEVIX_NATIVE_METHODS`, etc.) to standardize and simplify the tedious process of writing JNI boilerplate.
-   **`HookBridge`**: The engine for ART method hooking. It maintains a thread-safe map of all active hooks. It also includes some stability controls, such as using atomic operations to set the backup method trampoline and throwing a Java exception instead of causing a native crash if a user tries to invoke the original method of a failed hook.
-   **`ResourcesHook`**: Provides the functionality to intercept and rewrite Android's binary XML resources on the fly. It relies on non-public structures from `libandroidfw.so` and uses the `elf` module to find the necessary function symbols at runtime.
-   **`NativeApiBridge`**: The JNI counterpart to the `core/native_api`. It exposes a method for the Java framework to register the filenames of third-party native modules.

### `common` & `framework`

-   **`common`**: A collection of basic utilities, including a `fmt`-based logging system, global constants, and helper functions.
-   **`framework`**: Contains minimal C++ structure definitions that mirror those inside Android's internal `libandroidfw.so`. These are necessary to correctly interpret resource data pointers.

## 3. Build System

The library is configured with CMake to be built as a **static library (`libnative.a`)**. All external dependencies are also linked statically for maximum portability.


### Frida linker cleanup

For an app that the daemon has confirmed is in Aevix scope, `postAppSpecialize` performs a best-effort
cleanup before the framework entry point. The Manager process is excluded. The implementation
resolves private Bionic linker symbols at runtime and only attempts the operation when it can
validate the current `soinfo` layout: the `link_map::l_name` anchor, the main executable's
`PT_LOAD` span, a unique list-next pointer, the local-group root, and a reference count of one.

When the checks pass, it enters `ProtectedDataGuard`, clears the agent's linker image size and
constructor flag, resolves `soinfo::to_handle`, and calls the public `dlclose` entry. Bionic then takes its normal linker lock and `ProtectedDataGuard` while removing the agent from linker
enumeration while leaving its memory mapping intact; it does **not** hide `/proc/self/maps` or
guarantee that every Frida artifact is removed.

The operation is fail-closed: a read-only program-header scan returns immediately when no agent
is present; TLS-bearing or duplicate agents are skipped. Missing symbols, ambiguous offsets,
main/agent PT_LOAD span mismatches, a non-root agent, NODELETE/non-unloadable state,
unexpected constructor state, or a reference count other than one causes a skip. Linker internals are not a
stable Android ABI. This implementation has static contract coverage only; real-device validation
across Android releases and both ELF classes is still required before treating it as production
ready. Frida agents loaded after Aevix's `postAppSpecialize` pass are not covered by this initial
implementation.
