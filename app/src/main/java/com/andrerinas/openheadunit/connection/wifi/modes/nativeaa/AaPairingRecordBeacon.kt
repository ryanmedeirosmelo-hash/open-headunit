package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherMode
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.esp32.Esp32RelaySession
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps the Android Auto record (and the stand-in Hands-Free record where the radio has none)
 * published while a phone may be pairing and the native listener is down. [PairingRecordPolicy]
 * says when, and why it matters.
 *
 * It only publishes. A phone that connects to it is let go at once, since the handshake belongs to
 * [NativeAaHandshakeManager]; what counts is that the records are in the phone's cache when its
 * service discovery runs. The two never hold the same UUID together: the manager calls
 * [yieldToNativeListener] before opening its own, and [nativeListenerStopped] once it has closed
 * them.
 */
object AaPairingRecordBeacon {

    private val AA_UUID: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")
    private val HFP_UUID: UUID = UUID.fromString(HfpServiceRecordPolicy.HANDS_FREE_UUID)

    private val lock = Any()
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AaPairingRecordBeacon").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var windowEnd = 0L
    private var nativeListenerHolds = false
    private val held = mutableListOf<BluetoothServerSocket>()
    private var expiry: ScheduledFuture<*>? = null

    /** A Bluetooth broadcast that may mean a phone is about to read this unit's records. */
    fun onPairingSignal(context: Context, signal: PairingRecordPolicy.Signal, what: String) {
        if (signal == PairingRecordPolicy.Signal.OTHER) return
        val ctx = context.applicationContext
        synchronized(lock) {
            appContext = ctx
            val now = SystemClock.elapsedRealtime()
            val before = windowEnd
            windowEnd = PairingRecordPolicy.windowEnd(now, windowEnd, signal)
            if (windowEnd != before) {
                AppLog.i("PairingBeacon: $what; pairing window open for ${(windowEnd - now) / 1000}s.")
            }
            scheduleExpiryLocked(windowEnd - now)
        }
        worker.execute { reconcile("pairing: $what") }
    }

    /**
     * The native listener is about to open its records. Closes ours first, synchronously, so the
     * two never hold the same UUID at once.
     */
    fun yieldToNativeListener() {
        synchronized(lock) {
            nativeListenerHolds = true
            if (held.isNotEmpty()) {
                AppLog.i("PairingBeacon: the native listener is taking the Android Auto record over.")
                closeHeldLocked()
            }
        }
    }

    /** The native listener has closed its records; take them back if a pairing is still open. */
    fun nativeListenerStopped(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            nativeListenerHolds = false
        }
        worker.execute { reconcile("native listener stopped") }
    }

    /** The service is going away: nothing of ours may outlive it. */
    fun shutdown() {
        synchronized(lock) {
            windowEnd = 0L
            expiry?.cancel(false)
            expiry = null
            closeHeldLocked()
        }
    }

    private fun scheduleExpiryLocked(delayMs: Long) {
        expiry?.cancel(false)
        expiry = worker.schedule({ reconcile("pairing window closed") }, delayMs.coerceAtLeast(0L) + 50L, TimeUnit.MILLISECONDS)
    }

    private fun reconcile(why: String) {
        synchronized(lock) {
            val ctx = appContext ?: return
            val hold = PairingRecordPolicy.shouldHold(
                now = SystemClock.elapsedRealtime(),
                windowEnd = windowEnd,
                nativeListenerHolds = nativeListenerHolds,
                nativeOverOwnRadio = nativeOverOwnRadio(ctx),
            )
            when {
                hold && held.isEmpty() -> openLocked(ctx, why)
                !hold && held.isNotEmpty() -> {
                    AppLog.i("PairingBeacon: releasing the stand-in records ($why).")
                    closeHeldLocked()
                }
            }
        }
    }

    private fun nativeOverOwnRadio(ctx: Context): Boolean = try {
        App.provide(ctx).settings.wifiConnectionMode == WifiLauncherMode.NATIVE &&
            !Esp32RelaySession.hasSavedEsp32Relay(ctx) &&
            NativeAaHandshakeManager.transportRoute(ctx) == ExternalBtTransportPolicy.Route.NORMAL
    } catch (e: Exception) {
        AppLog.w("PairingBeacon: could not read the wireless route: ${e.message}")
        false
    }

    @SuppressLint("MissingPermission")
    private fun openLocked(ctx: Context, why: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return
        val adapter = BluetoothHelper.getBluetoothAdapter(ctx)
        if (adapter == null || !adapter.isEnabled) return
        try {
            held += adapter.listenUsingRfcommWithServiceRecord("AndroidAuto", AA_UUID).also { serve(it, "Android Auto") }
        } catch (e: Exception) {
            AppLog.w("PairingBeacon: the radio refused the Android Auto record: ${e.message}")
            return
        }
        if (HfpServiceRecordPolicy.shouldRegisterDummyHfp(localUuids(adapter))) {
            try {
                held += adapter.listenUsingRfcommWithServiceRecord("Hands-Free Unit", HFP_UUID).also { serve(it, "Hands-Free") }
            } catch (e: Exception) {
                AppLog.w("PairingBeacon: the radio refused the stand-in Hands-Free record: ${e.message}")
            }
        }
        AppLog.i("PairingBeacon: the native listener is down during a pairing, so the Android Auto record is published in its place ($why). A phone pairing now caches this unit as a wireless head unit.")
    }

    /** Lets any phone that connects go: the handshake is the native listener's, not ours. */
    private fun serve(server: BluetoothServerSocket, record: String) {
        Thread({
            try {
                while (true) {
                    val socket = server.accept() ?: continue
                    val address = try { socket.remoteDevice.address } catch (_: Exception) { "?" }
                    AppLog.i("PairingBeacon: $address connected to the stand-in $record record before the native listener was up; closing it so the phone retries against the real one.")
                    try { socket.close() } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                // Closed by closeHeldLocked(): the expected way out.
            }
        }, "AaPairingRecordBeacon-$record").apply { isDaemon = true }.start()
    }

    private fun closeHeldLocked() {
        held.forEach { try { it.close() } catch (_: Exception) {} }
        held.clear()
    }

    /** getUuids() is hidden API, read reflectively; null means it could not be asked. */
    private fun localUuids(adapter: BluetoothAdapter): List<String>? = try {
        when (val raw = adapter.javaClass.getMethod("getUuids").invoke(adapter)) {
            is Array<*> -> raw.mapNotNull { it?.toString() }
            is List<*> -> raw.mapNotNull { it?.toString() }
            else -> null
        }
    } catch (_: Throwable) {
        null
    }
}
