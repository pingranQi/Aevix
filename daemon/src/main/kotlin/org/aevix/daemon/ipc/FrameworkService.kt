package org.aevix.daemon.ipc

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import io.github.libxposed.service.HookedProcess
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.aevix.ipc.LoadedModule
import org.aevix.ipc.IProcessChannel
import org.aevix.ipc.IFrameworkService
import org.aevix.ipc.IModuleService
import org.aevix.daemon.data.ConfigCache
import org.aevix.daemon.data.InlineHookProcessPolicy
import org.aevix.daemon.data.PreferenceStore
import org.aevix.daemon.data.FileSystem
import org.aevix.daemon.data.ModuleDatabase
import org.aevix.daemon.system.FIRST_APPLICATION_UID
import org.aevix.daemon.system.PER_USER_RANGE
import org.aevix.daemon.utils.InstallerVerifier
import org.aevix.daemon.utils.ObfuscationManager

private const val TAG = "AevixFrameworkService"

// Hardcoded transaction code from BridgeService
const val BRIDGE_TRANSACTION_CODE =
    ('_'.code shl 24) or ('V'.code shl 16) or ('E'.code shl 8) or 'C'.code
const val DEX_TRANSACTION_CODE =
    ('_'.code shl 24) or ('D'.code shl 16) or ('E'.code shl 8) or 'X'.code
const val OBFUSCATION_MAP_TRANSACTION_CODE =
    ('_'.code shl 24) or ('O'.code shl 16) or ('B'.code shl 8) or 'F'.code
const val INLINE_HOOK_TRANSACTION_CODE =
    ('_'.code shl 24) or ('I'.code shl 16) or ('H'.code shl 8) or 'B'.code
const val INVALIDATE_ART_INLINE_HOOKS_TRANSACTION_CODE =
    ('_'.code shl 24) or ('I'.code shl 16) or ('N'.code shl 8) or 'L'.code

/**
 * What an injected process asks the framework for — this project's `IFrameworkService`.
 *
 * Also the daemon's register of which process is running which module, because answering
 * `getModules` is what makes a process a hot reload target for each module returned. See
 * `IFrameworkService.aidl` for who may call what and how a caller is authenticated.
 *
 * Was called `ApplicationService`, which named neither the interface it implements nor anything it
 * does: nothing here is about an `Application`.
 */
object FrameworkService : IFrameworkService.Stub() {

  data class ProcessKey(val uid: Int, val pid: Int)

  private val processes = ConcurrentHashMap<ProcessKey, ProcessInfo>()
  private val processRegistrationLock = Any()

  /** One module generation loaded into one process: what a hot reload request addresses. */
  class HotReloadTarget(
      val id: Long,
      val modulePackageName: String,
      val processName: String,
      val uid: Int,
      val pid: Int,
      @Volatile var loadedVersionCode: Long,
      val hotReloadable: Boolean,
  ) {
    val state = AtomicInteger(HookedProcess.TARGET_STATE_UP_TO_DATE)
    @Volatile var mayBackfillVersion = true
  }

  private val hotReloadTargets = ConcurrentHashMap<Long, HotReloadTarget>()

  // Ids are framework-assigned and never reused, as HookedProcess.targetId requires.
  private val nextHotReloadTargetId = AtomicLong(1)

  private class ProcessInfo(val key: ProcessKey, val processName: String, val heartBeat: IBinder) :
      IBinder.DeathRecipient {
    val targetIds = ConcurrentHashMap<String, Long>()

    @Volatile var hotReloadBinder: IProcessChannel? = null
    @Volatile var dead = false
      private set

    /** Link first, then publish atomically and verify that the binder is still alive. */
    fun register(): Boolean {
      try {
        heartBeat.linkToDeath(this, 0)
      } catch (_: RemoteException) {
        return false
      }

      if (!heartBeat.isBinderAlive) {
        runCatching { heartBeat.unlinkToDeath(this, 0) }
        return false
      }
      if (processes.putIfAbsent(key, this) != null) {
        runCatching { heartBeat.unlinkToDeath(this, 0) }
        return false
      }
      if (!heartBeat.isBinderAlive || dead) {
        processes.remove(key, this)
        runCatching { heartBeat.unlinkToDeath(this, 0) }
        return false
      }
      return true
    }

    override fun binderDied() {
      synchronized(processRegistrationLock) {
        dead = true
        // Identity-aware removal cannot delete a newer process reusing this (uid, pid).
        if (processes.remove(key, this)) {
          synchronized(this) {
            targetIds.values.forEach { hotReloadTargets.remove(it) }
            targetIds.clear()
          }
        }
        runCatching { heartBeat.unlinkToDeath(this, 0) }
      }
    }
  }

  private fun recordHotReloadTargets(info: ProcessInfo, modules: List<LoadedModule>) {
    // Keep target publication atomic with binderDied() so death cannot drain the map
    // immediately before a new target is inserted.
    synchronized(info) {
      if (info.dead || processes[info.key] !== info) return
      for (module in modules) {
        info.targetIds.computeIfAbsent(module.packageName) {
          val id = nextHotReloadTargetId.getAndIncrement()
          hotReloadTargets[id] =
              HotReloadTarget(
                  id = id,
                  modulePackageName = module.packageName,
                  processName = info.processName,
                  uid = info.key.uid,
                  pid = info.key.pid,
                  loadedVersionCode = module.versionCode,
                  // Hot reload is specified only for modules with exactly one Java entry class.
                  hotReloadable = module.code.moduleClassNames.size == 1,
              )
          id
        }
      }
    }
  }

  /**
   * Whether [userId]'s copy of the module may address [target].
   *
   * One module is one package and one APK, but the copies installed for two users are two apps with
   * two uids and two sets of preferences, and neither has any business reloading the other's
   * processes. `ConfigCache` draws the same line when it decides where a module may be injected at
   * all; this is that boundary applied to reloading what is already there.
   *
   * The carve-out is for the AID_* uids below [FIRST_APPLICATION_UID], and it has to be: a module in
   * any user may take the framework into its scope, and `ModuleDatabase.setModuleScope` stores that
   * row against user 0 whoever asked for it, because system_server is one process for the whole
   * device. Nothing downstream can therefore tell which user requested it - so every user holding
   * the module is equally entitled to the one generation loaded there.
   *
   * Not `uid < PER_USER_RANGE`, which is what this said first: that admits the whole of user 0,
   * every app process on a single-user device, and leaves the check doing nothing at all.
   */
  private fun addressableBy(target: HotReloadTarget, userId: Int): Boolean =
      target.uid < FIRST_APPLICATION_UID || target.uid / PER_USER_RANGE == userId

  // Not filtered to hot-reloadable targets: the AIDL documents this as hooked processes, and one
  // that cannot be reloaded answers UNSUPPORTED rather than disappearing.
  fun getHotReloadTargets(modulePackageName: String, userId: Int): List<HookedProcess> {
    val installedVersion = ConfigCache.state.modules[modulePackageName]?.versionCode
    return hotReloadTargets.values
        .filter { it.modulePackageName == modulePackageName && addressableBy(it, userId) }
        .map { target ->
          HookedProcess().apply {
            targetId = target.id
            uid = target.uid
            pid = target.pid
            processName = target.processName
            state = reportedState(target, installedVersion)
            loadedVersionCode = target.loadedVersionCode
          }
        }
  }

  // RELOADING and FAILED describe the last attempt and outrank a version comparison.
  private fun reportedState(target: HotReloadTarget, installedVersion: Long?): Int {
    val state = target.state.get()
    if (state != HookedProcess.TARGET_STATE_UP_TO_DATE) return state
    // Zero means unknown, not old; claiming STALE would never be satisfiable by a reload.
    if (target.loadedVersionCode == 0L) return state
    return if (installedVersion != null && installedVersion != target.loadedVersionCode) {
      HookedProcess.TARGET_STATE_STALE
    } else {
      state
    }
  }

  // system_server records its targets before PMS exists, so they start without a version.
  fun backfillLoadedVersions() {
    hotReloadTargets.values
        .filter { it.loadedVersionCode == 0L && it.mayBackfillVersion }
        .forEach { target ->
          ConfigCache.state.modules[target.modulePackageName]
              ?.versionCode
              ?.takeIf { it != 0L }
              ?.let { target.loadedVersionCode = it }
        }
  }

  fun forgetHotReloadTargets(modulePackageName: String) {
    hotReloadTargets.values.removeIf { it.modulePackageName == modulePackageName }
    processes.values.forEach { it.targetIds.remove(modulePackageName) }
  }

  fun staleHotReloadTargets(modulePackageName: String): List<HotReloadTarget> {
    val installedVersion = ConfigCache.state.modules[modulePackageName]?.versionCode ?: return emptyList()
    return hotReloadTargets.values.filter {
      it.modulePackageName == modulePackageName &&
          it.hotReloadable &&
          it.loadedVersionCode != 0L &&
          it.loadedVersionCode != installedVersion
    }
  }

  fun getHotReloadTarget(targetId: Long, modulePackageName: String, userId: Int): HotReloadTarget? =
      hotReloadTargets[targetId]?.takeIf {
        it.modulePackageName == modulePackageName && addressableBy(it, userId)
      }

  /**
   * Whether the process behind [target] is still the registered one.
   *
   * The heartbeat's DeathRecipient is what actually knows a process died. The exception a
   * transaction throws does not: a frozen but perfectly alive target fails a transaction the same
   * way a dead one does, and reporting that as PROCESS_DIED would be a lie the module app has no
   * way to check.
   */
  fun isProcessRegistered(target: HotReloadTarget): Boolean {
    val info = processes[ProcessKey(target.uid, target.pid)] ?: return false
    return !info.dead && info.targetIds[target.modulePackageName] == target.id
  }

  // Reloads are serialized per target, so check and transition must be one atomic step.
  fun beginHotReload(target: HotReloadTarget): Boolean {
    while (true) {
      val current = target.state.get()
      if (current == HookedProcess.TARGET_STATE_RELOADING) return false
      if (target.state.compareAndSet(current, HookedProcess.TARGET_STATE_RELOADING)) return true
    }
  }

  fun endHotReload(target: HotReloadTarget, state: Int, loadedVersionCode: Long? = null) {
    loadedVersionCode?.let { target.loadedVersionCode = it }
    target.state.set(state)
  }

  fun getHotReloadBinder(target: HotReloadTarget): IProcessChannel? {
    val info = processes[ProcessKey(target.uid, target.pid)] ?: return null
    return info.takeIf {
      !it.dead && it.targetIds[target.modulePackageName] == target.id
    }?.hotReloadBinder
  }

  override fun attachProcessChannel(channel: IProcessChannel) {
    // Synchronous on purpose: a oneway transaction arrives with getCallingPid() == 0, and this
    // registry is keyed on (uid, pid). See the note on the AIDL.
    val info = ensureRegistered()
    info.hotReloadBinder = channel
    Log.d(TAG, "Process channel attached for ${info.processName} (pid=${info.key.pid})")
  }

  /**
   * The obfuscation map, as `count then key/value pairs` at the current position of [reply].
   *
   * The table always includes general framework prefixes and includes Xposed API prefixes
   * only when API protection is enabled. The caller can therefore distinguish a name that was
   * left untouched from one rewritten for this boot. Values are the names drawn this boot.
   *
   * The map is filtered by the two switches independently: general prefixes follow DEX
   * obfuscation, while Xposed API prefixes follow API protection.
   */
  private fun writeObfuscationMap(reply: Parcel, dexObfuscate: Boolean, apiProtection: Boolean) {
    val signatures = ObfuscationManager.getSignatures(apiProtection)
    reply.writeInt(signatures.size * 2)
    for ((key, value) in signatures) {
      reply.writeString(key)
      val isApiPrefix =
          key.startsWith("de.robv.android.xposed.") ||
              key.startsWith("io.github.libxposed.api.Xposed")
      val shouldRename =
          if (isApiPrefix) apiProtection else dexObfuscate
      reply.writeString(if (shouldRename) value else key)
    }
  }

  override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
    when (code) {
      DEX_TRANSACTION_CODE -> {
        val state = ConfigCache.state
        val shm =
            FileSystem.getPreloadDex(state.isDexObfuscateEnabled, state.isApiProtectionEnabled)
                ?: return false
        reply?.writeNoException()
        reply?.let { shm.writeToParcel(it, 0) }
        reply?.writeLong(shm.size.toLong())
        // Appended, not served on request. The process needs both at the same point of its fork and
        // asks for them back to back, so the map was a second round trip for an answer this one
        // already had. A client that predates the append stops reading after the size, which is why
        // this can be added without taking the separate transaction away.
        reply?.let {
          writeObfuscationMap(it, state.isDexObfuscateEnabled, state.isApiProtectionEnabled)
        }
        return true
      }
      INVALIDATE_ART_INLINE_HOOKS_TRANSACTION_CODE -> {
        val info = ensureRegistered()
        val invalidate = InlineHookProcessPolicy.mayInvalidate(info.processName, info.key.uid) &&
            PreferenceStore.shouldInvalidateArtInlineHooks(info.processName, info.key.uid)
        reply?.writeNoException()
        reply?.writeInt(if (invalidate) 1 else 0)
        return true
      }
      INLINE_HOOK_TRANSACTION_CODE -> {
        ensureRegistered()
        reply?.writeNoException()
        reply?.writeInt(ManagerService.getInlineHookBackend())
        return true
      }
      OBFUSCATION_MAP_TRANSACTION_CODE -> {
        val state = ConfigCache.state
        reply?.writeNoException()
        reply?.let {
          writeObfuscationMap(it, state.isDexObfuscateEnabled, state.isApiProtectionEnabled)
        }
        return true
      }
    }
    return super.onTransact(code, data, reply, flags)
  }

  fun registerHeartBeat(uid: Int, pid: Int, processName: String, heartBeat: IBinder): Boolean =
      synchronized(processRegistrationLock) {
        val key = ProcessKey(uid, pid)
        processes[key]?.let { current ->
          // The system_server handshake is repeatable after a daemon restart or partial recovery.
          if (!current.dead && current.heartBeat.isBinderAlive) {
            return@synchronized current.processName == processName
          }
          current.binderDied()
        }
        val info = ProcessInfo(key, processName, heartBeat)
        runCatching { info.register() }.getOrDefault(false)
      }

  fun isSystemServerRegistered(): Boolean =
      processes.values.any {
        it.key.uid == Process.SYSTEM_UID &&
            it.processName == "system" &&
            !it.dead &&
            it.heartBeat.isBinderAlive
      }

  fun reconnectSystemModule(
      packageName: String,
      loadedVersionCode: Long,
      hotReloadable: Boolean,
  ): IModuleService? {
    val info = ensureRegistered()
    if (info.key.uid != Process.SYSTEM_UID || info.processName != "system") {
      throw SecurityException("Only system_server may restore its module connection")
    }
    require(loadedVersionCode >= 0L) { "Invalid loaded module version" }

    ConfigCache.warmUp()
    if (!ConfigCache.state.isCacheReady && !ConfigCache.awaitReady(3000L)) {
      throw RemoteException("Module cache is not ready")
    }
    if (ModuleDatabase.systemServerModuleRows().none { it.packageName == packageName }) return null

    // Reuse the daemon cache-owned service. Do not load code or stage libraries for an already
    // running module generation merely to restore its Binder connection.
    val module = ConfigCache.state.modules[packageName]?.takeUnless { it.code.legacy } ?: return null
    synchronized(info) {
      if (info.dead || processes[info.key] !== info) {
        throw RemoteException("system_server registration expired during module reconnect")
      }
      info.targetIds.computeIfAbsent(packageName) {
        val id = nextHotReloadTargetId.getAndIncrement()
        hotReloadTargets[id] =
            HotReloadTarget(
                id = id,
                modulePackageName = packageName,
                processName = info.processName,
                uid = info.key.uid,
                pid = info.key.pid,
                loadedVersionCode = loadedVersionCode,
                hotReloadable = hotReloadable,
            ).apply { mayBackfillVersion = false }
        id
      }
    }
    return module.service
  }

  fun hasRegister(uid: Int, pid: Int): Boolean {
    val key = ProcessKey(uid, pid)
    val info = processes[key] ?: return false
    if (!info.dead && info.heartBeat.isBinderAlive) return true
    info.binderDied()
    return false
  }

  private fun ensureRegistered(): ProcessInfo {
    val key = ProcessKey(getCallingUid(), getCallingPid())
    val info = processes[key]
    if (info == null) {
      Log.w(TAG, "Unauthorized IPC call from uid=${key.uid} pid=${key.pid}")
      throw RemoteException("Not registered")
    }
    return info
  }

  private fun getAllModules(): List<LoadedModule> {
    val info = ensureRegistered()
    if (info.key.uid == Process.SYSTEM_UID && info.processName == "system") {
      return ConfigCache.getModulesForSystemServer()
    }
    if (ManagerService.isRunningManager(getCallingPid(), info.key.uid)) {
      return emptyList()
    }
    return ConfigCache.getModulesForProcess(info.processName, info.key.uid)
  }

  override fun getModules() =
      getAllModules().filter { !it.code.legacy }.also { recordHotReloadTargets(ensureRegistered(), it) }

  override fun getLegacyModules() = getAllModules().filter { it.code.legacy }

  override fun isLogMuted(): Boolean = !ManagerService.isVerboseLogEnabled()

  override fun openManagerApk(): ParcelFileDescriptor? {
    ensureRegistered()
    return runCatching {
          // Verify the APK signature before serving it
          InstallerVerifier.verifyInstallerSignature(FileSystem.managerApkPath.toString())
          ParcelFileDescriptor.open(
              FileSystem.managerApkPath.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        .onFailure { Log.e(TAG, "Failed to open or verify manager APK", it) }
        .getOrNull()
  }

  override fun requestManagerService(): IBinder? {
    val info = ensureRegistered()
    val pid = info.key.pid
    val uid = info.key.uid
    // postStartManager compares the caller against the pid the daemon launched the manager into,
    // so this reports a decision already taken rather than making one. It is its own call because it
    // answers a different question from the one that opens the APK, not because it costs anything.
    if (!ManagerService.postStartManager(pid, uid) && !ConfigCache.isManager(uid)) return null
    return ManagerService.obtainManagerBinder(info.heartBeat, pid, uid)
  }
}
