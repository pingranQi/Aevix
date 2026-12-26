package org.aevix.daemon.env

import android.net.LocalServerSocket
import android.os.Build
import android.os.FileObserver
import android.os.SELinux
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.coroutines.launch
import org.aevix.ipc.IManagerService
import org.aevix.daemon.AevixDaemon

private const val TAG = "AevixDex2Oat"

// Wrapper states mirrored directly from the IManagerService AIDL contract.
val DEX2OAT_OK = IManagerService.DEX2OAT_OK
val DEX2OAT_MOUNT_FAILED = IManagerService.DEX2OAT_MOUNT_FAILED
val DEX2OAT_SEPOLICY_INCORRECT = IManagerService.DEX2OAT_SEPOLICY_INCORRECT
val DEX2OAT_SELINUX_PERMISSIVE = IManagerService.DEX2OAT_SELINUX_PERMISSIVE
val DEX2OAT_CRASHED = IManagerService.DEX2OAT_CRASHED

object Dex2OatServer {
  private const val WRAPPER32 = "bin/dex2oat32"
  private const val WRAPPER64 = "bin/dex2oat64"
  private const val HOOKER32 = "bin/liboat_hook32.so"
  private const val HOOKER64 = "bin/liboat_hook64.so"

  private val dex2oatArray = arrayOfNulls<String>(6)
  private val fdArray = arrayOfNulls<FileDescriptor>(6)
  private var compilerOpenFailed = false

  @Volatile
  var compatibility = DEX2OAT_OK
    private set

  private external fun doMountNative(
      enabled: Boolean,
      r32: String?,
      d32: String?,
      r64: String?,
      d64: String?
  ): Boolean

  private external fun setSockCreateContext(context: String?): Boolean

  private external fun getSockPath(): String

  /** The nodes whose writes mean the SELinux state this daemon depends on may have moved. */
  private val SELINUX_NODES = listOf("/sys/fs/selinux/enforce", "/sys/fs/selinux/policy")

  /** API 29+ FileObserver multi-path constructor; API 27/28 are rejected by the installer. */
  private object SelinuxObserver :
      FileObserver(SELINUX_NODES.map(::File), FileObserver.CLOSE_WRITE) {
    override fun onEvent(event: Int, path: String?) = Dex2OatServer.onSelinuxEvent()
  }

  private fun onSelinuxEvent() {
    synchronized(this) {
      if (compatibility == DEX2OAT_CRASHED) {
        SelinuxObserver.stopWatching()
        return
      }

      // The enforce node is tri-state: read failure or unexpected content is not proof
      // that SELinux is permissive. Keep the last known mount/status until it can be read.
      val enforcing =
          runCatching {
                Files.newInputStream(Paths.get("/sys/fs/selinux/enforce")).use {
                  when (it.read()) {
                    '1'.code -> true
                    '0'.code -> false
                    else -> null
                  }
                }
              }
              .onFailure { Log.w(TAG, "Cannot read SELinux enforcing state", it) }
              .getOrNull()
      if (enforcing == null) {
        Log.w(TAG, "SELinux enforcing state is unavailable; retaining current dex2oat state")
        return
      }

      when {
        !enforcing -> {
          if (compatibility == DEX2OAT_OK && !doMount(false)) {
            compatibility = DEX2OAT_MOUNT_FAILED
            SelinuxObserver.stopWatching()
            return
          }
          compatibility = DEX2OAT_SELINUX_PERMISSIVE
        }
        hasSePolicyErrors() -> {
          if (compatibility == DEX2OAT_OK && !doMount(false)) {
            compatibility = DEX2OAT_MOUNT_FAILED
            SelinuxObserver.stopWatching()
            return
          }
          compatibility = DEX2OAT_SEPOLICY_INCORRECT
        }
        compatibility != DEX2OAT_OK -> {
          if (!doMount(true) || notMounted()) {
            doMount(false)
            compatibility = DEX2OAT_MOUNT_FAILED
            SelinuxObserver.stopWatching()
          } else {
            compatibility = DEX2OAT_OK
          }
        }
      }
    }
  }

  init {
    // A restarted daemon may find its predecessor's wrappers still mounted in init's namespace.
    // Remove those layers before opening compiler paths, or the wrapper itself becomes the stock FD.
    unmountStaleWrappers()

    if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
      // Android 10: ART still lives in the runtime APEX.
      checkAndAddDex2Oat("/apex/com.android.runtime/bin/dex2oat")
      checkAndAddDex2Oat("/apex/com.android.runtime/bin/dex2oatd")
      checkAndAddDex2Oat("/apex/com.android.runtime/bin/dex2oat64")
      checkAndAddDex2Oat("/apex/com.android.runtime/bin/dex2oatd64")
    } else {
      // Android 11+: ART compiler binaries live in the ART APEX.
      checkAndAddDex2Oat("/apex/com.android.art/bin/dex2oat32")
      checkAndAddDex2Oat("/apex/com.android.art/bin/dex2oatd32")
      checkAndAddDex2Oat("/apex/com.android.art/bin/dex2oat64")
      checkAndAddDex2Oat("/apex/com.android.art/bin/dex2oatd64")
    }

    openDex2oat(4, "/data/adb/modules/zygisk_vector/bin/liboat_hook32.so")
    openDex2oat(5, "/data/adb/modules/zygisk_vector/bin/liboat_hook64.so")
  }

  private fun compilerPaths(): List<String> =
      if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
        listOf("dex2oat", "dex2oatd", "dex2oat64", "dex2oatd64").map {
          "/apex/com.android.runtime/bin/$it"
        }
      } else {
        listOf("dex2oat32", "dex2oatd32", "dex2oat64", "dex2oatd64").map {
          "/apex/com.android.art/bin/$it"
        }
      }

  /** True when [path] currently resolves to one of this module's wrapper inodes. */
  private fun isWrapper(path: String): Boolean =
      runCatching {
            val target = Os.stat(path)
            listOf(WRAPPER32, WRAPPER64).any { wrapper ->
              runCatching {
                    val candidate = Os.stat(wrapper)
                    candidate.st_dev == target.st_dev && candidate.st_ino == target.st_ino
                  }
                  .getOrDefault(false)
            }
          }
          .getOrDefault(false)

  private fun unmountStaleWrappers() {
    // Remove one mount layer per pass; a previous daemon may have stacked mounts on the same path.
    repeat(4) {
      val targets = compilerPaths().map { path -> path.takeIf(::isWrapper) }
      if (targets.none { it != null }) return
      Log.w(TAG, "Removing stale dex2oat wrapper mounts: ${targets.filterNotNull()}")
      val removed =
          doMountNative(
              false,
              targets.getOrNull(0),
              targets.getOrNull(1),
              targets.getOrNull(2),
              targets.getOrNull(3))
      if (!removed) {
        compilerOpenFailed = true
        Log.e(TAG, "Could not remove stale dex2oat wrapper mounts")
        return
      }
    }
    val remaining = compilerPaths().filter(::isWrapper)
    if (remaining.isNotEmpty()) {
      compilerOpenFailed = true
      Log.e(TAG, "Stale dex2oat wrapper mounts remain after bounded cleanup: $remaining")
    }
  }

  private fun hasSePolicyErrors(): Boolean {
    return SELinux.checkSELinuxAccess(
        "u:r:untrusted_app:s0", "u:object_r:dex2oat_exec:s0", "file", "execute") ||
        SELinux.checkSELinuxAccess(
            "u:r:untrusted_app:s0", "u:object_r:dex2oat_exec:s0", "file", "execute_no_trans")
  }

  private fun openDex2oat(id: Int, path: String) {
    runCatching {
          fdArray[id] = Os.open(path, OsConstants.O_RDONLY, 0)
          dex2oatArray[id] = path
        }
        .onFailure { Log.w(TAG, "Failed to open $path for slot $id", it) }
  }

  private fun checkAndAddDex2Oat(path: String) {
    val file = File(path)
    if (!file.exists()) return

    // The slot this candidate took, or -1 if it failed before taking one. Tracked rather than
    // recovered with `indexOf`: the array answers "which width is available", it is not a place to
    // look a path up in, and a second reader of the cleanup should not have to prove that.
    var assignedIndex = -1
    runCatching {
          FileInputStream(file).use { fis ->
            val header = ByteArray(5)
            if (fis.read(header) != 5) return
            // Verify ELF Magic: 0x7F 'E' 'L' 'F'
            if (header[0] != 0x7F.toByte() ||
                header[1] != 'E'.code.toByte() ||
                header[2] != 'L'.code.toByte() ||
                header[3] != 'F'.code.toByte())
                return

            val is32Bit = header[4] == 1.toByte()
            val is64Bit = header[4] == 2.toByte()
            val isDebug = path.contains("dex2oatd")
            val wrapperPath = if (is32Bit) WRAPPER32 else WRAPPER64

            // This module may ship only one wrapper ABI. A stock compiler for an ABI without a
            // matching wrapper is intentionally not mounted or cached, and must not make the
            // supported ABI fail initialization.
            if (!File(wrapperPath).isFile) return

            val index =
                when {
                  is32Bit -> if (isDebug) 1 else 0
                  is64Bit -> if (isDebug) 3 else 2
                  else -> -1
                }

            if (index != -1 && dex2oatArray[index] == null) {
              // Do not publish the path or descriptor until both open and inode validation have
              // succeeded. A failure must not leave a half-initialized slot for the mount code.
              val fd = Os.open(path, OsConstants.O_RDONLY, 0)
              try {
                val compiler = Os.fstat(fd)
                val wrapper = Os.stat(wrapperPath)
                check(compiler.st_dev != wrapper.st_dev || compiler.st_ino != wrapper.st_ino) {
                  "Refusing dex2oat wrapper as stock compiler: $path"
                }
                dex2oatArray[index] = path
                fdArray[index] = fd
                assignedIndex = index
                Log.i(TAG, "Detected $path -> Assigned Index $index")
              } finally {
                if (assignedIndex != index) Os.close(fd)
              }
            }
          }
        }
        .onFailure { error ->
          compilerOpenFailed = true
          if (assignedIndex >= 0) {
            fdArray[assignedIndex]?.let { fd ->
              runCatching { Os.close(fd) }
                  .onFailure { Log.w(TAG, "Failed to close the descriptor for $path", it) }
            }
            fdArray[assignedIndex] = null
            dex2oatArray[assignedIndex] = null
          }
          Log.e(TAG, "Cannot initialize stock dex2oat binary at $path", error)
        }
  }

  private fun notMounted(): Boolean {
    for (i in 0 until 4) {
      val bin = dex2oatArray[i] ?: continue
      try {
        val apex = Os.stat("/proc/1/root$bin")
        val wrapper = Os.stat(if (i < 2) WRAPPER32 else WRAPPER64)
        if (apex.st_dev != wrapper.st_dev || apex.st_ino != wrapper.st_ino) {
          return true
        }
      } catch (e: ErrnoException) {
        // A wrapper this build does not ship is not a mount that failed. Since the module went
        // 64-bit only there is no bin/dex2oat32, and reading that ENOENT as "not mounted" made
        // start() unmount the 64-bit side, mark dex2oat incompatible and return before the
        // socket loop it was about to serve ever ran.
        if (e.errno == OsConstants.ENOENT) continue
        return true
      }
    }
    return false
  }

  private fun doMount(enabled: Boolean): Boolean =
      doMountNative(enabled, dex2oatArray[0], dex2oatArray[1], dex2oatArray[2], dex2oatArray[3])

  fun start() {
    if (compilerOpenFailed) {
      // Paths are deliberately retained until doMount(false) has restored the stock mount state.
      // Never start the socket server or SELinux observer with a missing/suspect stock compiler.
      runCatching { doMount(false) }
          .onFailure { Log.e(TAG, "Failed to disable dex2oat wrappers after initialization failure", it) }
      fdArray.indices.forEach { index ->
        fdArray[index]?.let { fd ->
          runCatching { Os.close(fd) }
              .onFailure { Log.w(TAG, "Failed to close dex2oat descriptor slot $index", it) }
        }
        fdArray[index] = null
        dex2oatArray[index] = null
      }
      compatibility = DEX2OAT_MOUNT_FAILED
      return
    }

    if (notMounted()) {
      if (!doMount(true) || notMounted()) {
        doMount(false)
        compatibility = DEX2OAT_MOUNT_FAILED
        return
      }
    }

    SelinuxObserver.startWatching()
    onSelinuxEvent()

    // Run the socket accept loop in an IO coroutine
    AevixDaemon.scope.launch { runSocketLoop() }
  }

  private fun runSocketLoop() {
    Log.i(TAG, "Dex2oat wrapper daemon start")
    val sockPath = getSockPath()
    Log.d(TAG, "wrapper path: $sockPath")

    val xposedFile = "u:object_r:xposed_file:s0"
    val dex2oatExec = "u:object_r:dex2oat_exec:s0"

    if (SELinux.checkSELinuxAccess("u:r:dex2oat:s0", dex2oatExec, "file", "execute_no_trans")) {
      SELinux.setFileContext(WRAPPER32, dex2oatExec)
      SELinux.setFileContext(WRAPPER64, dex2oatExec)
      setSockCreateContext("u:r:dex2oat:s0")
    } else {
      SELinux.setFileContext(WRAPPER32, xposedFile)
      SELinux.setFileContext(WRAPPER64, xposedFile)
      setSockCreateContext("u:r:installd:s0")
    }
    SELinux.setFileContext(HOOKER32, xposedFile)
    SELinux.setFileContext(HOOKER64, xposedFile)

    runCatching {
          // Closed by hand rather than with `use`: LocalServerSocket only implements Closeable
          // from API 28, and this daemon runs from 27. The client socket below has implemented it
          // since 17, so that one keeps `use`.
          val server = LocalServerSocket(sockPath)
          try {
            setSockCreateContext(null)
            while (true) {
              // This blocks until the C++ wrapper connects
              server.accept().use { client ->
                val input = client.inputStream
                val output = client.outputStream
                val id = input.read()
                if (id in fdArray.indices && fdArray[id] != null) {
                  client.setFileDescriptorsForSend(arrayOf(fdArray[id]!!))
                  output.write(1)
                }
              }
            }
          } finally {
            server.close()
          }
        }
        .onFailure {
          Log.e(TAG, "Dex2oat wrapper daemon crashed", it)
          if (compatibility == DEX2OAT_OK) {
            doMount(false)
            compatibility = DEX2OAT_CRASHED
          }
        }
  }
}
