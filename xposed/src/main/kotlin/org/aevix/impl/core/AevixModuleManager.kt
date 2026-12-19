package org.aevix.impl.core

import android.os.Build
import android.os.Bundle
import android.os.Process
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.service.IXposedService
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ConcurrentHashMap
import org.aevix.ipc.HotReloadOutcome
import org.aevix.ipc.IAevixDaemon
import org.aevix.ipc.LoadedModule
import org.aevix.util.Log
import org.aevix.impl.AevixContext
import org.aevix.impl.AevixLifecycleManager
import org.aevix.impl.hooks.AevixHookBuilder
import org.aevix.impl.utils.AevixModuleClassLoader
import org.aevix.nativebridge.NativeAPI

/**
 * Responsible for loading modules into the target process. Handles ClassLoader isolation and
 * injects the framework context into the module instances.
 */
object AevixModuleManager {

    private const val TAG = "AevixModuleManager"
    private const val UID_PER_USER_RANGE = 100_000
    private const val NOT_ATTACHED = "Framework not attached"

    // Entries are weak on purpose: activeModules owns the only strong reference, and detach()
    // removes it. A reload holds a local strong list for the cycle instead.
    private class Generation(
        val classLoader: ClassLoader,
        val context: AevixContext,
        entries: List<XposedModule>,
        val isSystemServer: Boolean,
        val processName: String,
        val loadedVersionCode: Long,
        val hotReloadable: Boolean,
    ) {
        private val entryRefs = entries.map { WeakReference(it) }

        fun liveEntries(): List<XposedModule> =
            entryRefs.mapNotNull { it.get() }.filter { AevixLifecycleManager.isActive(it) }
    }

    private val generations = ConcurrentHashMap<String, Generation>()

    // Reloads are serialized per module within this process; different modules may reload in
    // parallel. The lease owns unlock so every exit path releases exactly once.
    private val reloadGate = KeyedReloadGate<String>()

    /** The class loader a loaded module runs in, or null if no generation is loaded for it. */
    fun getModuleClassLoader(packageName: String): ClassLoader? = generations[packageName]?.classLoader

    /** Packages of the modules currently loaded in this process. */
    fun loadedModulePackages(): Set<String> = generations.keys.toSet()

    /** Rebind daemon-owned services for loaded system_server generations without rerunning modules. */
    internal fun reconnectSystemServerServices(daemon: IAevixDaemon): Boolean {
        var restored = true
        generations.forEach { (packageName, generation) ->
            if (!generation.isSystemServer) return@forEach
            runCatching {
                val replacement = daemon.reconnectSystemModule(
                    packageName,
                    generation.loadedVersionCode,
                    generation.hotReloadable,
                )
                if (replacement != null && generations[packageName] === generation) {
                    if (!generation.context.reconnectService(replacement)) restored = false
                }
            }.onFailure {
                restored = false
                Log.e(TAG, "Cannot reconnect module service for $packageName", it)
            }
        }
        return restored
    }

    /**
     * Loads a module APK, instantiates its entry classes, and binds them to the Aevix framework.
     */
    fun loadModule(module: LoadedModule, isSystemServer: Boolean, processName: String): Boolean {
        val (generation, entries) =
            buildGeneration(module, isSystemServer, processName) ?: return false

        entries.forEach { AevixLifecycleManager.activeModules.add(it) }
        generations[module.packageName] = generation

        val param =
            object : ModuleLoadedParam {
                override fun isSystemServer(): Boolean = isSystemServer

                override fun getProcessName(): String = processName
            }
        entries.forEach { entry ->
            runCatching { entry.onModuleLoaded(param) }
                .onFailure { e ->
                    Log.e(TAG, "Error in onModuleLoaded for ${entry.javaClass.name}", e)
                }
        }

        // Native entry points are recorded by buildGeneration, which has to do it before the entry
        // classes run. Recording them again here would put every library name in the list the dlopen
        // hook walks twice over, and that list never shrinks.

        Log.d(TAG, "Loaded package ${module.packageName} successfully.")
        return true
    }

    private fun buildGeneration(
        module: LoadedModule,
        isSystemServer: Boolean,
        processName: String,
    ): Pair<Generation, List<XposedModule>>? =
        stageGeneration(module, isSystemServer, processName)?.instantiate()

    private class StagedGeneration(
        private val module: LoadedModule,
        private val isSystemServer: Boolean,
        private val processName: String,
        private val classLoader: ClassLoader,
        private val context: AevixContext,
        private val constructors: List<Constructor<*>>,
        private val preloadNativeLibrariesInHostLoader: Boolean,
    ) {
        fun instantiate(): Pair<Generation, List<XposedModule>>? {
            // Native entrypoints must be visible before constructors or onModuleLoaded can dlopen.
            module.code.moduleLibraryNames.forEach { libraryName ->
                NativeAPI.recordNativeEntrypoint(libraryName)
            }

            // A self-scoped module shares its APK with the app's PathClassLoader. Load its
            // native entrypoints through that loader first; loading the same .so from this
            // isolated module loader makes the app's later System.loadLibrary fail on ART.
            if (preloadNativeLibrariesInHostLoader && module.code.moduleLibraryNames.isNotEmpty()) {
                val hostLoader = XposedModule::class.java.classLoader
                check(AevixModuleManager::class.java.classLoader === hostLoader) {
                    "The framework and Xposed API are not defined by the same host ClassLoader"
                }
                module.code.moduleLibraryNames.forEach { entry ->
                    val fileName = File(entry).name
                    val libraryName =
                        fileName.removePrefix("lib").removeSuffix(".so").takeIf { it.isNotBlank() }
                    if (libraryName == null) {
                        Log.w(TAG, "Ignoring invalid native entrypoint name: $entry")
                    } else {
                        runCatching { System.loadLibrary(libraryName) }
                            .onFailure {
                                // Keep Java module loading alive. The app may load an optional
                                // library later through its own PathClassLoader.
                                Log.w(TAG, "Cannot preload self-scoped native library $entry", it)
                            }
                    }
                }
            }

            val entries = mutableListOf<XposedModule>()
            for (constructor in constructors) {
                try {
                    constructor.isAccessible = true
                    val instance = constructor.newInstance() as XposedModule
                    instance.attachFramework(context) {
                        AevixLifecycleManager.detach(instance)
                    }
                    entries.add(instance)
                } catch (t: Throwable) {
                    val className = constructor.declaringClass.name
                    Log.e(TAG, "Failed to instantiate class $className", t)
                    Log.e(TAG, describeInstantiationFailure(className, t))
                }
            }

            if (entries.isEmpty()) {
                Log.e(TAG, "No entry class could be instantiated for ${module.packageName}")
                return null
            }

            return Generation(
                classLoader,
                context,
                entries,
                isSystemServer,
                processName,
                module.versionCode,
                module.code.moduleClassNames.size == 1,
            ) to entries
        }
    }


    /**
     * Whether this module is executing in one of its own application processes.
     *
     * The UID check prevents a package sharing a process name from being mistaken for the module;
     * the process-name checks cover the default process and Android's usual ":remote" processes.
     */
    private fun isModuleOwnProcess(module: LoadedModule, processName: String): Boolean {
        val appInfo = module.applicationInfo ?: return false
        if (module.appId != Process.myUid() % UID_PER_USER_RANGE) return false
        val processBases = setOf(module.packageName, appInfo.processName).filter { it.isNotBlank() }
        return processBases.any { base ->
            processName == base || processName.startsWith("$base:")
        }
    }

    /** Resolves entry classes and constructors without executing module code. */
    private fun stageGeneration(
        module: LoadedModule,
        isSystemServer: Boolean,
        processName: String,
    ): StagedGeneration? {
        try {
            Log.d(TAG, "Staging package ${module.packageName}")

            val selfScoped = isModuleOwnProcess(module, processName)
            val librarySearchPath = buildString {
                if (isSystemServer) {
                    module.code.nativeLibraryDir?.let {
                        append(it).append(File.pathSeparator)
                    }
                } else if (!selfScoped) {
                    val abis =
                        if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS
                        else Build.SUPPORTED_32_BIT_ABIS
                    for (abi in abis) {
                        append(module.apkPath).append("!/lib/").append(abi).append(File.pathSeparator)
                    }
                }
            }

            val initLoader = XposedModule::class.java.classLoader
            val moduleClassLoader =
                AevixModuleClassLoader.loadApk(
                    module.apkPath,
                    module.code.preLoadedDexes,
                    librarySearchPath,
                    initLoader,
                    blockLegacyApi = module.code.targetApiVersion >= 102,
                )

            if (
                moduleClassLoader.loadClass(XposedModule::class.java.name).classLoader !==
                    initLoader
            ) {
                Log.e(TAG, "The Xposed API classes are compiled into ${module.packageName}")
                return null
            }

            val context =
                AevixContext(
                    packageName = module.packageName,
                    applicationInfo = module.applicationInfo,
                    service = module.service,
                    defaultExceptionMode =
                        if (module.code.exceptionPassthrough) ExceptionMode.PASSTHROUGH
                        else ExceptionMode.PROTECTIVE,
                )

            val constructors = mutableListOf<Constructor<*>>()
            val unusable = mutableListOf<String>()
            for (className in module.code.moduleClassNames) {
                val entryClass =
                    try {
                        moduleClassLoader.loadClass(className)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed to load entry class $className", t)
                        unusable += "$className could not be loaded: ${describe(t)}"
                        continue
                    }
                Log.v(TAG, "Resolving entry $entryClass")
                if (!XposedModule::class.java.isAssignableFrom(entryClass)) {
                    Log.e(TAG, "Class does not extend XposedModule: $className")
                    unusable += "$className does not extend XposedModule"
                    continue
                }
                try {
                    constructors += entryClass.getDeclaredConstructor()
                } catch (e: NoSuchMethodException) {
                    Log.e(TAG, "Entry class $className has no no-argument constructor", e)
                    val signatures = entryClass.declaredConstructors.joinToString(", ", "(", ")") {
                        constructor -> constructor.parameterTypes.joinToString(", ") { it.name }
                    }
                    unusable += "$className has no no-argument constructor; declared: $signatures"
                }
            }

            if (constructors.isEmpty()) {
                Log.e(
                    TAG,
                    "No entry class could be staged for ${module.packageName}: " +
                        unusable.joinToString("; "),
                )
                return null
            }

            return StagedGeneration(
                module,
                isSystemServer,
                processName,
                moduleClassLoader,
                context,
                constructors,
                preloadNativeLibrariesInHostLoader = selfScoped && !isSystemServer,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Fatal error staging module ${module.packageName}", t)
            return null
        }
    }
    fun hotReload(
        modulePackageName: String?,
        extras: Bundle?,
        newModule: LoadedModule?,
    ): HotReloadOutcome {
        val packageName =
            modulePackageName ?: return unsupported("Hot reload was requested without a module")
        val lease = reloadGate.tryAcquire(packageName)
            ?: return outcome(
                IXposedService.HOT_RELOAD_IN_PROGRESS,
                "A reload of $packageName is already running in this process",
            )
        return try {
            runHotReload(packageName, extras, newModule)
        } catch (t: Throwable) {
            Log.e(TAG, "Hot reload of $packageName failed", t)
            failed(describe(t))
        } finally {
            lease.close()
        }
    }

    private fun runHotReload(
        packageName: String,
        extras: Bundle?,
        newModule: LoadedModule?,
    ): HotReloadOutcome {
        if (newModule == null) {
            return unsupported("No new generation of $packageName was supplied")
        }
        val old =
            generations[packageName]
                ?: return unsupported(
                    "$packageName is not loaded in ${AevixServiceClient.processName}"
                )
        if (newModule.code.moduleClassNames.size != 1) {
            return unsupported("$packageName does not declare exactly one Java entry class")
        }

        // Keeps the old generation reachable until onHotReloaded has finished.
        val oldEntries = old.liveEntries()
        if (oldEntries.isEmpty()) {
            // Not a refusal: a null message means onHotReloading returned false, and nothing ran.
            Log.w(TAG, "No attached entry of $packageName can accept a hot reload")
            return unsupported("Every entry of $packageName has detached in this process")
        }

        val staged =
            stageGeneration(newModule, old.isSystemServer, old.processName)
                ?: return unsupported("Cannot stage a new generation of $packageName")

        // Before the callback, so registrations from inside it fail while unhook and replace work.
        // Under the hook registry's lock for this module, because a registration on another thread
        // that has already passed its own check must either finish before the freeze - and so be in
        // the list the successor is handed - or see the freeze and fail. Held for the flag write
        // only: module code never runs inside it.
        synchronized(AevixHookBuilder.lockOf(packageName)) { old.context.freeze() }

        val retiredLoader = WeakReference(old.classLoader)
        val callbackIsSystemServer = old.isSystemServer
        val callbackProcessName = old.processName
        var savedState: Any? = null
        val reloadingParam =
            object : HotReloadingParam {
                override fun getExtras(): Bundle? = extras

                override fun setSavedInstanceState(outState: Any?) {
                    retiredLoader.get()?.let { rejectOldGenerationState(outState, it) }
                    savedState = outState
                }
            }

        val accepted =
            try {
                // One refusal cancels the reload for the whole module.
                oldEntries.all { it.onHotReloading(reloadingParam) }
            } catch (t: Throwable) {
                old.context.unfreeze()
                Log.e(TAG, "onHotReloading of $packageName threw", t)
                return failed(describe(t))
            }
        if (!accepted) {
            old.context.unfreeze()
            Log.d(TAG, "$packageName refused the hot reload")
            return refusal()
        }

        // Captured after the freeze and after old code had its chance to unhook.
        val oldHandles = AevixHookBuilder.snapshotHandles(packageName)

        // Entry constructors execute module code, so defer them until retirement is accepted.
        val built = staged.instantiate()
        if (built == null) {
            old.context.unfreeze()
            return failed("Cannot instantiate the new generation of $packageName")
        }
        val (newGeneration, newEntries) = built

        oldEntries.forEach { AevixLifecycleManager.activeModules.remove(it) }
        // Active before the callback, so an entry detaching from inside it is honoured.
        newEntries.forEach { AevixLifecycleManager.activeModules.add(it) }

        val reloadedParam =
            object : HotReloadedParam {
                override fun isSystemServer(): Boolean = callbackIsSystemServer

                override fun getProcessName(): String = callbackProcessName

                override fun getExtras(): Bundle? = extras

                override fun getSavedInstanceState(): Any? = savedState

                override fun getOldHookHandles(): List<XposedInterface.HookHandle> = oldHandles
            }

        // Committed before the callback runs, because the interface releases the old generation
        // "after this callback returns or throws" - there is no rollback. A throw here leaves the
        // process running new code that has migrated some of its hooks and not others, and says so
        // through the result; rolling back could not undo the replaceHook calls the new code had
        // already made anyway, and would restore old entries whose hooks now run new hookers.
        generations[packageName] = newGeneration

        var failure: Throwable? = null
        // The default onHotReloaded already unhooks these; doing both would double-unhook.
        // Retain the retired generation only for the duration of callbacks. Parameters above
        // capture scalar values/weak references, so a module retaining them cannot pin its loader.
        synchronized(old) {
            newEntries
                .filter { AevixLifecycleManager.isActive(it) }
                .forEach {
                    if (failure != null) return@forEach
                    runCatching { it.onHotReloaded(reloadedParam) }.onFailure { t -> failure = t }
                }
        }

        // The last framework-owned reference to the old generation goes with this frame: its map
        // entry is gone, its entries are out of activeModules, and oldEntries dies on return.
        failure?.let {
            Log.e(TAG, "onHotReloaded of $packageName threw", it)
            return failed(describe(it), generationChanged = true)
        }

        Log.d(TAG, "Hot reloaded $packageName")
        return outcome(IXposedService.HOT_RELOAD_SUCCEEDED, null, generationChanged = true)
    }

    /**
     * Rejects saved state that the old generation created, which would otherwise keep the retired
     * classloader reachable through the new one. A shallow scan, as the API describes it: a
     * diagnostic aid rather than an object graph verifier.
     */
    private fun rejectOldGenerationState(state: Any?, oldClassLoader: ClassLoader) {
        if (state == null) return
        reject(state, oldClassLoader)
        when (state) {
            is Array<*> -> state.forEach { it?.let { e -> reject(e, oldClassLoader) } }
            is Collection<*> -> state.forEach { it?.let { e -> reject(e, oldClassLoader) } }
            is Map<*, *> ->
                state.forEach { (k, v) ->
                    k?.let { reject(it, oldClassLoader) }
                    v?.let { reject(it, oldClassLoader) }
                }
        }
    }

    private fun reject(value: Any, oldClassLoader: ClassLoader) {
        if (definedBy(value.javaClass, oldClassLoader)) {
            throw IllegalArgumentException(
                "Saved instance state contains ${value.javaClass.name}, which was created under " +
                    "the old module classloader"
            )
        }
    }

    private fun definedBy(clazz: Class<*>, classLoader: ClassLoader): Boolean {
        var loader: ClassLoader? =
            (if (clazz.isArray) clazz.componentType else clazz)?.classLoader
        while (loader != null) {
            if (loader === classLoader) return true
            loader = loader.parent
        }
        return false
    }

    private fun describeInstantiationFailure(className: String, throwable: Throwable): String {
        var current: Throwable? = throwable
        while (current != null) {
            val message = (current as? IllegalStateException)?.message
            if (message != null && message.contains(NOT_ATTACHED)) {
                return "$className accesses the framework in its constructor before attachFramework; " +
                    "move module initialization to onModuleLoaded"
            }
            val cause = current.cause
            current = if (cause === current) null else cause
        }
        val cause =
            if (throwable is InvocationTargetException) throwable.targetException else throwable
        return "$className constructor failed: ${describe(cause)}"
    }

    private fun outcome(
        status: Int,
        message: String?,
        refused: Boolean = false,
        generationChanged: Boolean = false,
    ) =
        HotReloadOutcome().apply {
            this.status = status
            this.message = message
            this.refused = refused
            this.generationChanged = generationChanged
        }

    private fun unsupported(message: String) =
        outcome(IXposedService.HOT_RELOAD_UNSUPPORTED, message)

    private fun failed(message: String, generationChanged: Boolean = false) =
        outcome(IXposedService.HOT_RELOAD_FAILED, message, generationChanged = generationChanged)

    private fun refusal() = outcome(IXposedService.HOT_RELOAD_FAILED, null, refused = true)

    private fun describe(t: Throwable) = "${t.javaClass.name}: ${t.message ?: "no message"}"
}
