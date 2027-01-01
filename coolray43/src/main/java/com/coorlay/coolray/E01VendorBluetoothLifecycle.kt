package com.coorlay.coolray

import android.content.Context
import java.io.File

/** Conservative VF12LQJ lifecycle gate for an authorized vendor Bluetooth bridge. */
object E01VendorBluetoothLifecycle {
    data class Snapshot(
        val device: String,
        val firmware: String,
        val factoryBluetoothAvailable: Boolean,
        val extraUtilsAvailable: Boolean,
        val gocSppSocketPresent: Boolean,
        val hfpAddress: String?,
        val a2dpAddress: String?,
    )

    data class ActivationDecision(
        val allowed: Boolean,
        val nativeActivationEnabled: Boolean,
        val reason: String,
        val snapshot: Snapshot,
    )

    fun snapshot(context: Context): Snapshot {
        val compatibility = E01VendorBluetoothProbe.compatibility(context)
        val probe = E01VendorBluetoothProbe.probe(context)
        val factory = runCatching { OkavangoFactoryBluetooth.read(context) }.getOrNull()
        return Snapshot(
            device = compatibility.device,
            firmware = probe.firmware,
            factoryBluetoothAvailable = probe.factoryBluetoothPackage,
            extraUtilsAvailable = probe.privilegedBridgeAvailable,
            gocSppSocketPresent = File(E01VendorBluetoothProbe.GOC_SPP_SOCKET).exists(),
            hfpAddress = factory?.hfpAddress,
            a2dpAddress = factory?.a2dpAddress,
        )
    }

    /**
     * Returns the activation gate for a future authorized VF12LQJ native provider.
     *
     * This method never executes commands, restarts gocsdk, swaps binaries or
     * removes process ownership. Native activation remains disabled until a
     * provider supplies the VF12LQJ ABI, socket contract and restoration plan.
     */
    fun decision(context: Context): ActivationDecision {
        val snapshot = snapshot(context)
        val reason = when {
            snapshot.device.uppercase() != E01VendorBluetoothProbe.OKAVANGO_DEVICE ->
                "Mario compatibility gate mismatch: device=${snapshot.device}"
            !snapshot.factoryBluetoothAvailable ->
                "Neusoft/Nforetek factory BtManagerService unavailable"
            !snapshot.extraUtilsAvailable ->
                "ExtraUtilsService unavailable"
            snapshot.gocSppSocketPresent ->
                "An existing goc_spp endpoint was found; native ownership is not established"
            else ->
                "Approved VF12LQJ GOC/Neusoft UUID128 RFCOMM provider and ABI are unavailable"
        }
        return ActivationDecision(
            allowed = false,
            nativeActivationEnabled = false,
            reason = reason,
            snapshot = snapshot,
        )
    }

    /** Identifies whether an already-authorized bridge is no longer needed. */
    fun sessionEndedRequiresFactoryRestore(snapshot: Snapshot): Boolean =
        snapshot.extraUtilsAvailable && snapshot.factoryBluetoothAvailable
}
