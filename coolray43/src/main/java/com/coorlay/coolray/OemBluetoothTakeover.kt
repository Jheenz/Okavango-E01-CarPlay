package com.coorlay.coolray

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Reversible factory-to-Android Bluetooth handoff. No native or serial command is sent. */
object OemBluetoothTakeover {
    private const val PREF_RESTORE_FACTORY = "bluetoothTakeoverRestoreFactory"
    private const val PREF_FACTORY_WAS_ON = "bluetoothTakeoverFactoryWasOn"
    private const val PREF_ANDROID_WAS_ON = "bluetoothTakeoverAndroidWasOn"
    private val running = AtomicBoolean()

    data class Snapshot(
        val factoryState: Int?,
        val factoryEnabled: Boolean?,
        val factoryReady: Boolean?,
        val androidState: Int?,
        val androidAddress: String?,
        val bluetoothProcesses: List<String>,
    )

    data class Result(
        val success: Boolean,
        val snapshotBefore: Snapshot,
        val snapshotAfter: Snapshot?,
        val factoryRestored: Boolean,
        val detail: String,
    )

    @SuppressLint("HardwareIds", "MissingPermission")
    fun execute(context: Context, report: (String) -> Unit): Result {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "Bluetooth takeover requires a worker"
        }
        if (!running.compareAndSet(false, true)) {
            val before = capture(context)
            return Result(false, before, null, false, "Another Bluetooth takeover operation is in progress")
        }
        val app = context.applicationContext ?: context
        val before = capture(app)
        android.util.Log.i("coorlay-bt", "TAKEOVER baseline factory=${before.factoryState}/${before.factoryEnabled} android=${before.androidState}")
        val prefs = app.getSharedPreferences("coorlay-bt-takeover", Context.MODE_PRIVATE)
        var restoreNeeded = false
        try {
            report("TAKEOVER original factory state=${before.factoryState} enabled=${before.factoryEnabled}")
            report("TAKEOVER original Android state=${before.androidState} address=${before.androidAddress ?: "none"}")
            report("TAKEOVER Bluetooth processes=${before.bluetoothProcesses.joinToString { it }.ifEmpty { "none" }}")

            if (before.factoryEnabled == false && before.factoryReady == true) {
                report("TAKEOVER factory Bluetooth is already OFF")
            } else {
                val off = OemBluetoothControl.request(app, enable = false) { line ->
                    report("TAKEOVER factory: $line")
                }
                restoreNeeded = true
                if (off.error != null || off.state != OemBluetoothControl.STATE_OFF) {
                    return restoreWithResult(app, prefs, before, restoreNeeded,
                        "Factory Bluetooth did not reach OFF: ${off.error ?: "state=${off.state}"}",
                        report)
                }
                report("TAKEOVER factory OFF confirmed")
            }

            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter == null) {
                return restoreWithResult(app, prefs, before, restoreNeeded,
                    "Android BluetoothAdapter unavailable after factory release", report)
            }

            val early = adapter.state
            report("TAKEOVER Android Bluetooth state before enable=$early")
            if (early != BluetoothAdapter.STATE_ON) {
                val accepted = adapter.enable()
                report("TAKEOVER Android enable returned=$accepted")
                if (!accepted) {
                    return restoreWithResult(app, prefs, before, restoreNeeded,
                        "Android Bluetooth enable rejected", report)
                }
            }

            val deadline = SystemClock.elapsedRealtime() + 12_000L
            var state = adapter.state
            while (state != BluetoothAdapter.STATE_ON && SystemClock.elapsedRealtime() < deadline) {
                report("TAKEOVER Android Bluetooth waiting state=$state")
                Thread.sleep(250)
                state = adapter.state
            }
            val after = capture(app)
            if (state != BluetoothAdapter.STATE_ON) {
                return restoreWithResult(app, prefs, before, true,
                    "Android Bluetooth timeout; final state=$state", report)
            }
            if (after.androidAddress.isNullOrBlank()) {
                return restoreWithResult(app, prefs, before, true,
                    "Android Bluetooth ON but local hardware address unavailable", report)
            }
            prefs.edit()
                .putBoolean(PREF_RESTORE_FACTORY, true)
                .putBoolean(PREF_FACTORY_WAS_ON, before.factoryEnabled == true)
                .putBoolean(PREF_ANDROID_WAS_ON, before.androidState == BluetoothAdapter.STATE_ON)
                .apply()
            report("TAKEOVER Android Bluetooth ON address=${after.androidAddress}")
            report("TAKEOVER factory releases=UNVERIFIED; restore obligation saved")
            return Result(
                success = true,
                snapshotBefore = before,
                snapshotAfter = after,
                factoryRestored = false,
                detail = "Android Bluetooth initialized. RFCOMM test not started.",
            )
        } catch (error: Throwable) {
            return restoreWithResult(app, prefs, before, restoreNeeded || true,
                "Takeover failed: ${error.javaClass.simpleName}: ${error.message}", report)
        } finally {
            running.set(false)
        }
    }

    fun restore(context: Context, report: (String) -> Unit): Boolean {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences("coorlay-bt-takeover", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_RESTORE_FACTORY, false)) return true
        val factoryWasOn = prefs.getBoolean(PREF_FACTORY_WAS_ON, true)
        val result = OemBluetoothControl.request(app, enable = factoryWasOn) { line ->
            report("RESTORE factory: $line")
        }
        val restored = if (factoryWasOn) {
            result.error == null && result.state == OemBluetoothControl.STATE_ON
        } else {
            result.error == null && result.state == OemBluetoothControl.STATE_OFF
        }
        if (restored) prefs.edit().remove(PREF_RESTORE_FACTORY).apply()
        report("RESTORE factory result=$restored state=${result.state}")
        return restored
    }

    private fun restoreWithResult(
        app: Context,
        prefs: android.content.SharedPreferences,
        before: Snapshot,
        restoreNeeded: Boolean,
        detail: String,
        report: (String) -> Unit,
    ): Result {
        var factoryRestored = true
        if (restoreNeeded) {
            prefs.edit()
                .putBoolean(PREF_RESTORE_FACTORY, true)
                .putBoolean(PREF_FACTORY_WAS_ON, before.factoryEnabled == true)
                .putBoolean(PREF_ANDROID_WAS_ON, before.androidState == BluetoothAdapter.STATE_ON)
                .apply()
            factoryRestored = restore(app, report)
        }
        val after = capture(app)
        report("TAKEOVER failure=$detail")
        report("TAKEOVER after Android state=${after.androidState} factory state=${after.factoryState}")
        return Result(false, before, after, factoryRestored, detail)
    }

    @SuppressLint("HardwareIds", "MissingPermission")
    fun capture(context: Context): Snapshot {
        var factoryState: Int? = null
        var factoryEnabled: Boolean? = null
        var factoryReady: Boolean? = null
        try {
            val app = context.applicationContext ?: context
            val result = OemBluetoothControl.readSnapshot(app)
            factoryReady = result.ready
            factoryEnabled = result.enabled
            factoryState = result.state
        } catch (_: Throwable) {}

        val adapter = try { BluetoothAdapter.getDefaultAdapter() } catch (_: Throwable) { null }
        val androidState = try { adapter?.state } catch (_: Throwable) { null }
        val address = try {
            adapter?.address?.takeIf {
                it.matches(Regex("(?i)([0-9A-F]{2}:){5}[0-9A-F]{2}"))
            }
        } catch (_: Throwable) { null }

        val processes = mutableListOf<String>()
        try {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.runningAppProcesses.orEmpty()
                .filter { it.processName.contains("bluetooth", true) }
                .forEach { processes += "${it.processName}:pid=${it.pid}:importance=${it.importance}" }
        } catch (_: Throwable) {}
        return Snapshot(factoryState, factoryEnabled, factoryReady, androidState, address, processes)
    }
}
