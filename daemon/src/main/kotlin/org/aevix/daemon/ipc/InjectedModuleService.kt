package org.aevix.daemon.ipc

import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import io.github.libxposed.service.IXposedService
import java.io.Serializable
import java.util.concurrent.ConcurrentHashMap
import org.aevix.ipc.IModuleService
import org.aevix.ipc.IRemotePreferenceCallback
import org.aevix.daemon.data.ConfigCache
import org.aevix.daemon.data.FileSystem
import org.aevix.daemon.data.PreferenceStore
import org.aevix.daemon.system.PER_USER_RANGE

private const val TAG = "AevixInjectedModuleService"

/**
 * A module's service as an **injected process** sees it — this project's `IModuleService`.
 *
 * The counterpart to [ModuleAppService], and see `IModuleService.aidl` for why the two differ: this
 * side may only read the module's remote files, because the process holding it runs as the app it
 * was injected into rather than as the module.
 */
class InjectedModuleService(private val packageName: String) : IModuleService.Stub() {

  // Tracks active RemotePreferenceCallbacks linked by config group. Preferences are stored per
  // Android user, so a registration is only interested in updates made by its own user.
  private data class Subscriber(val userId: Int, val callback: IRemotePreferenceCallback)

  private val callbacks = ConcurrentHashMap<String, MutableSet<Subscriber>>()

  override fun getFrameworkProperties(): Long {
    var prop = IXposedService.PROP_CAP_SYSTEM or IXposedService.PROP_CAP_REMOTE
    // Same answer as the module's own service gives: the flag is about the API call protection,
    // which is the switch that decides whether the API packages were renamed.
    if (ConfigCache.state.isApiProtectionEnabled) {
      prop = prop or IXposedService.PROP_RT_API_PROTECTION
    }
    return prop
  }

  override fun requestRemotePreferences(
      group: String,
      callback: IRemotePreferenceCallback?
  ): Bundle {
    val bundle = Bundle()
    val userId = Binder.getCallingUid() / PER_USER_RANGE
    bundle.putSerializable(
        "map", PreferenceStore.getModulePrefs(packageName, userId, group) as Serializable)

    if (callback != null) {
      // `computeIfAbsent`, not `getOrPut`: the latter is a `get` followed by a `put`, so two
      // threads registering the same group at once each build a set and one of them is dropped —
      // taking every subscriber it had just added with it, silently.
      val groupCallbacks = callbacks.computeIfAbsent(group) { ConcurrentHashMap.newKeySet() }
      val subscriber = Subscriber(userId, callback)
      groupCallbacks.add(subscriber)
      runCatching { callback.asBinder().linkToDeath({ groupCallbacks.remove(subscriber) }, 0) }
          .onFailure {
            // A callback that is already dead must not remain strongly retained in this group.
            groupCallbacks.remove(subscriber)
            Log.w(TAG, "requestRemotePreferences linkToDeath failed", it)
          }
    }
    return bundle
  }

  override fun openRemoteFile(path: String): ParcelFileDescriptor? {
    // XposedInterface#openRemoteFile documents FileNotFoundException for a missing *or* forbidden
    // path. Returning null lets AevixContext raise exactly that; throwing here surfaced a
    // RemoteException for a missing file and an IllegalArgumentException for a rejected path.
    val userId = Binder.getCallingUid() / PER_USER_RANGE
    return runCatching {
          FileSystem.ensureModuleFilePath(path)
          val dir = FileSystem.resolveModuleDir(packageName, "files", userId, -1)
          ParcelFileDescriptor.open(dir.resolve(path).toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        .onFailure { Log.w(TAG, "Cannot open remote file $path for $packageName: ${it.message}") }
        .getOrNull()
  }

  override fun getRemoteFileNames(): Array<String> {
    val userId = Binder.getCallingUid() / PER_USER_RANGE
    return runCatching {
          val dir = FileSystem.resolveModuleDir(packageName, "files", userId, -1)
          dir.toFile().list() ?: emptyArray()
        }
        .getOrElse { throw RemoteException(it.message) }
  }

  // Called by ModuleAppService when the module app has changed the group for one Android user.
  fun onUpdateRemotePreferences(group: String, userId: Int, diff: Bundle) {
    val groupCallbacks = callbacks[group] ?: return
    for (subscriber in groupCallbacks) {
      if (subscriber.userId != userId) continue
      runCatching { subscriber.callback.onRemotePreferencesChanged(diff) }
          .onFailure { groupCallbacks.remove(subscriber) }
    }
  }
}
