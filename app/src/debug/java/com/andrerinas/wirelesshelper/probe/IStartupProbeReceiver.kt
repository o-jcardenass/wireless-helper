package com.andrerinas.wirelesshelper.probe

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Asks one question: is Android Auto's exported `IStartup` binder callable by us on this device?
 *
 * The caller check inside `onTransact` is gated by the server-pushed flag
 * `GearheadCarService__startup_proxy_signature_check_enabled`, so the answer is per device and
 * cannot be read from the APK. Debug-only, and the default probe has no side effects.
 */
class IStartupProbeReceiver : BroadcastReceiver() {

    companion object {
        const val TAG = "HUREV_PROBE"

        private const val GEARHEAD_PKG = "com.google.android.projection.gearhead"
        private const val STARTUP_SERVICE =
            "com.google.android.apps.auto.carservice.service.impl.GearheadCarStartupService"
        private const val ISTARTUP_TOKEN = "com.google.android.gms.car.startup.IStartup"

        /** `('_'<<24)|('N'<<16)|('T'<<8)|'F'`, the descriptor query every binder answers. */
        private const val INTERFACE_TRANSACTION = 0x5f4e5446

        private const val BIND_TIMEOUT_MS = 10_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        // A receiver's own context refuses bindService; the application one does not.
        val appContext = context.applicationContext
        val deep = intent.getBooleanExtra("deep", false)
        val pending = goAsync()
        val handler = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)

        lateinit var connection: ServiceConnection

        fun release() {
            if (!done.compareAndSet(false, true)) return
            handler.removeCallbacksAndMessages(null)
            try { appContext.unbindService(connection) } catch (e: Exception) {}
            pending.finish()
        }

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                try { probe(binder, deep) } finally { release() }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                Log.i(TAG, "service disconnected")
            }
        }

        val bindIntent = Intent().setComponent(ComponentName(GEARHEAD_PKG, STARTUP_SERVICE))
        val bound = try {
            appContext.bindService(bindIntent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            Log.w(TAG, "VERDICT: CLOSED at bind: ${e.message}")
            false
        }

        if (!bound) {
            Log.w(TAG, "VERDICT: could not bind $STARTUP_SERVICE. Android Auto missing, the " +
                "component gone, or package visibility not granted.")
            done.set(true)
            try { appContext.unbindService(connection) } catch (e: Exception) {}
            pending.finish()
            return
        }

        Log.i(TAG, "bound; waiting for onServiceConnected")
        handler.postDelayed({
            if (!done.get()) {
                Log.w(TAG, "VERDICT: bind never connected within ${BIND_TIMEOUT_MS}ms")
                release()
            }
        }, BIND_TIMEOUT_MS)
    }

    /**
     * The descriptor query is the whole probe: the signature check sits at the top of
     * `onTransact`, ahead of the dispatch, so it refuses this exactly as it would a real call.
     */
    private fun probe(binder: IBinder?, deep: Boolean) {
        if (binder == null) {
            Log.w(TAG, "VERDICT: onBind returned null")
            return
        }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            binder.transact(INTERFACE_TRANSACTION, data, reply, 0)

            // A refusal comes back as an exception header; a descriptor comes back as a bare
            // string whose length byte readException would misread. Only SecurityException here
            // is a verdict, so anything else it raises just means there was no header to read.
            reply.setDataPosition(0)
            try {
                reply.readException()
            } catch (e: SecurityException) {
                Log.w(TAG, "VERDICT: CLOSED. ${e.message}")
                return
            } catch (e: Exception) {
                // No exception header. Fall through and read the descriptor.
            }

            reply.setDataPosition(0)
            val descriptor = try { reply.readString() } catch (e: Exception) { null }
            when (descriptor) {
                ISTARTUP_TOKEN -> Log.i(TAG, "VERDICT: OPEN. descriptor=$descriptor")
                null, "" -> Log.w(TAG, "VERDICT: inconclusive, no descriptor in the reply")
                else -> Log.i(TAG, "VERDICT: OPEN, but the descriptor moved. " +
                    "expected=$ISTARTUP_TOKEN actual=$descriptor")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "VERDICT: CLOSED. ${e.message}")
            return
        } catch (e: Exception) {
            Log.w(TAG, "VERDICT: inconclusive, ${e.javaClass.simpleName}: ${e.message}")
            return
        } finally {
            reply.recycle()
            data.recycle()
        }

        if (deep) deepProbe(binder)
    }

    /**
     * Off by default. Confirms the gate covers a real dispatch and not only the descriptor query,
     * at the cost of one transaction whose meaning is unknown. Rig phones only.
     */
    private fun deepProbe(binder: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ISTARTUP_TOKEN)
            binder.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
            reply.readException()
            Log.i(TAG, "deep: txn 1 dispatched without the signature check")
        } catch (e: SecurityException) {
            Log.w(TAG, "deep: CLOSED on dispatch though the descriptor query passed: ${e.message}")
        } catch (e: Exception) {
            Log.i(TAG, "deep: txn 1 reached the dispatch and failed there " +
                "(${e.javaClass.simpleName}: ${e.message}), which is not a refusal")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
