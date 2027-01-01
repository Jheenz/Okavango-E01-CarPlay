package com.coorlay.coolray

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import java.io.Closeable
import com.coorlay.transport.WirelessBluetoothPeer
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Direct mapping of the VF12LQJ Neusoft/Nforetek factory Bluetooth APIs. */
object OkavangoFactoryBluetooth {
    const val PACKAGE = "com.neusoft.geely.btphone.nf"
    const val SERVICE = "$PACKAGE.BtManagerService"
    const val ACTION = "$PACKAGE.service.BtPhoneManagerService"
    const val MANAGER_DESCRIPTOR = "com.neusoft.geely.btphone.service.IBtPhoneManager"
    const val SETTINGS_DESCRIPTOR = "com.ecarx.xui.adaptapi.bt1.settings.IBtSettings"
    const val HFP_DESCRIPTOR = "com.ecarx.xui.adaptapi.bt1.hfp.IHfp"
    const val A2DP_DESCRIPTOR = "com.ecarx.xui.adaptapi.bt1.a2dp.IA2dp"
    private const val SETTINGS_CALLBACK_DESCRIPTOR =
        "com.ecarx.xui.adaptapi.bt1.settings.IBtSettingsCallback"
    private const val HFP_CALLBACK_DESCRIPTOR =
        "com.ecarx.xui.adaptapi.bt1.hfp.IHfpCallback"
    private const val A2DP_CALLBACK_DESCRIPTOR =
        "com.ecarx.xui.adaptapi.bt1.a2dp.IA2dpCallback"

    data class Snapshot(
        val localAddress: String,
        val localName: String,
        val enabled: Boolean,
        val state: Int,
        val paired: List<WirelessBluetoothPeer>,
        val hfpAddress: String?,
        val a2dpAddress: String?,
        val sppBinderPresent: Boolean,
    )

    fun isAvailable(context: Context): Boolean =
        OemBluetoothControl.resolve(context) == PACKAGE

    fun observe(
        context: Context,
        onChange: () -> Unit,
        report: (String) -> Unit = {},
    ): Closeable {
        val app = context.applicationContext ?: context
        val handler = Handler(Looper.getMainLooper())
        val notify = { handler.post { onChange() } }
        val hfpCallback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == android.os.IBinder.INTERFACE_TRANSACTION) {
                    reply?.writeString(HFP_CALLBACK_DESCRIPTOR)
                    return true
                }
                if (code == 1 || code == 2 || code == 3 || code == 4) {
                    data.enforceInterface(HFP_CALLBACK_DESCRIPTOR)
                    notify()
                    reply?.writeNoException()
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val a2dpCallback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == android.os.IBinder.INTERFACE_TRANSACTION) {
                    reply?.writeString(A2DP_CALLBACK_DESCRIPTOR)
                    return true
                }
                if (code == 1 || code == 2) {
                    data.enforceInterface(A2DP_CALLBACK_DESCRIPTOR)
                    notify()
                    reply?.writeNoException()
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val settingsCallback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == android.os.IBinder.INTERFACE_TRANSACTION) {
                    reply?.writeString(SETTINGS_CALLBACK_DESCRIPTOR)
                    return true
                }
                if (code in 1..4 || code == 8) {
                    data.enforceInterface(SETTINGS_CALLBACK_DESCRIPTOR)
                    notify()
                    reply?.writeNoException()
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val settings = java.util.concurrent.atomic.AtomicReference<IBinder?>()
        val hfp = java.util.concurrent.atomic.AtomicReference<IBinder?>()
        val a2dp = java.util.concurrent.atomic.AtomicReference<IBinder?>()
        var bound = false
        var closed = false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (closed) return
                try {
                    val settingsBinder = transactBinder(service, MANAGER_DESCRIPTOR, 8)
                    val hfpBinder = transactBinder(service, MANAGER_DESCRIPTOR, 1)
                    val a2dpBinder = transactBinder(service, MANAGER_DESCRIPTOR, 2)
                    settings.set(settingsBinder)
                    hfp.set(hfpBinder)
                    a2dp.set(a2dpBinder)
                    settingsBinder?.let {
                        registerCallback(it, SETTINGS_DESCRIPTOR, 2, settingsCallback)
                    }
                    hfpBinder?.let {
                        registerCallback(it, HFP_DESCRIPTOR, 2, hfpCallback)
                    }
                    a2dpBinder?.let {
                        registerCallback(it, A2DP_DESCRIPTOR, 2, a2dpCallback)
                    }
                    report("Factory Bluetooth HFP/A2DP/settings observers registered")
                } catch (error: Throwable) {
                    report(
                        "Factory Bluetooth observer registration failed: " +
                            "${error.javaClass.simpleName}: ${error.message}",
                    )
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (!closed) notify()
            }
        }
        handler.post {
            if (!closed) {
                bound = app.bindService(
                    Intent().setComponent(ComponentName(PACKAGE, SERVICE)),
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
                if (!bound) report("Factory Bluetooth observer bind was rejected")
            }
        }
        return Closeable {
            closed = true
            settings.get()?.let { unregisterCallback(it, SETTINGS_DESCRIPTOR, 3, settingsCallback) }
            hfp.get()?.let { unregisterCallback(it, HFP_DESCRIPTOR, 3, hfpCallback) }
            a2dp.get()?.let { unregisterCallback(it, A2DP_DESCRIPTOR, 3, a2dpCallback) }
            handler.post {
                if (bound) try { app.unbindService(connection) } catch (_: Throwable) {}
            }
        }
    }

    fun read(context: Context, timeoutMillis: Long = 3000): Snapshot {
        val app = context.applicationContext ?: context
        val connected = CountDownLatch(1)
        val binder = AtomicReference<IBinder?>()
        val failure = AtomicReference<Throwable?>()
        var bound = false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                binder.set(service)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {
                failure.set(IllegalStateException("Factory Bluetooth manager disconnected"))
                connected.countDown()
            }
        }
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            try {
                bound = app.bindService(
                    Intent().setComponent(ComponentName(PACKAGE, SERVICE)),
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
                if (!bound) {
                    failure.set(IllegalStateException("Factory Bluetooth manager bind rejected"))
                    connected.countDown()
                }
            } catch (error: Throwable) {
                failure.set(error)
                connected.countDown()
            }
        }
        if (!connected.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
            unbind(app, handler, connection, bound)
            throw IOException("Factory Bluetooth manager bind timed out")
        }
        failure.get()?.let { error ->
            unbind(app, handler, connection, bound)
            throw IOException("Factory Bluetooth manager unavailable", error)
        }
        val manager = binder.get() ?: run {
            unbind(app, handler, connection, bound)
            throw IOException("Factory Bluetooth manager unavailable")
        }
        return try {
            readManager(manager)
        } finally {
            unbind(app, handler, connection, bound)
        }
    }

    private fun readManager(manager: IBinder): Snapshot {
        checkDescriptor(manager, MANAGER_DESCRIPTOR)
        val settings = transactBinder(manager, MANAGER_DESCRIPTOR, 8)
            ?: throw IOException("Neusoft Bluetooth settings Binder unavailable")
        val hfp = transactBinder(manager, MANAGER_DESCRIPTOR, 1)
        val a2dp = transactBinder(manager, MANAGER_DESCRIPTOR, 2)
        val spp = transactBinder(manager, MANAGER_DESCRIPTOR, 9) != null

        val local = transactString(settings, SETTINGS_DESCRIPTOR, 16)
            .let(::normalizeAddress)
        val localName = transactString(settings, SETTINGS_DESCRIPTOR, 14)
            .trim()
        val enabled = transactBoolean(settings, SETTINGS_DESCRIPTOR, 18)
        val state = transactInt(settings, SETTINGS_DESCRIPTOR, 19)
        val paired = readPairedDevices(settings)
        val hfpAddress = hfp?.takeIf {
            transactBoolean(it, HFP_DESCRIPTOR, 5)
        }?.let { binder ->
            transactString(binder, HFP_DESCRIPTOR, 6).let(::normalizeAddressOrNull)
        }
        val a2dpAddress = a2dp?.takeIf {
            transactBoolean(it, A2DP_DESCRIPTOR, 5)
        }?.let { binder ->
            transactString(binder, A2DP_DESCRIPTOR, 6).let(::normalizeAddressOrNull)
        }
        return Snapshot(local, localName, enabled, state, paired, hfpAddress, a2dpAddress, spp)
    }

    private fun readPairedDevices(settings: IBinder): List<WirelessBluetoothPeer> {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SETTINGS_DESCRIPTOR)
            check(settings.transact(11, data, reply, 0)) { "Paired-device transaction rejected" }
            reply.readException()
            val result = linkedMapOf<String, WirelessBluetoothPeer>()
            val devices = reply.readTypedListFromReflection(
                "com.ecarx.xui.adaptapi.bt1.common.BtDevice",
            )
            for (device in devices) {
                val address = normalizeAddress(readParcelableProperty(device, "address"))
                if (!MAC.matches(address) || address == "00:00:00:00:00:00") continue
                val name = readParcelableProperty(device, "name")?.takeIf { it.isNotBlank() }
                    ?: "Bluetooth device"
                result[address] = WirelessBluetoothPeer(address, name)
            }
            result.values.toList()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun readParcelableProperty(value: Any, name: String): String? = try {
        val field = value.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field.get(value) as? String
    } catch (_: Throwable) {
        null
    }

    private fun Parcel.readTypedListFromReflection(className: String): List<Any> {
        val deviceClass = Class.forName(className)
        val creator = deviceClass.getField("CREATOR").get(null)
        val result = ArrayList<Any>()
        try {
            val method = Parcel::class.java.getMethod(
                "readTypedList",
                MutableList::class.java,
                android.os.Parcelable.Creator::class.java,
            )
            method.invoke(this, result, creator)
        } catch (_: Throwable) {
            val array = try {
                val method = Parcel::class.java.getMethod(
                    "createTypedArrayList",
                    android.os.Parcelable.Creator::class.java,
                )
                @Suppress("UNCHECKED_CAST")
                method.invoke(this, creator) as? ArrayList<Any>
            } catch (_: Throwable) {
                null
            }
            if (array != null) result.addAll(array)
        }
        return result
    }

    private fun transactBinder(binder: IBinder, descriptor: String, code: Int): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(descriptor)
            check(binder.transact(code, data, reply, 0)) { "Binder transaction $code rejected" }
            reply.readException()
            reply.readStrongBinder()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactString(binder: IBinder, descriptor: String, code: Int): String {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(descriptor)
            check(binder.transact(code, data, reply, 0)) { "Binder transaction $code rejected" }
            reply.readException()
            reply.readString().orEmpty()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactBoolean(binder: IBinder, descriptor: String, code: Int): Boolean =
        transactInt(binder, descriptor, code) != 0

    private fun transactInt(binder: IBinder, descriptor: String, code: Int): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(descriptor)
            check(binder.transact(code, data, reply, 0)) { "Binder transaction $code rejected" }
            reply.readException()
            reply.readInt()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun registerCallback(binder: IBinder, descriptor: String, code: Int, callback: Binder) {
        transactCallback(binder, descriptor, code, callback)
    }

    private fun unregisterCallback(binder: IBinder, descriptor: String, code: Int, callback: Binder) {
        runCatching { transactCallback(binder, descriptor, code, callback) }
    }

    private fun transactCallback(binder: IBinder, descriptor: String, code: Int, callback: Binder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            data.writeStrongBinder(callback)
            check(binder.transact(code, data, reply, 0)) { "Callback transaction $code rejected" }
            reply.readException()
            check(reply.readInt() != 0) { "Callback transaction $code returned false" }
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun checkDescriptor(binder: IBinder, descriptor: String) {
        check(binder.interfaceDescriptor == descriptor) { "Unexpected factory Binder descriptor" }
    }

    private fun unbind(context: Context, handler: Handler, connection: ServiceConnection, bound: Boolean) {
        if (!bound) return
        handler.post {
            try { context.unbindService(connection) } catch (_: Throwable) {}
        }
    }

    private val MAC = Regex("(?i)([0-9A-F]{2}:){5}[0-9A-F]{2}")

    private fun normalizeAddress(value: String?): String {
        val compact = value?.trim()?.uppercase(java.util.Locale.US)
            ?.replace(":", "")
            ?.replace("-", "")
            .orEmpty()
        return if (compact.matches(Regex("^[0-9A-F]{12}$"))) {
            (0 until 12 step 2).joinToString(":") { compact.substring(it, it + 2) }
        } else {
            value?.trim()?.uppercase(java.util.Locale.US).orEmpty()
        }
    }

    internal fun normalizeAddressForTest(value: String?): String = normalizeAddress(value)

    private fun normalizeAddressOrNull(value: String?): String? =
        normalizeAddress(value).takeIf { MAC.matches(it) && it != "00:00:00:00:00:00" }
}
