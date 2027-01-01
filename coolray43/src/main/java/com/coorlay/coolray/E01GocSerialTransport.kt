package com.coorlay.coolray

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import com.coorlay.transport.BlockingDuplexByteStream
import com.coorlay.transport.WirelessBluetoothPeer
import com.coorlay.transport.WirelessBluetoothTransport
import java.io.IOException
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VF12LQJ serial-backed transport seam.
 *
 * The stock Nforetek GocsdkService owns `/dev/goc_serial`. This class never opens
 * that reader directly. A verified, process-local gateway must prove that it
 * submits commands and receives indications from that existing owner.
 */
object E01GocSerialCompatibility {
    const val VF12LQJ_DEVICE = "VF12LQJ"
    const val STOCK_GOC_SHA256 = "5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f"
    const val IAP2_UUID = "00000000-deca-fade-deca-deafdecacafe"

    fun firmwareDevice(): String = try {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("get", String::class.java).invoke(null, "ro.product.device")
            ?.toString().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    fun packagePresent(context: Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun compatible(context: Context): Boolean =
        firmwareDevice().equals(VF12LQJ_DEVICE, ignoreCase = true) &&
            packagePresent(context, "com.nforetek.bt")
}

enum class E01SppFraming {
    ADDRESS,
    INDEX,
}

/** Command bridge implemented only by an owner that has been verified on-device. */
interface E01GocSerialGateway {
    fun connect(address: String, uuid: UUID, framing: E01SppFraming, timeoutMillis: Long)
    fun send(address: String, framing: E01SppFraming, instanceIndex: Int, data: ByteArray)
    fun disconnect(address: String, framing: E01SppFraming, instanceIndex: Int)
    fun close()
}

class E01GocSerialTransport private constructor(
    private val gateway: E01GocSerialGateway,
    private val framing: E01SppFraming,
    private val address: String,
) : WirelessBluetoothTransport {
    private val closed = AtomicBoolean()
    private var stream: SerialSppStream? = null

    @SuppressLint("HardwareIds", "MissingPermission")
    override fun localAddress(): String {
        val adapter = runCatching { BluetoothAdapter.getDefaultAdapter()?.address }.getOrNull()
        val address = normalize(adapter)
        if (MAC.matches(address) && address != ZERO_ADDRESS) return address
        throw IOException("VF12LQJ factory local Bluetooth address unavailable")
    }

    @SuppressLint("MissingPermission")
    override fun pairedDevices(): List<WirelessBluetoothPeer> = try {
        BluetoothAdapter.getDefaultAdapter()?.bondedDevices.orEmpty().map {
            WirelessBluetoothPeer(normalize(it.address), it.name ?: "Bluetooth device")
        }.filter { MAC.matches(it.address) }
    } catch (_: Throwable) {
        emptyList()
    }

    override fun connect(address: String, uuid: UUID, timeoutMillis: Long): BlockingDuplexByteStream {
        if (closed.get()) throw IOException("VF12LQJ serial SPP transport is closed")
        val normalized = normalize(address)
        require(MAC.matches(normalized) && normalized != ZERO_ADDRESS) {
            "Bluetooth address must contain exactly 12 hexadecimal digits"
        }
        require(uuid.toString().equals(E01GocSerialCompatibility.IAP2_UUID, ignoreCase = true)) {
            "VF12LQJ serial SPP transport requires the iAP2 UUID128"
        }

        var last: Throwable? = null
        val deadline = System.nanoTime() + timeoutMillis.coerceIn(1, 60_000) * 1_000_000L
        repeat(3) { attempt ->
            if (closed.get()) throw IOException("VF12LQJ serial SPP transport cancelled")
            if (System.nanoTime() >= deadline) throw IOException("VF12LQJ serial SPP connection timed out")
            try {
                gateway.connect(normalized, uuid, framing, remainingMillis(deadline))
                val result = SerialSppStream(gateway, framing, normalized)
                stream = result
                return result
            } catch (error: Throwable) {
                last = error
                if (attempt < 2) Thread.sleep(minOf(200L, remainingMillis(deadline)))
            }
        }
        throw IOException("VF12LQJ serial SPP connection failed after 3 attempts", last)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stream?.close()
    }

    private fun remainingMillis(deadline: Long): Long =
        ((deadline - System.nanoTime()) / 1_000_000L).coerceIn(1, 60_000)

    companion object {
        private val MAC = Regex("(?i)([0-9A-F]{2}:){5}[0-9A-F]{2}")
        private const val ZERO_ADDRESS = "00:00:00:00:00:00"

        /** Native activation and competing serial readers remain disabled. */
        fun available(context: Context): Boolean = false

        fun open(context: Context): WirelessBluetoothTransport =
            throw IOException("VF12LQJ GOC serial SPP activation is disabled until UUID128 activation is authorized")

        internal fun normalize(value: String?): String {
            val compact = value?.trim()?.uppercase(Locale.US)
                ?.replace(":", "")
                ?.replace("-", "")
                .orEmpty()
            return if (compact.matches(Regex("^[0-9A-F]{12}$"))) {
                (0 until 12 step 2).joinToString(":") { compact.substring(it, it + 2) }
            } else {
                value?.trim().orEmpty()
            }
        }

        internal fun forTest(
            gateway: E01GocSerialGateway,
            framing: E01SppFraming = E01SppFraming.ADDRESS,
        ): E01GocSerialTransport =
            E01GocSerialTransport(gateway, framing, "")

        internal fun addressCommand(address: String, framing: E01SppFraming): String =
            if (framing == E01SppFraming.ADDRESS) {
                "AT#SP${normalize(address).replace(":", "")}"
            } else {
                "AT#SP0"
            }

        internal fun sendCommand(
            address: String,
            framing: E01SppFraming,
            instanceIndex: Int,
            hexData: String,
        ): String = if (framing == E01SppFraming.ADDRESS) {
            "AT#SG${normalize(address).replace(":", "")}$hexData"
        } else {
            "AT#SG$instanceIndex$hexData"
        }

        internal fun disconnectCommand(
            address: String,
            framing: E01SppFraming,
            instanceIndex: Int,
        ): String = if (framing == E01SppFraming.ADDRESS) {
            "AT#SH${normalize(address).replace(":", "")}"
        } else {
            "AT#SH$instanceIndex"
        }

        internal fun normalizeAddressForTest(value: String?): String = normalize(value)
    }
}

private class SerialSppStream(
    private val gateway: E01GocSerialGateway,
    private val framing: E01SppFraming,
    private val address: String,
) : BlockingDuplexByteStream {
    private val lock = java.lang.Object()
    private val pending = ArrayDeque<ByteArray>()
    private val closed = AtomicBoolean()
    private var instanceIndex = 0

    override fun send(data: ByteArray) {
        if (closed.get()) throw IOException("VF12LQJ serial SPP stream is closed")
        gateway.send(address, framing, instanceIndex, data)
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        synchronized(lock) {
            while (true) {
                if (pending.isNotEmpty()) {
                    val chunk = pending.removeFirst()
                    return if (chunk.size <= maxBytes) chunk else {
                        pending.addFirst(chunk.copyOfRange(maxBytes, chunk.size))
                        chunk.copyOf(maxBytes)
                    }
                }
                if (closed.get()) return ByteArray(0)
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return null
                try {
                    lock.wait(remaining / 1_000_000L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("VF12LQJ serial SPP receive interrupted")
                }
            }
        }
    }

    fun receive(bytes: ByteArray) {
        if (closed.get()) return
        synchronized(lock) {
            if (bytes.isNotEmpty()) {
                pending.addLast(bytes.copyOf())
                lock.notifyAll()
            }
        }
    }

    fun disconnected() {
        synchronized(lock) {
            closed.set(true)
            lock.notifyAll()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        gateway.disconnect(address, framing, instanceIndex)
        gateway.close()
    }
}
