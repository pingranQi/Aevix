package org.aevix.daemon.system

import android.app.IActivityManager
import android.content.IIntentReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.IPackageManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ParceledListSlice
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IUserManager
import android.util.Log
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.HashMap
import java.util.LinkedHashMap
import android.os.RemoteException
import java.util.stream.Collectors
import org.aevix.daemon.utils.getRealUsers

private const val TAG = "AevixSystem"
const val PER_USER_RANGE = 100000

/**
 * The first uid handed to an installed app, as `android.os.Process.FIRST_APPLICATION_UID`.
 *
 * Below it are the AID_* uids, which carry no user component and are the same process for the whole
 * device however many users exist. Above it, a uid is `user * PER_USER_RANGE + appId`, so dividing
 * by [PER_USER_RANGE] is only a user test for uids on this side of the line.
 */
const val FIRST_APPLICATION_UID = 10000

/** UID app-id bounds used by app-zygote and isolated services. */
const val FIRST_APP_ZYGOTE_ISOLATED_UID = 90000
const val LAST_ISOLATED_UID = 99999

/** Android 17 Private Compute Core app-id range (Process.FIRST_PCC_UID..LAST_PCC_UID). */
const val FIRST_PCC_UID = 30000
const val LAST_PCC_UID = 39999

/**
 * Maps a PCC sandbox UID back to its owning application UID, preserving the Android user.
 * Android derives PCC UIDs by adding FIRST_PCC_UID - FIRST_APPLICATION_UID to the app id.
 */
fun appUidOf(uid: Int): Int {
  val appId = uid % PER_USER_RANGE
  return if (appId in FIRST_PCC_UID..LAST_PCC_UID) {
    uid - (FIRST_PCC_UID - FIRST_APPLICATION_UID)
  } else {
    uid
  }
}
const val MATCH_ANY_USER = 0x00400000 // PackageManager.MATCH_ANY_USER
const val MATCH_ALL_FLAGS =
    PackageManager.MATCH_DISABLED_COMPONENTS or
        PackageManager.MATCH_DIRECT_BOOT_AWARE or
        PackageManager.MATCH_DIRECT_BOOT_UNAWARE or
        PackageManager.MATCH_UNINSTALLED_PACKAGES or
        MATCH_ANY_USER

@Throws(Exception::class)
private fun IPackageManager.getPackageInfoCompatThrows(
    packageName: String,
    flags: Int,
    userId: Int
): PackageInfo? {
  return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    getPackageInfo(packageName, flags.toLong(), userId)
  } else {
    getPackageInfo(packageName, flags, userId)
  }
}

fun IPackageManager.getPackageInfoCompat(
    packageName: String,
    flags: Int,
    userId: Int
): PackageInfo? {
  return try {
    getPackageInfoCompatThrows(packageName, flags, userId)
  } catch (e: Exception) {
    null
  }
}

/**
 * Checks if the package is truly available for the given user. Apps can be "installed" but
 * disabled/hidden by profile owners.
 */
fun IPackageManager.isPackageAvailable(
    packageName: String,
    userId: Int,
    ignoreHidden: Boolean
): Boolean {
  return runCatching {
        isPackageAvailable(packageName, userId) ||
            (ignoreHidden && getApplicationHiddenSettingAsUser(packageName, userId))
      }
      .getOrDefault(false)
}

/** Fetches PackageInfo alongside its components (Activities, Services, Receivers, Providers). */
fun IPackageManager.getPackageInfoWithComponents(
    packageName: String,
    flags: Int,
    userId: Int
): PackageInfo? {
  val fullFlags =
      flags or
          PackageManager.GET_ACTIVITIES or
          PackageManager.GET_SERVICES or
          PackageManager.GET_RECEIVERS or
          PackageManager.GET_PROVIDERS

  var pkgInfo: PackageInfo? = null

  try {
    // If the binder buffer overflows, it will throw an exception here.
    pkgInfo = getPackageInfoCompatThrows(packageName, fullFlags, userId)
  } catch (e: Exception) {
    // Fallback path: Fetch sequentially if the initial query threw an Exception
    pkgInfo =
        try {
          getPackageInfoCompatThrows(packageName, flags, userId)
        } catch (ignored: Exception) {
          null
        }

    if (pkgInfo != null) {
      runCatching {
        pkgInfo.activities =
            getPackageInfoCompatThrows(packageName, flags or PackageManager.GET_ACTIVITIES, userId)
                ?.activities
      }
      runCatching {
        pkgInfo.services =
            getPackageInfoCompatThrows(packageName, flags or PackageManager.GET_SERVICES, userId)
                ?.services
      }
      runCatching {
        pkgInfo.receivers =
            getPackageInfoCompatThrows(packageName, flags or PackageManager.GET_RECEIVERS, userId)
                ?.receivers
      }
      runCatching {
        pkgInfo.providers =
            getPackageInfoCompatThrows(packageName, flags or PackageManager.GET_PROVIDERS, userId)
                ?.providers
      }
    }
  }

  if (pkgInfo?.applicationInfo == null) return null
  if (pkgInfo.packageName != "android") {
    val sourceDir = pkgInfo.applicationInfo?.sourceDir
    if (sourceDir == null ||
        !File(sourceDir).exists() ||
        !isPackageAvailable(packageName, userId, true)) {
      return null
    }
  }

  return pkgInfo
}

/**
 * Extracts all unique process names associated with a package's components.
 *
 * If all component arrays are null, PackageManager could not return the component metadata
 * (commonly a Binder transaction overflow). The package still has its application process.
 */
fun PackageInfo.fetchProcesses(): Set<String> {
  if (activities == null && receivers == null && providers == null && services == null) {
    return setOf(applicationInfo?.processName ?: packageName)
  }

  val processNames = mutableSetOf<String>()
  // Keep the package's base process in the scope map as the parent of isolated services.
  applicationInfo?.processName?.let(processNames::add)

  val componentArrays = arrayOf(activities, receivers, providers)
  for (components in componentArrays) {
    components?.forEach { processNames.add(it.processName) }
  }

  services?.forEach { service ->
    // Ignore isolated processes as they shouldn't be hooked in the same way
    if ((service.flags and ServiceInfo.FLAG_ISOLATED_PROCESS) == 0) {
      processNames.add(service.processName)
    }
  }

  return processNames
}

fun IPackageManager.queryIntentActivitiesCompat(
    intent: Intent,
    resolvedType: String?,
    flags: Int,
    userId: Int
): List<ResolveInfo> {
  return runCatching {
        val slice =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              queryIntentActivities(intent, resolvedType, flags.toLong(), userId)
            } else {
              queryIntentActivities(intent, resolvedType, flags, userId)
            }
        slice?.list ?: emptyList()
      }
      .getOrElse {
        Log.e(TAG, "queryIntentActivitiesCompat failed", it)
        emptyList()
      }
}

/** Android 17 hidden entry point, resolved once rather than on every per-user package query. */
private val getInstalledPackagesMethod: Method? by lazy {
  InstalledPackagesMethodResolver.resolve(
      android.content.pm.IPackageManager::class.java, Build.VERSION.SDK_INT)
}

/**
 * Calls Android 17's hidden getInstalledPackages entry point and casts to ParceledListSlice.
 *
 * Null when the query did not happen, which an empty list would flatten into "this user holds
 * nothing" — and the manager builds its whole app list out of this.
 */
private fun IPackageManager.getInstalledPackagesReflect(
    flags: Any,
    userId: Int
): List<PackageInfo>? {
  val method = getInstalledPackagesMethod ?: return null
  return try {
    val result = method.invoke(this, flags, userId)
    @Suppress("UNCHECKED_CAST")
    (result as? ParceledListSlice<PackageInfo>)?.list
  } catch (e: InvocationTargetException) {
    // Preserve the Binder failure so callers can distinguish a dead package service from an
    // empty package list. Runtime failures and Errors retain their original type as well.
    when (val cause = e.targetException) {
      is RemoteException -> throw cause
      is RuntimeException -> throw cause
      is Error -> throw cause
      else -> throw IllegalStateException("getInstalledPackages failed", cause)
    }
  } catch (e: ReflectiveOperationException) {
    throw IllegalStateException("getInstalledPackages is inaccessible", e)
  }
}

/**
 * One package snapshot per user, retaining uninstalled entries so callers can distinguish
 * "known but not installed here" from "not known to PackageManager".
 *
 * The hidden API performs one Binder transaction per user instead of one transaction per package.
 */
fun IPackageManager.getPackageInfoSnapshotForUsers(
    userIds: List<Int>,
    packageNames: Set<String>,
    flags: Int
): Map<Int, Map<String, PackageInfo>> {
  val flagParam: Any =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) flags.toLong() else flags
  val result = LinkedHashMap<Int, Map<String, PackageInfo>>(userIds.size)
  userIds.distinct().forEach { userId ->
    val infos =
        getInstalledPackagesReflect(flagParam, userId)
            ?: throw IllegalStateException("No package list for user $userId")
    val packages = HashMap<String, PackageInfo>(minOf(infos.size, packageNames.size))
    infos.forEach { pkg ->
      if (pkg.packageName !in packageNames) return@forEach
      val info = pkg.applicationInfo ?: return@forEach
      if (info.uid / PER_USER_RANGE != userId) return@forEach
      packages[pkg.packageName] = pkg
    }
    result[userId] = packages
  }
  return result
}

fun IPackageManager.getInstalledPackagesFromAllUsers(
    flags: Int,
    filterNoProcess: Boolean
): List<PackageInfo> {
  val result = mutableListOf<PackageInfo>()
  // `getRealUsers` swallows a null binder and any failure into an empty list, and no device has
  // no users, so an empty one is a question that could not be asked rather than an answer.
  // `ConfigCache.rebuild` refuses it for the same reason.
  val users = userManager?.getRealUsers().orEmpty()
  if (users.isEmpty()) throw IllegalStateException("No users to enumerate packages for")

  for (user in users) {
    // A user the platform will not answer for fails the whole call, as it did before the Kotlin
    // rewrite: carrying on leaves a list short by a whole profile that nothing downstream can
    // tell from the truth. Reachable on an ordinary device, where enumerating every package per
    // user runs the binder buffer out and answers DeadObjectException.
    // IPackageManager's generated Kotlin stub does not expose this hidden method. Resolve its
    // platform-specific int/long overload reflectively; API 37 uses the long-flags entry point.
    val flagParam: Any =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) flags.toLong() else flags
    val infos =
        getInstalledPackagesReflect(flagParam, user.id)
            ?: throw IllegalStateException("No package list for user ${user.id}")
    if (infos.isEmpty()) continue

    // FLAG_INSTALLED is user-specific and remains set for hidden apps. Filtering it locally
    // avoids a second Binder transaction for every package in this user's snapshot.
    infos.forEach { pkg ->
      val info = pkg.applicationInfo ?: return@forEach
      if (info.uid / PER_USER_RANGE != user.id) return@forEach
      if ((info.flags and ApplicationInfo.FLAG_INSTALLED) == 0) return@forEach
      result.add(pkg)
    }
  }

  if (filterNoProcess) {
    return result
        .parallelStream()
        .filter { pkg ->
          val info = pkg.applicationInfo ?: return@filter false
          val packageInfo =
              getPackageInfoWithComponents(
                  pkg.packageName, MATCH_ALL_FLAGS, info.uid / PER_USER_RANGE)
          // A null result means component enumeration failed, not that this installed app has no process.
          packageInfo?.fetchProcesses()?.isNotEmpty() ?: true
        }
        .collect(Collectors.toList())
  }

  return result
}

fun IActivityManager.registerReceiverCompat(
    receiver: IIntentReceiver,
    filter: IntentFilter,
    requiredPermission: String?,
    userId: Int,
    flags: Int
): Intent? {
  val appThread = SystemContext.appThread ?: return null
  return runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          registerReceiverWithFeature(
              appThread,
              "android",
              null,
              "null",
              receiver,
              filter,
              requiredPermission,
              userId,
              flags)
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
          registerReceiverWithFeature(
              appThread, "android", null, receiver, filter, requiredPermission, userId, flags)
        } else {
          registerReceiver(
              appThread, "android", receiver, filter, requiredPermission, userId, flags)
        }
      }
      .onFailure { Log.e(TAG, "registerReceiver failed", it) }
      .getOrNull()
}

fun IActivityManager.broadcastIntentCompat(intent: Intent) {
  val appThread = SystemContext.appThread
  runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          broadcastIntentWithFeature(
              appThread,
              null,
              intent,
              null,
              null,
              0,
              null,
              null,
              null,
              null,
              null,
              -1,
              null,
              true,
              false,
              0)
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
          broadcastIntentWithFeature(
              appThread, null, intent, null, null, 0, null, null, null, -1, null, true, false, 0)
        } else {
          broadcastIntent(
              appThread, intent, null, null, 0, null, null, null, -1, null, true, false, 0)
        }
      }
      .onFailure { Log.e(TAG, "broadcastIntent failed", it) }
}

// `startActivityAsUserWithFeature` only arrived in Android R: on older platforms the same call
// exists without the calling feature id, and using the newer one throws `NoSuchMethodError`.
fun IActivityManager.startActivityAsUserCompat(intent: Intent, userId: Int): Int {
  val appThread = SystemContext.appThread
  return runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          startActivityAsUserWithFeature(
              appThread,
              "android",
              null,
              intent,
              intent.type,
              null,
              null,
              0,
              0,
              null,
              null,
              userId)
        } else {
          startActivityAsUser(
              appThread, "android", intent, intent.type, null, null, 0, 0, null, null, userId)
        }
      }
      .onFailure { Log.e(TAG, "startActivityAsUser failed", it) }
      .getOrDefault(-1)
}

fun IUserManager.getUserName(userId: Int): String {
  return runCatching { getUserInfo(userId)?.name }.getOrNull() ?: userId.toString()
}
