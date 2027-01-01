package com.coorlay.coolray

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import dalvik.system.DexFile
import java.io.File

/** Read-only detection for Mario-compatible E01 vendor Bluetooth. Activation is never implicit. */
object E01VendorBluetoothProbe {
    const val SERVICE_NAME = "ExtraUtilsService"
    const val DESCRIPTOR = "com.neusoft.alfus.os.IExtraUtilsService"
    const val FIRMWARE_PROPERTY = "ro.build.description"
    const val GOC_SPP_SOCKET = "/dev/socket/goc_spp"
    const val FACTORY_BLUETOOTH_PACKAGE = "com.neusoft.geely.btphone.nf"
    const val MARIO_MODEL = "E01"
    const val MARIO_DEVICE = "FS11GQJ"
    const val OKAVANGO_MODEL = "E01"
    const val OKAVANGO_DEVICE = "VF12LQJ"
    const val MARIO_REQUIREMENT_PACKAGE = "ecarx.bluetooth.service"

    data class Compatibility(
        val model: String,
        val device: String,
        val marioPackagePresent: Boolean,
        val okavangoBtPackagePresent: Boolean,
        val gocSocketPresent: Boolean,
        val compatible: Boolean,
        val reason: String,
    )
    const val TRANSACTION_GET_MESSAGE = 6
    const val EVENT_SHELL = 8
    const val ACTION_EXEC = 0
    const val RC_MARKER = "__COORLAY_EXTRAUTILS_RC:"

    data class Result(
        val privilegedBridgeAvailable: Boolean,
        val factoryBluetoothPackage: Boolean,
        val gocSocketPresent: Boolean,
        val firmware: String,
        val activationEnabled: Boolean,
        val blocker: String?,
    )

    data class ShellResult(
        val available: Boolean,
        val success: Boolean,
        val output: String,
    )

    fun testHarmlessShellAccess(): ShellResult {
        val binder = findExtraUtilsService()
            ?: return ShellResult(false, false, "ExtraUtilsService unavailable")
        val command = "{ echo EXTRA_UTILS_OK; } 2>&1; rc=\$?; echo $RC_MARKER\$rc"
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(DESCRIPTOR)
            request.writeInt(EVENT_SHELL)
            request.writeInt(ACTION_EXEC)
            request.writeByteArray(command.toByteArray(Charsets.UTF_8))
            if (!binder.transact(TRANSACTION_GET_MESSAGE, request, reply, 0)) {
                reply.readException()
                ShellResult(true, false, "Binder transaction rejected")
            } else {
                reply.readException()
                val output = String(reply.createByteArray() ?: ByteArray(0), Charsets.UTF_8)
                val marker = output.lastIndexOf(RC_MARKER)
                if (marker < 0) ShellResult(true, false, "Malformed shell reply")
                else {
                    val rc = output.substring(marker + RC_MARKER.length).trim().toIntOrNull()
                    ShellResult(true, rc == 0, output.substring(0, marker).trim())
                }
            }
        } catch (error: Throwable) {
            ShellResult(true, false, "${error.javaClass.simpleName}: ${error.message}")
        } finally {
            reply.recycle()
            request.recycle()
        }
    }

    fun probe(context: Context): Result {
        val bridge = findExtraUtilsService()
        val descriptor = bridge?.let(::readDescriptor)
        val bridgeAvailable = bridge != null && descriptor == DESCRIPTOR
        val factory = OemBluetoothControl.resolve(context) == FACTORY_BLUETOOTH_PACKAGE
        val socket = File(GOC_SPP_SOCKET).exists()
        val firmware = readProperty(FIRMWARE_PROPERTY)
        val compatibleFirmware = firmware.contains("SWVX11A0126H5173", ignoreCase = true)
        val blocker = if (!bridgeAvailable) "ExtraUtilsService unavailable"
        else if (!factory) "Factory BtManagerService unavailable"
        else if (!socket) "Mario GOC SPP socket is not installed"
        else if (!compatibleFirmware) "Firmware compatibility requires an approved payload manifest"
        else "Approved private GOC payload compatibility manifest unavailable"
        return Result(
            privilegedBridgeAvailable = bridgeAvailable,
            factoryBluetoothPackage = factory,
            gocSocketPresent = socket,
            firmware = firmware,
            activationEnabled = false,
            blocker = blocker,
        )
    }

    fun compatibility(context: Context): Compatibility {
        val model = readProperty("ro.product.model")
        val device = readProperty("ro.product.device")
        val marioPackage = try {
            context.packageManager.getPackageInfo(MARIO_REQUIREMENT_PACKAGE, 0)
            true
        } catch (_: Throwable) {
            false
        }
        val okavangoPackage = OemBluetoothControl.resolve(context) == FACTORY_BLUETOOTH_PACKAGE
        val socket = File(GOC_SPP_SOCKET).exists()
        val compatible = model.equals(MARIO_MODEL, ignoreCase = true) &&
            device.equals(MARIO_DEVICE, ignoreCase = true) &&
            marioPackage &&
            okavangoPackage &&
            socket
        val reason = when {
            !marioPackage -> "Mario ECARX package gate unavailable: $MARIO_REQUIREMENT_PACKAGE"
            !model.equals(MARIO_MODEL, ignoreCase = true) -> "Mario model gate mismatch: model=$model"
            !device.equals(MARIO_DEVICE, ignoreCase = true) -> "Mario device gate mismatch: device=$device"
            !okavangoPackage -> "Okavango factory BtManagerService unavailable"
            !socket -> "Mario goc_spp listener unavailable"
            else -> "Candidate compatibility manifest still required"
        }
        return Compatibility(
            model = model,
            device = device,
            marioPackagePresent = marioPackage,
            okavangoBtPackagePresent = okavangoPackage,
            gocSocketPresent = socket,
            compatible = compatible,
            reason = reason,
        )
    }

    private fun findExtraUtilsService(): IBinder? = try {
        val manager = Class.forName("android.os.ServiceManager")
        val getService = manager.getMethod("getService", String::class.java)
        getService.invoke(null, SERVICE_NAME) as? IBinder
    } catch (_: Throwable) {
        null
    }

    private fun readDescriptor(binder: IBinder): String? = try {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            request.writeInterfaceToken(DESCRIPTOR)
            if (!binder.transact(IBinder.INTERFACE_TRANSACTION, request, reply, 0)) null
            else reply.readString()
        } finally {
            reply.recycle()
            request.recycle()
        }
    } catch (_: Throwable) {
        null
    }

    private fun readProperty(name: String): String = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val method = clazz.getMethod("get", String::class.java)
        method.invoke(null, name) as? String ?: "unknown"
    } catch (_: Throwable) {
        "unknown"
    }
}
