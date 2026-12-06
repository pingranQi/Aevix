package org.aevix.service

import android.app.ActivityThread
import android.os.Binder
import android.os.IBinder
import android.os.IBinder.DeathRecipient
import android.os.Parcel
import android.os.Process
import hidden.HiddenApiBridge.Binder_allowBlocking
import hidden.HiddenApiBridge.Context_getActivityToken
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.aevix.ipc.IAevixDaemon
import org.aevix.impl.core.AevixServiceClient
import org.aevix.util.Log

/**
 * Manages manual Binder transactions for the Aevix framework.
 *
 * This service is not registered in ServiceManager. Instead, the Zygisk native module intercepts
 * [Binder.execTransact] and redirects calls with the [TRANSACTION_CODE] to this class.
 */
object BridgeService {
    private const val TRANSACTION_CODE =
        ('_'.code shl 24) or ('V'.code shl 16) or ('E'.code shl 8) or 'C'.code
    private const val TAG = "AevixZygiskBridge"

    /** Actions supported by the manual IPC bridge. */
    private enum class Action {
        UNKNOWN,
        SEND_BINDER, // Daemon sending the system service binder
        GET_BINDER, // Process requesting its specific application service
    }

    private class Connection(val binder: IBinder) : DeathRecipient {
        val service: IAevixDaemon = IAevixDaemon.Stub.asInterface(binder)

        override fun binderDied() {
            synchronized(BridgeService) {
                if (connection === this) connection = null
            }
            unlink()
            Log.e(TAG, "Aevix daemon service died.")
        }

        fun unlink() {
            runCatching { binder.unlinkToDeath(this, 0) }
        }
    }

    @Volatile private var connection: Connection? = null
    private val connectedService: IAevixDaemon?
        get() = connection?.service

    // Kept strongly reachable for the entire system_server process lifetime.
    private val systemServerLifeToken = Binder()

    /**
     * Runs the hand-off to the daemon off the transaction's own thread.
     *
     * Every process on the device that is in scope asks for its binder here, and asks from its own
     * fork, while `system_server` holds one of its binder threads for the answer. Answering means a
     * synchronous binder call into the daemon, and the daemon was -- until its cache stopped being
     * rebuilt on the calling thread -- able to spend hundreds of milliseconds on a disk walk before
     * it replied. Sixteen of those at once is the whole pool, and a framework with no free binder
     * thread is a framework the watchdog kills.
     *
     * Bounded so a daemon that stops answering cannot cause unbounded thread growth. Rejected
     * work fails closed: that process starts without injection rather than consuming the Binder pool.
     */
    private val attachCalls = ThreadPoolExecutor(
        4, 8, 30L, TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        { runnable -> Thread(runnable, "aevix-bridge-attach").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    /** How long `system_server` will hold a binder thread waiting for the daemon's answer. */
    private const val ATTACH_TIMEOUT_MS = 2000L

    /** Returns the active Aevix daemon service interface. */
    @JvmStatic fun getService(): IAevixDaemon? = connectedService

    /**
     * Reattach the already-running system_server to a replacement daemon. This transaction came
     * from root; clear its identity so every nested daemon call is authenticated as system_server.
     */
    @Synchronized
    private fun receiveFromBridge(binder: IBinder?): Boolean {
        if (binder == null) {
            Log.e(TAG, "Received null binder from bridge.")
            return false
        }

        val token = Binder.clearCallingIdentity()
        val next = Connection(Binder_allowBlocking(binder))
        try {
            if (connection?.binder === next.binder && binder.isBinderAlive) return true
            next.binder.linkToDeath(next, 0)

            val framework = next.service.attachProcess(
                Process.myUid(),
                Process.myPid(),
                "system",
                systemServerLifeToken,
            ) ?: return false

            if (!AevixServiceClient.reconnectSystemServer(framework, next.service)) return false

            val activityThread = ActivityThread.currentActivityThread()
                ?: throw IllegalStateException("system_server ActivityThread is unavailable")
            val appThread = activityThread.applicationThread as android.app.IApplicationThread
            next.service.dispatchSystemServerContext(
                appThread.asBinder(),
                Context_getActivityToken(activityThread.systemContext),
            )
            check(binder.isBinderAlive) { "Aevix daemon died during system_server reattachment" }

            val previous = connection
            connection = next
            previous?.unlink()
            Log.i(TAG, "Aevix daemon binder linked; system_server registration restored.")
            return true
        } catch (failure: Throwable) {
            Log.e(TAG, "Cannot reattach system_server to Aevix daemon", failure)
            return false
        } finally {
            if (connection !== next) next.unlink()
            Binder.restoreCallingIdentity(token)
        }
    }

    /** Handles manual parcel transactions. Called via reflection/JNI from the native hook. */
    @JvmStatic
    fun onTransact(data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return try {
            val actionIdx = data.readInt()
            val action = Action.values().getOrElse(actionIdx) { Action.UNKNOWN }

            Log.d(TAG, "onTransact: action=$action, callerUid=${Binder.getCallingUid()}")

            when (action) {
                Action.SEND_BINDER -> {
                    // Only allow root (UID 0) to push the initial service binder
                    if (Binder.getCallingUid() == 0) {
                        val attached = receiveFromBridge(data.readStrongBinder())
                        reply?.writeNoException()
                        attached
                    } else false
                }

                Action.GET_BINDER -> {
                    val processName = data.readString()
                    val heartBeat = data.readStrongBinder()
                    // Read here rather than inside the call below: these are the kernel's answer
                    // about whoever sent this transaction, and a pooled thread has no transaction
                    // of its own to be told about.
                    val callerUid = Binder.getCallingUid()
                    val callerPid = Binder.getCallingPid()
                    val daemon = connectedService

                    val appBinder: IBinder? =
                        if (daemon == null || heartBeat == null) null
                        else {
                            // Bound outside the lambda: the AIDL parameter is non-null at the
                            // Kotlin level, and a smart cast does not survive the capture.
                            val heartbeat = heartBeat
                            try {
                                val pending =
                                    attachCalls.submit(
                                        Callable {
                                            runCatching {
                                                    daemon
                                                        .attachProcess(
                                                            callerUid, callerPid, processName, heartbeat
                                                        )
                                                        ?.asBinder()
                                                }
                                                .getOrNull()
                                        })
                                try {
                                    pending.get(ATTACH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                } catch (timeout: TimeoutException) {
                                    // Interrupt the worker where possible. A Binder call may ignore
                                    // interruption, but the executor's hard thread/queue bounds still
                                    // cap the damage if the daemon is wedged.
                                    pending.cancel(true)
                                    attachCalls.purge()
                                    Log.w(
                                        TAG,
                                        "Daemon did not answer within ${ATTACH_TIMEOUT_MS}ms" +
                                            " for $processName; starting it unhooked",
                                    )
                                    null
                                } catch (interrupted: InterruptedException) {
                                    pending.cancel(true)
                                    attachCalls.purge()
                                    Thread.currentThread().interrupt()
                                    Log.w(TAG, "Interrupted while waiting for daemon attach of $processName")
                                    null
                                }
                            } catch (rejected: RejectedExecutionException) {
                                Log.w(TAG, "Bridge attach capacity exhausted; skipping $processName")
                                null
                            }
                        }

                    if (appBinder != null && reply != null) {
                        reply.writeNoException()
                        reply.writeStrongBinder(appBinder)
                        true
                    } else false
                }
                else -> false
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error handling bridge transaction", e)
            false
        }
    }

    /**
     * Entry point for the JNI hook in [IPCBridge.cpp].
     *
     * @param obj The Binder object being called.
     * @param code The transaction code.
     * @param dataObj Native pointer to the data Parcel.
     * @param replyObj Native pointer to the reply Parcel.
     * @param flags Transaction flags.
     * @return True if the transaction was handled.
     */
    @JvmStatic
    fun execTransact(obj: IBinder, code: Int, dataObj: Long, replyObj: Long, flags: Int): Boolean {
        if (code != TRANSACTION_CODE) return false

        val data = dataObj.asParcel()
        val reply = replyObj.asParcel()

        if (data == null || reply == null) {
            Log.w(TAG, "Transaction dropped: null parcel pointers.")
            return false
        }

        return try {
            onTransact(data, reply, flags)
        } catch (e: Exception) {
            if (flags and IBinder.FLAG_ONEWAY == 0) {
                reply.setDataPosition(0)
                reply.writeException(e)
            }
            Log.e(TAG, "Exception during execTransact", e)
            true // We handled it, even if by returning an exception
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
