package org.aevix.daemon.ipc

import android.content.ComponentName
import android.content.Context
import android.content.IIntentSender
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.VersionedPackage
import android.net.Uri
import android.os.Build
import android.os.Binder
import android.os.Bundle
import android.provider.Settings
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SELinux
import android.os.SystemProperties
import android.util.Log
import android.view.IWindowManager
import hidden.HiddenApiBridge
import io.github.libxposed.service.IXposedService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.aevix.ipc.DeviceUser
import org.aevix.ipc.IFrameworkInstallReceiver
import org.aevix.ipc.IManagerService
import org.aevix.ipc.ModuleLoadFailure
import org.aevix.ipc.ModuleScopeEntry
import org.aevix.ipc.ScopeEntry
import org.aevix.daemon.BuildConfig
import org.aevix.daemon.AevixDaemon
import org.aevix.daemon.data.ConfigCache
import org.aevix.daemon.data.FileSystem
import org.aevix.daemon.data.ModuleDatabase
import org.aevix.daemon.data.PreferenceStore
import org.aevix.daemon.env.Dex2OatServer
import org.aevix.daemon.env.LogcatMonitor
import org.aevix.daemon.system.*
import org.aevix.daemon.utils.InstallerVerifier
import org.aevix.daemon.utils.PackageOptimizer
import org.aevix.daemon.utils.RootImplementation
import org.aevix.daemon.utils.applyXspaceWorkaround
import org.aevix.daemon.utils.getRealUsers
import rikka.parcelablelist.ParcelableListSlice

private const val TAG = "AevixManagerService"

object ManagerService : IManagerService.Stub() {

  /** AOSP's switch for the synthesised launcher entries Android 10 introduced. */
  private const val SHOW_HIDDEN_ICON_APPS = "show_hidden_icon_apps_enabled"

  /**
   * How long [uninstallPackage] waits for the package installer to report back.
   *
   * Generous rather than tight: the work is real and a loaded device can take a while over it. What
   * it exists to bound is the case where the status never comes at all.
   */
  private const val UNINSTALL_TIMEOUT_SECONDS = 60L

  /**
   * `PackageManager.INSTALL_SUCCEEDED`, which is hidden. Written out rather than tested as `>= 0`,
   * so a future code that is neither success nor a negative `INSTALL_FAILED_*` reads as refusal.
   */
  private const val INSTALL_SUCCEEDED = 1


  private var managerPid = -1
  private var pendingManager = false

  // The same manager APK can be installed for different users; resolve each user's activity.
  private val managerIntents = mutableMapOf<Int, Intent>()

  @Volatile
  var guard: ManagerGuard? = null
    internal set

  class ManagerGuard(private val binder: IBinder, val pid: Int, val uid: Int) :
      IBinder.DeathRecipient {
    // system_server dispatches the 3-argument callback up to Android 16 and the
    // 4-argument one from Android 17 on.
    private val connection =
        object : android.app.IServiceConnection.Stub() {
          override fun connected(name: ComponentName?, service: IBinder?, dead: Boolean) {}

          override fun connected(
              name: ComponentName?,
              service: IBinder?,
              session: android.app.IBinderSession?,
              dead: Boolean
          ) {}
        }

    init {
      synchronized(ManagerService) { ManagerService.guard = this }
      runCatching {
            binder.linkToDeath(this, 0)
            if (!binder.isBinderAlive) throw RemoteException("Manager binder died during registration")
            applyXspaceWorkaround(connection)
          }
          .onFailure {
            Log.e(TAG, "ManagerGuard initialization failed", it)
            cleanup()
            clearIfCurrent()
          }
    }

    private fun clearIfCurrent() {
      synchronized(ManagerService) {
        if (ManagerService.guard === this) ManagerService.guard = null
      }
    }

    private fun cleanup() {
      runCatching { binder.unlinkToDeath(this, 0) }
      runCatching { activityManager?.unbindService(connection) }
    }

    override fun binderDied() {
      cleanup()
      // A delayed callback from an older manager must not clear a newer manager's guard.
      clearIfCurrent()
    }
  }

  @Synchronized
  fun preStartManager(): Boolean {
    Log.v(TAG, "Pre-start parasitic manager.")
    pendingManager = true
    managerPid = -1
    return true
  }

  @Synchronized
  fun tryRegisterManagerProcess(pid: Int, uid: Int, processName: String): Boolean {
    // The name first, because it is a string compare and `isManager` is a readiness latch: asked in
    // the other order, every process that forks pays for a cache the answer cannot depend on. Only
    // one process name on the device can be the manager, and it is not this one in all but one
    // case.
    if (processName != BuildConfig.DEFAULT_MANAGER_PACKAGE_NAME) return false
    if (!ConfigCache.isManager(uid)) return false

    if (pendingManager) {
      Log.v(TAG, "Parasitic manager registered.")
      pendingManager = false
    } else {
      Log.v(TAG, "Starting user-installed manager process.")
    }
    managerPid = pid
    return true
  }

  fun postStartManager(pid: Int, uid: Int): Boolean =
      pid == managerPid && ConfigCache.isManager(uid)

  /** Re-check the kernel caller on every privileged manager transaction. */
  private fun requireManager() {
    val uid = Binder.getCallingUid()
    if (!ConfigCache.isManager(uid)) {
      Log.w(TAG, "Refusing a manager-only transaction to uid=$uid")
      throw SecurityException("uid $uid is not allowed to call this")
    }
  }

  @Synchronized
  private fun getManagerIntent(userId: Int): Intent? {
    managerIntents[userId]?.let { return Intent(it) }
    runCatching {
          var intent =
              Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_INFO)
                setPackage(BuildConfig.MANAGER_INJECTED_PKG_NAME)
              }
          var ris = packageManager?.queryIntentActivitiesCompat(intent, intent.type, 0, userId)

          if (ris.isNullOrEmpty()) {
            intent.removeCategory(Intent.CATEGORY_INFO)
            intent.addCategory(Intent.CATEGORY_LAUNCHER)
            ris = packageManager?.queryIntentActivitiesCompat(intent, intent.type, 0, 0)
          }

          if (ris.isNullOrEmpty()) {
            val pkgInfo =
                packageManager?.getPackageInfoCompat(
                    BuildConfig.MANAGER_INJECTED_PKG_NAME, PackageManager.GET_ACTIVITIES, userId)
            val activity = pkgInfo?.activities?.firstOrNull { it.processName == it.packageName }
            if (activity != null) {
              intent =
                  Intent(Intent.ACTION_MAIN).apply {
                    component = ComponentName(activity.packageName, activity.name)
                  }
            } else return null
          } else {
            val activity = ris.first().activityInfo
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            intent.component = ComponentName(activity.packageName, activity.name)
          }

          intent.categories?.clear()
          intent.addCategory("${BuildConfig.DEFAULT_MANAGER_PACKAGE_NAME}.LAUNCH_MANAGER")
          intent.setPackage(BuildConfig.MANAGER_INJECTED_PKG_NAME)
          managerIntents[userId] = Intent(intent)
        }
        .onFailure { Log.e(TAG, "Failed to build manager intent for user $userId", it) }
    return managerIntents[userId]?.let { Intent(it) }
  }

  fun openManager(withData: Uri?) {
    // Launch in the foreground user; user 0 may be headless and have no launcher activity.
    val userId = runCatching { activityManager?.currentUser?.id }.getOrNull() ?: 0
    val intent = getManagerIntent(userId) ?: return
    val launchIntent = Intent(intent).apply { data = withData }
    // Negative results are `ActivityManager.START_*` errors, the positive ones are all successes.
    val result = activityManager?.startActivityAsUserCompat(launchIntent, userId) ?: -1
    if (result < 0) Log.e(TAG, "Failed to open manager: $result")
  }

  /** Fixes permissions for the WebView cache. */
  private fun fixWebViewPermissions(file: File, targetUid: Int) {
    if (!file.exists()) return

    // Set the SELinux label that allows apps to read/write shared xposed data
    SELinux.setFileContext(file.absolutePath, "u:object_r:xposed_file:s0")

    // Change ownership to the target UID (e.g., 2000)
    runCatching { android.system.Os.chown(file.absolutePath, targetUid, targetUid) }
        .onFailure { Log.e(TAG, "Failed to chown ${file.path}", it) }

    // Recurse into directories
    if (file.isDirectory) {
      file.listFiles()?.forEach { fixWebViewPermissions(it, targetUid) }
    }
  }

  private fun ensureWebViewPermission(userId: Int) {
    val targetUid = userId * PER_USER_RANGE + BuildConfig.MANAGER_INJECTED_UID
    runCatching {
          val pkgInfo =
              packageManager?.getPackageInfoCompat(BuildConfig.MANAGER_INJECTED_PKG_NAME, 0, userId)
                  ?: return@runCatching

          val dataDir =
              HiddenApiBridge.ApplicationInfo_credentialProtectedDataDir(pkgInfo.applicationInfo)
          val cacheDir = File(dataDir, "cache")

          if (!cacheDir.exists()) cacheDir.mkdirs()
          fixWebViewPermissions(cacheDir, targetUid)
        }
        .onFailure { Log.w(TAG, "WebView permission fix failed", it) }
  }

  fun obtainManagerBinder(heartbeat: IBinder, pid: Int, uid: Int): IBinder {
    ManagerGuard(heartbeat, pid, uid)
    if (ConfigCache.isManager(uid)) {
      // The WebView cache belongs to the manager appId in the caller's user.
      ensureWebViewPermission(uid / PER_USER_RANGE)
    }
    return this
  }

  fun isRunningManager(pid: Int, uid: Int): Boolean =
      pid == managerPid && ConfigCache.isManager(uid)

  override fun getProtocolVersion() = IManagerService.PROTOCOL_VERSION

  override fun getLibxposedApiVersion() = IXposedService.LIB_API

  override fun getFrameworkVersionCode() = BuildConfig.VERSION_CODE

  override fun getFrameworkVersionName() = BuildConfig.VERSION_NAME

  override fun getBuildStamp(): String? = BuildConfig.VERSION_HASH.takeIf { it.isNotBlank() }

  override fun getInstalledPackagesFromAllUsers(
      flags: Int,
      filterNoProcess: Boolean
  ): ParcelableListSlice<PackageInfo> {
    requireManager()
    return ParcelableListSlice(
        packageManager?.getInstalledPackagesFromAllUsers(flags, filterNoProcess) ?: emptyList())
  }

  override fun getEnabledModules() = ModuleDatabase.enabledModules().toList()

  /**
   * The unloadable map, as a list of rows.
   *
   * The map is exactly what the pair this replaced sent one key and one lookup at a time, so the
   * conversion is the whole of the merge. A reason of 0 is never stored — [ConfigCache] only ever
   * writes one of the three failures — so the AIDL's promise that 0 never travels holds without a
   * filter here.
   */
  override fun getModuleLoadFailures(): List<ModuleLoadFailure> =
      ConfigCache.state.unloadable.map { (pkgName, why) ->
        ModuleLoadFailure().apply {
          packageName = pkgName
          reason = why
        }
      }

  override fun setModuleEnabled(packageName: String, enabled: Boolean): Boolean {
    requireManager()
    return if (enabled) ModuleDatabase.enableModule(packageName)
    else ModuleDatabase.disableModule(packageName)
  }

  override fun setModuleScope(packageName: String, scope: MutableList<ScopeEntry>): Boolean {
    requireManager()
    return ModuleDatabase.setModuleScope(packageName, scope)
  }

  override fun getModuleScope(packageName: String) = ModuleDatabase.getModuleScope(packageName)

  override fun getModuleScopes(packageNames: MutableList<String>) =
      ModuleDatabase.getModuleScopes(packageNames)

  // Report the stored preference without forcing debug builds to keep logging enabled.
  // Debug builds default to verbose capture; the user can still turn it off and the switch reflects
  // the persisted value rather than snapping back to the build type.
  override fun isVerboseLogEnabled() = PreferenceStore.isVerboseLogEnabled()

  override fun setVerboseLogEnabled(enabled: Boolean) {
    requireManager()
    PreferenceStore.setVerboseLog(enabled)
    if (enabled) {
      LogcatMonitor.startVerbose()
      LogcatMonitor.start()
    } else {
      LogcatMonitor.stopVerbose()
    }
  }

  override fun isModuleLogEnabled() = PreferenceStore.isModuleLogEnabled()

  override fun setModuleLogEnabled(enabled: Boolean) {
    PreferenceStore.setModuleLogEnabled(enabled)
    if (enabled) {
      LogcatMonitor.startModules()
      LogcatMonitor.start()
    } else {
      LogcatMonitor.stopModules()
    }
  }

  override fun isApiProtectionEnabled() = ConfigCache.state.isApiProtectionEnabled

  override fun setApiProtectionEnabled(enabled: Boolean) {
    ConfigCache.updateApiProtectionEnabled(enabled)
  }

  override fun getInlineHookBackend() = PreferenceStore.getInlineHookBackend()

  override fun getInvalidateArtInlineHookPackages(): MutableList<String> =
      PreferenceStore.getInvalidateArtInlineHookPackages().toMutableList()

  override fun setInvalidateArtInlineHooks(packageName: String, enabled: Boolean): Boolean =
      PreferenceStore.setInvalidateArtInlineHooks(packageName, enabled)

  override fun setInlineHookBackend(backend: Int) {
    if (backend == IManagerService.INLINE_HOOK_BACKEND_DOBBY ||
        backend == IManagerService.INLINE_HOOK_BACKEND_SHADOWHOOK) {
      PreferenceStore.setInlineHookBackend(backend)
    }
  }

  override fun getLogParts(verbose: Boolean): List<String> = FileSystem.listLogParts(verbose)

  override fun getLogPart(verbose: Boolean, name: String): ParcelFileDescriptor? =
      FileSystem.openLogPart(verbose, name)?.let {
        ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
      }

  /**
   * The part being written on one of the two streams.
   *
   * The two calls this replaces were not symmetric: only the modules one asked
   * [LogcatMonitor.checkLogFile] to re-open a descriptor the reader had lost. That asymmetry is
   * kept exactly as it was rather than tidied away, because levelling it either way changes when a
   * lost descriptor is repaired, and that is a decision about the log rather than about this
   * merge.
   */
  override fun getLiveLogPart(verbose: Boolean): ParcelFileDescriptor? {
    if (!verbose) LogcatMonitor.checkLogFile()
    val file = if (verbose) LogcatMonitor.getVerboseLog() else LogcatMonitor.getModulesLog()
    return file?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
  }

  override fun startNewLogPart(verbose: Boolean) {
    LogcatMonitor.refresh(verbose)
  }

  override fun forceStopPackage(packageName: String, userId: Int) {
    requireManager()
    activityManager?.forceStopPackage(packageName, userId)
  }

  /**
   * Puts a package an existing user already holds into another user.
   *
   * Android 10 grew a fifth parameter, the permissions to allowlist, and this runs on 8.1 too.
   * `null` there is what `pm install-existing` passes: allowlist nothing extra, not grant nothing.
   */
  override fun installExistingPackageAsUser(packageName: String, userId: Int): Boolean {
    requireManager()
    val pm = packageManager ?: return false
    return runCatching {
          val status =
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                pm.installExistingPackageAsUser(
                    packageName, userId, 0, PackageManager.INSTALL_REASON_USER, null)
              } else {
                pm.installExistingPackageAsUser(
                    packageName, userId, 0, PackageManager.INSTALL_REASON_USER)
              }
          // Reporting an unnamed code as success would leave the manager claiming a module is
          // in a profile that never received it.
          if (status != INSTALL_SUCCEEDED) {
            Log.w(TAG, "install-existing of $packageName for user $userId answered $status")
          }
          status == INSTALL_SUCCEEDED
        }
        .onFailure { Log.e(TAG, "Failed to install $packageName for user $userId", it) }
        .getOrDefault(false)
  }

  override fun softReboot() {
    requireManager()
    AevixDaemon.softReboot()
  }

  /**
   * The flashed manager APK, verified, for the manager to install as an ordinary app.
   *
   * The same file and the same check as [FrameworkService.openManagerApk], which
   * serves it to the host process for injection — one APK, one signature gate, whichever way it
   * leaves the module directory.
   */
  override fun getManagerApk(): ParcelFileDescriptor? =
      runCatching {
            InstallerVerifier.verifyInstallerSignature(FileSystem.managerApkPath.toString())
            ParcelFileDescriptor.open(
                FileSystem.managerApkPath.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
          }
          .onFailure { Log.e(TAG, "Failed to open or verify manager APK", it) }
          .getOrNull()

  override fun reboot() {
    requireManager()
    powerManager?.reboot(false, null, false)
  }

  override fun uninstallPackage(packageName: String, userId: Int): Boolean {
    requireManager()
    val latch = CountDownLatch(1)
    var result = false

    val sender =
        object : IIntentSender.Stub() {
          override fun send(
              code: Int,
              intent: Intent,
              resolvedType: String?,
              whitelistToken: IBinder?,
              finishedReceiver: android.content.IIntentReceiver?,
              requiredPermission: String?,
              options: Bundle?
          ) {
            val status =
                intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            result = status == PackageInstaller.STATUS_SUCCESS
            latch.countDown()
          }

          override fun send(
              code: Int,
              intent: Intent,
              resolvedType: String?,
              finishedReceiver: android.content.IIntentReceiver?,
              requiredPermission: String?,
              options: Bundle?
          ): Int {
            send(code, intent, resolvedType, null, finishedReceiver, requiredPermission, options)
            return 0
          }
        }

    // Using reflection to wrap the AIDL stub into an Android IntentSender
    val intentSender =
        runCatching {
              val constructor =
                  IntentSender::class.java.getDeclaredConstructor(IIntentSender::class.java)
              constructor.isAccessible = true
              constructor.newInstance(sender)
            }
            .getOrNull() ?: return false

    val pkg = VersionedPackage(packageName, PackageManager.VERSION_CODE_HIGHEST)
    val allUsers = userId == IManagerService.ALL_USERS
    val flag = if (allUsers) 0x00000002 else 0 // DELETE_ALL_USERS flag

    runCatching {
          packageManager
              ?.packageInstaller
              ?.uninstall(pkg, "android", flag, intentSender, if (allUsers) 0 else userId)
        }
        .onFailure {
          return false
        }

    // Bounded, because this runs on a binder thread and the status is a broadcast the package
    // installer may never send — a device-policy refusal, a user removed mid-uninstall, a wedged
    // system service. An unbounded wait held that thread for the life of the daemon, and enough of
    // them exhaust the pool, at which point every call from the manager and from every injected
    // process queues behind an uninstall nobody is still watching.
    //
    // A timeout is not a failure of the uninstall, only of our knowledge of it, so it answers false
    // for the same reason a refusal does: the caller must not be told a package is gone on the
    // strength of a status that never arrived.
    if (!latch.await(UNINSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
      Log.w(TAG, "No uninstall status for $packageName after ${UNINSTALL_TIMEOUT_SECONDS}s")
      return false
    }
    return result
  }

  override fun isSepolicyLoaded() =
      SELinux.checkSELinuxAccess(
          "u:r:dex2oat:s0", "u:object_r:dex2oat_exec:s0", "file", "execute_no_trans")

  override fun getUsers(): List<DeviceUser> {
    return userManager?.getRealUsers()?.map {
      DeviceUser().apply {
        id = it.id
        name = it.name
      }
    } ?: emptyList()
  }

  /**
   * The users holding [packageName], by the same `isPackageAvailable` predicate
   * [getInstalledPackagesFromAllUsers] filters each user's rows by, so both mean one thing by
   * "holds". One transaction per user: enumerating every package of every user to answer a
   * question about one package is what exhausts this process's binder heap.
   *
   * Empty both for "no user holds it" and for a user service out of reach, which is why callers
   * subtract it from [getUsers] rather than inverting it.
   */
  override fun getPackageUsers(packageName: String): IntArray {
    val pm = packageManager ?: return IntArray(0)
    val users = userManager?.getRealUsers() ?: return IntArray(0)
    return users.filter { pm.isPackageAvailable(packageName, it.id, true) }.map { it.id }.toIntArray()
  }

  /**
   * The user's photo, opened for the manager to read. Null for a user that has none, which is most.
   *
   * Reflectively: the `IUserManager` stub is a plain Java library with no Android SDK on its
   * classpath, so it can name only the classes it declares and `ParcelFileDescriptor` is not one.
   */
  override fun getUserIcon(userId: Int): ParcelFileDescriptor? {
    val manager = userManager ?: return null
    return runCatching {
          manager.javaClass
              .getMethod("getUserIcon", Int::class.javaPrimitiveType)
              .invoke(manager, userId) as? ParcelFileDescriptor
        }
        .getOrNull()
  }

  override fun isSystemServerAttached() = SystemServerService.systemServerRequested

  override fun startActivityAsUser(intent: Intent, userId: Int, noUserSwitch: Boolean): Int {
    if (!noUserSwitch) {
      val currentUser = activityManager?.currentUser
      val parent = userManager?.getProfileParent(userId)?.id ?: userId
      if (currentUser != null && currentUser.id != parent) {
        if (activityManager?.switchUser(parent) == false) return -1
        val wm =
            IWindowManager.Stub.asInterface(
                android.os.ServiceManager.getService(Context.WINDOW_SERVICE))
        wm?.lockNow(null)
      }
    }
    return activityManager?.startActivityAsUserCompat(intent, userId) ?: -1
  }

  override fun queryIntentActivitiesAsUser(
      intent: Intent,
      flags: Int,
      userId: Int
  ): ParcelableListSlice<ResolveInfo> {
    return ParcelableListSlice(
        packageManager?.queryIntentActivitiesCompat(intent, intent.type, flags, userId)
            ?: emptyList())
  }

  override fun isDex2OatInliningDisabled() =
      SystemProperties.get("dalvik.vm.dex2oat-flags").contains("--inline-max-code-units=0")

  /**
   * Android 10 and later synthesise a launcher entry for an installed app that declares none, and
   * `show_hidden_icon_apps_enabled` is the switch for that: 1 shows them, 0 leaves them hidden.
   *
   * Read and written by running `settings`, which is neither laziness nor a shortcut. Two in-process
   * routes were tried on a Pixel 6 running Android 17 and both are closed to this process:
   *
   *  * The original code called `IContentProvider.call` with the pre-Android-12 signature, the one
   *    without an `AttributionSource`. That method has not existed since Android 12, so every press
   *    threw `NoSuchMethodError` — logged at warning level, swallowed, and the switch moved anyway.
   *  * Going through `ActivityThread.getSystemContext().getContentResolver()` then fails at the
   *    other end: `SecurityException: Unable to find app for caller … when getting content provider
   *    settings`. The daemon has an ActivityThread but no application record, so the system will
   *    not hand it a provider.
   *
   * The command is stable across versions in a way that the hidden binder interface demonstrably is
   * not, and the daemon is root, so it is entitled to run it. This codebase already shells out for
   * module installs and for dex2oat.
   */
  override fun setForcedLauncherIcons(force: Boolean) {
    runCatching { settingsCommand("put", if (force) "1" else "0") }
        .onFailure { Log.w(TAG, "setForcedLauncherIcons failed", it) }
  }

  override fun isForcedLauncherIcons(): Boolean =
      runCatching {
            // Unset must read as the platform default of 1, not as "off" — otherwise the switch
            // shows the opposite of what the system is doing on every device where nobody has
            // touched it.
            settingsCommand("get")?.trim().let { it.isNullOrEmpty() || it == "null" || it == "1" }
          }
          .getOrDefault(true)

  private fun settingsCommand(verb: String, value: String? = null): String? {
    val command = buildList {
      add("settings")
      add(verb)
      add("global")
      add(SHOW_HIDDEN_ICON_APPS)
      value?.let { add(it) }
    }
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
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
                    // Keep draining after the cap so the child cannot block on a full pipe.
                    val size = minOf(count, 64 * 1024 - retained)
                    if (size > 0) {
                      output.write(buffer, 0, size)
                      retained += size
                    }
                  }
                }
              }.onFailure { Log.w(TAG, "Failed to read settings command output", it) }
            },
            "AevixSettingsOutput")
            .apply { isDaemon = true }

    reader.start()
    try {
      if (!process.waitFor(10, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)
        throw IOException("settings command timed out")
      }

      reader.join(5_000)
      if (reader.isAlive) {
        runCatching { process.inputStream.close() }
        reader.join(1_000)
      }
      if (reader.isAlive) throw IOException("settings command output reader did not terminate")
      return output.toString(Charsets.UTF_8.name()).ifBlank { null }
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

  override fun writeBugReport(zipFd: ParcelFileDescriptor) {
    requireManager()
    FileSystem.getLogs(zipFd)
  }


  override fun isStatusNotificationEnabled() = PreferenceStore.isStatusNotificationEnabled()

  override fun setStatusNotificationEnabled(enable: Boolean) {
    val isEnabled = isStatusNotificationEnabled()
    PreferenceStore.setStatusNotification(enable)
    if (isEnabled && !enable) {
      NotificationManager.cancelStatusNotification()
    }
    if (!isEnabled && enable) {
      NotificationManager.notifyStatusNotification()
    }
  }

  override fun optimizePackage(packageName: String): Boolean {
    requireManager()
    return PackageOptimizer.optimize(packageName)
  }

  override fun getDex2OatWrapperState() =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Dex2OatServer.compatibility else 0

  override fun setIncludeNewApps(packageName: String, userId: Int, enabled: Boolean) =
      ModuleDatabase.setIncludeNewApps(packageName, userId, enabled)

  override fun getIncludeNewApps(packageName: String, userId: Int) =
      ModuleDatabase.getIncludeNewApps(packageName, userId)

  override fun getRootImplementation() = RootImplementation.implementation


  override fun installFrameworkZip(zipPath: String, receiver: IFrameworkInstallReceiver) {
    requireManager()
    // Off the binder thread: a flash takes seconds to minutes, and holding a binder thread for its
    // duration starves everything else the manager asks of the daemon meanwhile — including the
    // log reads the install screen is doing to show what is happening.
    Thread {
          val exit =
              RootImplementation.install(zipPath) { line ->
                runCatching { receiver.onLine(line) }
                    .onFailure {
                      // The manager went away mid-flash. Keep installing — stopping now would
                      // leave the module tree half-written — and keep logging, which is the only
                      // record left.
                      Log.w(TAG, "Install receiver is gone; continuing", it)
                    }
              }
          // The callback is oneway by design so a dead or paused manager cannot stall a flash.
          // A full receiver transaction buffer can still reject the final result; retry briefly
          // after the queued output has had time to drain rather than strand its UI in "Flashing".
          var reportFailure: Throwable? = null
          for (attempt in 0..3) {
            val report = runCatching { receiver.onFinished(exit) }
            if (report.isSuccess) {
              reportFailure = null
              break
            }
            reportFailure = report.exceptionOrNull()
            if (attempt < 3) {
              try {
                Thread.sleep(100L shl attempt)
              } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                reportFailure = interrupted
                break
              }
            }
          }
          reportFailure?.let { Log.w(TAG, "Could not report install result after retries", it) }
        }
        .apply {
          name = "aevix-framework-install"
          start()
        }
  }
}
