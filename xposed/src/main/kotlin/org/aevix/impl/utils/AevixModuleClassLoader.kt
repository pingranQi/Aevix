package org.aevix.impl.utils

import android.os.Build
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import hidden.ByteBufferDexClassLoader
import java.io.File
import java.io.IOException
import java.net.URL
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import org.aevix.nativebridge.HookBridge

/**
 * Custom ClassLoader for module execution. Utilizes in-memory DEX loading to prevent the need to
 * extract module code to the disk, enhancing both security and performance during the module
 * lifecycle.
 */
class AevixModuleClassLoader : ByteBufferDexClassLoader {

    private val apkPath: String
    private val blockLegacyApi: Boolean
    private val nativeLibraryDirs = mutableListOf<File>()
    private val libraryLookupCache = ConcurrentHashMap<String, String>()
    private val missingLibraryCache = ConcurrentHashMap.newKeySet<String>()
    private val missingLibraryCacheSize = AtomicInteger()
    private val storedNativeEntries = ConcurrentHashMap<String, Set<String>>()
    private val resourceHandler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AevixURLStreamHandler(apkPath)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private constructor(
        dexBuffers: Array<ByteBuffer>,
        librarySearchPath: String?,
        parent: ClassLoader?,
        apkPath: String,
        blockLegacyApi: Boolean,
    ) : super(dexBuffers, librarySearchPath, parent) {
        this.apkPath = apkPath
        this.blockLegacyApi = blockLegacyApi
        initNativeDirs(librarySearchPath)
    }

    private constructor(
        dexBuffers: Array<ByteBuffer>,
        parent: ClassLoader?,
        apkPath: String,
        librarySearchPath: String?,
        blockLegacyApi: Boolean,
    ) : super(dexBuffers, parent) {
        this.apkPath = apkPath
        this.blockLegacyApi = blockLegacyApi
        initNativeDirs(librarySearchPath)
    }

    private fun initNativeDirs(librarySearchPath: String?) {
        val searchPath = librarySearchPath ?: ""
        nativeLibraryDirs.addAll(splitPaths(searchPath))
        nativeLibraryDirs.addAll(SYSTEM_NATIVE_LIBRARY_DIRS)
    }

    @Throws(ClassNotFoundException::class)
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        // API 102 forbids libxposed modules from calling the legacy de.robv APIs. This loader's
        // parent is the framework's own loader, which carries the legacy bridge, so refusing to
        // resolve those names here is what actually enforces it - reflective lookups against this
        // loader included, since Class.forName and loadClass both funnel through this override.
        if (blockLegacyApi && LEGACY_API_PREFIXES.any { name.startsWith(it) }) {
            throw ClassNotFoundException(
                "$name is unavailable to modules targeting Xposed API 102 or higher"
            )
        }

        synchronized(this) {
            findLoadedClass(name)?.let {
            return it
        }

        try {
            return Any::class.java.classLoader!!.loadClass(name)
        } catch (ignored: ClassNotFoundException) {}

        var fromSuper: ClassNotFoundException? = null
        try {
            return findClass(name)
        } catch (ex: ClassNotFoundException) {
            fromSuper = ex
        }

        try {
            return parent?.loadClass(name) ?: throw fromSuper
        } catch (cnfe: ClassNotFoundException) {
            throw fromSuper
        }
        }
    }

    override fun findLibrary(libraryName: String): String? {
        libraryLookupCache[libraryName]?.let { return it }
        if (libraryName in missingLibraryCache) return null

        val resolved = resolveLibrary(libraryName)
        if (resolved == null) {
            // A module can ask for arbitrary names; bound negative entries independently of the
            // positive cache so repeated misses are cheap without allowing unbounded growth.
            rememberMissingLibrary(libraryName)
            return null
        }
        return libraryLookupCache.putIfAbsent(libraryName, resolved) ?: resolved
    }

    private fun rememberMissingLibrary(libraryName: String) {
        while (true) {
            val size = missingLibraryCacheSize.get()
            if (size >= MAX_MISSING_LIBRARY_CACHE_ENTRIES) return
            if (missingLibraryCacheSize.compareAndSet(size, size + 1)) break
        }
        if (!missingLibraryCache.add(libraryName)) {
            missingLibraryCacheSize.decrementAndGet()
        }
    }

    private fun resolveLibrary(libraryName: String): String? {
        val fileName = System.mapLibraryName(libraryName)
        for (file in nativeLibraryDirs) {
            val path = file.path
            if (path.contains(ZIP_SEPARATOR)) {
                val split = path.split(ZIP_SEPARATOR, limit = 2)
                val entryName = "${split[1]}/$fileName"
                val entries =
                    storedNativeEntries.computeIfAbsent(split[0]) { archivePath ->
                        try {
                            JarFile(archivePath).use { jarFile ->
                                buildSet {
                                    val archiveEntries = jarFile.entries()
                                    while (archiveEntries.hasMoreElements()) {
                                        val entry = archiveEntries.nextElement()
                                        if (entry.name.endsWith(".so") && entry.method == ZipEntry.STORED) {
                                            add(entry.name)
                                        }
                                    }
                                }
                            }
                        } catch (e: IOException) {
                            Log.e(TAG, "Cannot open $archivePath", e)
                            emptySet()
                        }
                    }
                if (entryName in entries) {
                    return "${split[0]}$ZIP_SEPARATOR$entryName"
                }
            } else if (file.isDirectory) {
                val entryPath = File(file, fileName).path
                try {
                    val fd = Os.open(entryPath, OsConstants.O_RDONLY, 0)
                    Os.close(fd)
                    return entryPath
                } catch (ignored: ErrnoException) {}
            }
        }
        return null
    }

    override fun findResource(name: String): URL? {
        return try {
            resourceHandler.getEntryUrlOrNull(name)
        } catch (e: IOException) {
            null
        }
    }

    override fun findResources(name: String): Enumeration<URL> {
        val url = findResource(name)
        val result = if (url != null) listOf(url) else emptyList()
        return Collections.enumeration(result)
    }

    override fun toString(): String {
        return "AevixModuleClassLoader[module=$apkPath, ${super.toString()}]"
    }

    companion object {
        private const val TAG = "AevixModuleClassLoader"
        private const val ZIP_SEPARATOR = "!/"
        private const val MAX_MISSING_LIBRARY_CACHE_ENTRIES = 128

        /**
         * What the legacy API is called *here*, which is not what it is called in source: the
         * daemon rewrites `de.robv.android.xposed` in the framework dex and in every module dex
         * when dex obfuscation is on, so the name a module asks this loader for is a different
         * random string on every boot. Matching the literal package would leave the 102 rule
         * unenforced on exactly the builds that have obfuscation turned on.
         *
         * Only that package is refused. `AndroidAppHelper` and the `XResources` family are rewritten
         * by the same table and were once refused with it, but the interface names one package and
         * gives modules targeting 102 no resource API to move to.
         */
        private val LEGACY_API_PREFIXES: Array<String> by lazy {
            runCatching { HookBridge.legacyApiPrefixes() }
                .onFailure { Log.w(TAG, "Cannot resolve the legacy API prefixes", it) }
                .getOrElse { arrayOf("de.robv.android.xposed.") }
        }
        private val SYSTEM_NATIVE_LIBRARY_DIRS = splitPaths(System.getProperty("java.library.path"))

        private fun splitPaths(searchPath: String?): List<File> {
            if (searchPath.isNullOrEmpty()) return emptyList()
            return searchPath.split(File.pathSeparator).map { File(it) }
        }

        /**
         * Loads an APK into memory securely. Maps the provided [SharedMemory] instances into
         * read-only [ByteBuffer]s and cleans up the memory file descriptors once the ClassLoader is
         * fully instantiated.
         */
        @JvmStatic
        @JvmOverloads
        fun loadApk(
            apk: String,
            dexes: List<SharedMemory>,
            librarySearchPath: String,
            parent: ClassLoader?,
            blockLegacyApi: Boolean = false,
        ): ClassLoader {
            return withConsumedDexBuffers(dexes) { dexBuffers ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    AevixModuleClassLoader(
                        dexBuffers, librarySearchPath, parent, apk, blockLegacyApi
                    )
                } else {
                    AevixModuleClassLoader(
                        dexBuffers, parent, apk, librarySearchPath, blockLegacyApi
                    )
                }
            }
        }
    }
}
