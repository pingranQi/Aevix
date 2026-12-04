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

### Frida linker trace handling

The Zygisk module checks for the inherited `/memfd:frida-agent-32.so` and
`/memfd:frida-agent-64.so` entries in `postAppSpecialize`, after the child has
forked. It does not mutate the Zygote parent's linker state. The no-agent path
uses a read-only `dl_iterate_phdr` check and returns without resolving private
linker symbols.

An agent with a TLS module is left untouched because unloading its linker
metadata can invalidate thread-local state. When a TLS-free agent is present,
`FridaTraceHandler` resolves the required bionic
linker entry points through `ElfSymbolCache::GetLinker()`. It discovers the
relevant `soinfo` and embedded `link_map` offsets at runtime and validates the main executable's
recorded mapping size against its program headers, then validates the agent's
mapping size before changing any linker metadata. Missing symbols, ambiguous
offsets, malformed lists, or size mismatches fail closed and leave the linker
state untouched.

This is a narrow port of the Treat Wheel behavior, not a general Frida
cloaking layer. It only handles those two inherited memfd agent names; it does
not handle a Frida gadget loaded after specialization, renamed agents, runtime
attach after app startup, Frida threads, sockets, maps, or other indicators.
The implementation depends on private bionic linker symbols and layout
conventions, so successful compilation is not proof of runtime compatibility.
Before calling `soinfo_unload`, it checks the agent's linked state, local
group root, unloadability, and reference count; linked agents are handled only
when they are their own unloadable group root with a single reference. It then
verifies that `soinfo_unload` actually removed the entry; if bionic retains the
node, the handler restores the metadata and reference count it changed and
reports an unsupported result. Validate on each
supported Android release and ABI before enabling it in a production build.
A linker-layout mismatch is expected to produce a no-op, not a best-effort
memory write.

Behavioral reference: [PerformanC/Treat-Wheel-Zygisk](https://github.com/PerformanC/Treat-Wheel-Zygisk)
(AGPL-3.0). This implementation is independently authored; no upstream source
file is vendored.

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
