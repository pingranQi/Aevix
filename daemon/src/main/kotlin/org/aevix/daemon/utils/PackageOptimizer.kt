package org.aevix.daemon.utils

import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.aevix.daemon.system.packageManager

/**
 * Backs the manager's "Re-optimize" action: drops an app's stale ART profiles and rebuilds its
 * `speed-profile` dexopt artifacts.
 *
 * Both steps were historically hidden `IPackageManager` binder calls (`clearApplicationProfileData`
 * / `performDexOptMode`). They are present through Android 16 (the newest AOSP source available) but
 * dropped from `framework.jar` on Android 17, where the binder calls throw `NoSuchMethodError` (see
 * #781). Since Android 14, dexopt and profiles are handled by the ART Service, which exposes the
 * same operations through its shell (`cmd package art clear-app-profiles` / `cmd package compile`)
 * independently of those binder methods. We therefore use the shell on Android 14+, falling back to
 * the binder call, and use the binder path directly on older releases.
 */
object PackageOptimizer {

  private const val TAG = "AevixOptimizer"

  private val backend: Backend =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
          FallbackBackend(primary = ShellBackend, fallback = BinderBackend)
      else BinderBackend

  /**
   * Re-optimizes [packageName]: clears its profiles, then forces a profile-guided recompile.
   *
   * `speed-profile` only AOT-compiles methods recorded in the app's reference profile, so clearing
   * first prevents the recompile from re-baking a profile captured before the module set changed.
   */
  fun optimize(packageName: String): Boolean {
    // Best-effort clear: on failure the recompile merely reuses an older profile, which still beats
    // aborting the whole action.
    runCatching { backend.clearProfiles(packageName) }
        .onFailure { Log.e(TAG, "Failed to clear profiles for $packageName", it) }
    return runCatching { backend.compile(packageName) }
        .onFailure { Log.e(TAG, "Failed to optimize $packageName", it) }
        .getOrDefault(false)
  }

  /** Each operation returns whether it succeeded. */
  private interface Backend {
    fun clearProfiles(packageName: String): Boolean

    fun compile(packageName: String): Boolean
  }

  /**
   * Runs [primary], falling back to [fallback] whenever an operation returns false or throws.
   *
   * On Android 14+ the primary is the ART Service shell and the fallback is the binder call. The
   * binder methods are still present on Android 14/15/16, so the fallback is valid there; on 17 they
   * are gone, but the shell succeeds so the fallback is never reached.
   */
  private class FallbackBackend(private val primary: Backend, private val fallback: Backend) :
      Backend {
    override fun clearProfiles(packageName: String): Boolean =
        firstSuccess({ primary.clearProfiles(packageName) }, { fallback.clearProfiles(packageName) })

    override fun compile(packageName: String): Boolean =
        firstSuccess({ primary.compile(packageName) }, { fallback.compile(packageName) })

    private fun firstSuccess(vararg attempts: () -> Boolean): Boolean =
        attempts.any { runCatching(it).getOrDefault(false) }
  }

  /** Android 14+: dexopt and profiles are owned by the ART Service, reachable through its shell. */
  private object ShellBackend : Backend {
    private const val PROCESS_TIMEOUT_SECONDS = 120L
    private const val MAX_OUTPUT_BYTES = 64 * 1024

    override fun clearProfiles(packageName: String): Boolean =
        exec("cmd", "package", "art", "clear-app-profiles", packageName).first == 0

    override fun compile(packageName: String): Boolean {
      val (exitCode, output) =
          exec("cmd", "package", "compile", "-m", "speed-profile", "-f", packageName)
      return exitCode == 0 && output.contains("Success")
    }

    private fun exec(vararg command: String): Pair<Int, String> {
      val process =
          ProcessBuilder(*command).redirectError(File("/dev/null")).start()
      val output = ByteArrayOutputStream()
      val reader =
          Thread(
              {
                runCatching {
                  process.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    var retained = 0
                    while (true) {
                      val count = input.read(buffer)
                      if (count < 0) break
                      // Drain the complete stream while retaining only bounded diagnostics.
                      val size = minOf(count, MAX_OUTPUT_BYTES - retained)
                      if (size > 0) {
                        output.write(buffer, 0, size)
                        retained += size
                      }
                    }
                  }
                }.onFailure { Log.w(TAG, "Failed to read ${command.firstOrNull()} output", it) }
              },
              "AevixPackageOptimizerOutput")
              .apply { isDaemon = true }

      reader.start()
      try {
        if (!process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
          process.destroyForcibly()
          process.waitFor(5, TimeUnit.SECONDS)
          throw IOException("${command.firstOrNull()} command timed out")
        }

        reader.join(5_000)
        if (reader.isAlive) {
          runCatching { process.inputStream.close() }
          reader.join(1_000)
        }
        if (reader.isAlive) {
          throw IOException("${command.firstOrNull()} output reader did not terminate")
        }
        return process.exitValue() to output.toString(Charsets.UTF_8.name())
      } catch (e: InterruptedException) {
        process.destroyForcibly()
        runCatching { process.waitFor(5, TimeUnit.SECONDS) }
        runCatching { process.inputStream.close() }
        runCatching { reader.join(1_000) }
        Thread.currentThread().interrupt()
        throw e
      } finally {
        if (process.isAlive) process.destroyForcibly()
      }
    }
  }

  /** Pre-14, and the Android 14+ fallback: the hidden `IPackageManager` binder calls. */
  private object BinderBackend : Backend {
    override fun clearProfiles(packageName: String): Boolean {
      val pm = packageManager ?: return false
      pm.clearApplicationProfileData(packageName)
      return true
    }

    override fun compile(packageName: String): Boolean =
        packageManager?.performDexOptMode(
            packageName,
            false, // useJitProfiles
            "speed-profile",
            true,
            true,
            null) == true
  }
}
