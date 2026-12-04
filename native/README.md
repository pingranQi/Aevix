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
-   **`native_api`**: Hooks `do_dlopen` and calls `native_init` for registered native modules. Native API v4 preserves the v2/v3 inline and basic PLT entry offsets, then appends YukiPLT function-import, batch, rule-lifecycle and explicit inline-fallback APIs. The opaque PLT handle retains YukiPLT recovery state and must be passed by address to `unhookPltFunc` until consumed.

Module-load callbacks are published as immutable atomic snapshots. Registered native module names are matched before the original `do_dlopen` call, and their first load receives Bionic `RTLD_NODELETE`. This intentionally keeps callback code mapped for the process lifetime; it avoids trying to reopen a library from the wrong linker namespace and prevents ClassLoader collection from invalidating a stored function pointer. A hot reload that loads a distinct native-library image therefore retains the old image and its callback until process exit; restart the process to reclaim those generations. This is a deliberate safety/resource trade-off, not unload support. Native modules with callbacks therefore trade unloadability for safety and retain their native image until process exit.

Initialization is keyed by the module ELF load bias (not the opaque `dlopen` handle, which may be reused). Per-image initialization state coordinates concurrent loads without waiting for user `native_init` code. A concurrent load that arrives before the callback is published is delivered only to callbacks already registered; this avoids cross-thread loader deadlocks. User callbacks run without a global dispatch mutex and may execute concurrently on multiple loader threads. Callback implementations must be thread-safe and reentrant. Register a module library name before its first load so Aevix can apply `RTLD_NODELETE` at load time.

### PLT/GOT hooks

Native modules receive the basic `hookPltFunc(image, symbol, replacement, original, &handle)`
and `unhookPltFunc(&handle)` entry points in the v3-compatible prefix. This path keeps its
unique name-based `JUMP_SLOT` semantics. Native API v4 adds the extended function-import,
batch, rule-management and opt-in fallback entry points described below; consumers must check
`entries->version >= 4` before reading them.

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


## Native API v4: managed YukiPLT imports

Native API v4 appends function-import, batch, rule-management and opt-in fallback entries. The v2/v3 fields remain at their original offsets. Consumers must check `entries->version >= 4` before reading any appended field; v3 consumers remain layout-compatible.

- `hookPltFunctionFunc` opts into function imports. The caller selects relocation source/type masks; use `kNativePltSourceJmprel | kNativePltSourceDynamic | kNativePltSourceAndroidPacked` and `kNativePltTypeJumpSlot | kNativePltTypeGlobDat` for the normal Android RELA/APS2 coverage. On ARM32, use the REL and Android REL source bits where supported.
- `hookPltBatchFunc` installs 1..64 function-import requests into one already-loaded image under one YukiPLT transaction. Batches are per image; callers invoke it once per image.
- `addPltRuleFunc` registers a path- or basename-matched image rule. Aevix refreshes registered YukiPLT rules after each successful `do_dlopen`, after the native-module callback lock is released. Call `refreshPltRulesFunc` to cover images already loaded before rule registration.
- Rule `originals` storage is borrowed and must remain writable and alive until the rule is removed and all replacement calls have quiesced. A zero capacity disables original publication.
- `removePltRuleFunc` removes one rule; `unhookAllPltRulesFunc` restores all currently managed rule bindings and suspends automatic refresh. An explicit `refreshPltRulesFunc` resumes rule application; loader-triggered refreshes never clear this suspension. Neither operation makes replacement code safe to unload until the caller has established call-site quiescence.
- `hookPltWithFallbackFunc` is explicit opt-in. It first tries YukiPLT JUMP_SLOT/GLOB_DAT (including native packed relocation sources); fallback is attempted only for `SYMBOL_NOT_FOUND` or `NO_HASH_TABLE`; ambiguous matches, unsupported relocations/formats, permission failures and indeterminate operations never fall back. The inline hook is resolved from the already-loaded image. Inline fallback changes the function entry and therefore affects all callers, not only the selected image. The manager retains an RTLD_NOLOAD handle until unhook succeeds, pinning the target image and its dependency graph. Do not enable it when caller-scoped behavior is required.

The function-import API requires YukiPLT's `YUKIPLT_C_FEATURE_FUNCTION_IMPORTS`; REL/Android REL requests additionally require `YUKIPLT_C_FEATURE_REL_IMPORTS`. Unsupported feature combinations fail closed. YukiPLT's own selector validation rejects non-function imports and nonzero effective addends for GLOB_DAT. APS2 support is supplied by the pinned YukiPLT implementation and remains subject to its parser's format/ABI constraints.

The inline fallback validates that `dlsym` resolved the requested symbol inside the selected image itself. It uses `dladdr` plus a unique `dl_iterate_phdr` image match; dependency hits and ambiguous duplicate basenames fail closed.

The automatic loader path refreshes rules after successful `do_dlopen`; it does not interpose `dlclose` or guarantee a rule is applied before the loader returns to the original caller. The refresh is deliberately outside Aevix's module-registry mutex. Refresh/remove/unhook-all reports are summarized in native logs; nonzero `failed` or `retained` counts require investigation and recovery. Callers must retain rule replacement code and original storage for the full rule lifetime.
