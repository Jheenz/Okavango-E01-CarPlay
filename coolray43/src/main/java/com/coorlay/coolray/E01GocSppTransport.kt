package com.coorlay.coolray

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.Settings
import android.annotation.SuppressLint
import com.coorlay.transport.BlockingDuplexByteStream
import com.coorlay.transport.WirelessBluetoothPeer
import com.coorlay.transport.WirelessBluetoothTransport
import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.min

/** Public Mario E01 GOC socket contract. Disabled until a compatible goc_spp bridge is verified. */
class E01GocSppTransport private constructor(
    private val context: Context,
) : WirelessBluetoothTransport {
    private var closed = false

    @SuppressLint("HardwareIds", "MissingPermission")
    override fun localAddress(): String {
        if (OkavangoFactoryBluetooth.isAvailable(context)) {
            val snapshot = runCatching { OkavangoFactoryBluetooth.read(context) }.getOrNull()
            snapshot?.localAddress?.let { address ->
                val normalized = normalizeAddress(address)
                if (MAC.matches(normalized) && normalized != "00:00:00:00:00:00") return normalized
            }
        }
        val settingsAddress = Settings.Secure.getString(
            context.contentResolver,
            "bluetooth_address",
        )
        val address = normalizeAddress(settingsAddress)
        if (MAC.matches(address) && address != "00:00:00:00:00:00") return address
        val adapterAddress = normalizeAddress(runCatching { BluetoothAdapter.getDefaultAdapter()?.address }.getOrNull())
        if (MAC.matches(adapterAddress) && adapterAddress != "00:00:00:00:00:00") return adapterAddress
        throw IOException("E01 GOC local Bluetooth address unavailable")
    }

    @SuppressLint("MissingPermission")
    override fun pairedDevices(): List<WirelessBluetoothPeer> {
        if (OkavangoFactoryBluetooth.isAvailable(context)) {
            val factory = runCatching { OkavangoFactoryBluetooth.read(context) }.getOrNull()
            if (factory != null && factory.paired.isNotEmpty()) return factory.paired
            val connected = linkedSetOf<String>()
            factory?.hfpAddress?.let(connected::add)
            factory?.a2dpAddress?.let(connected::add)
            if (connected.isNotEmpty()) return connected.map {
                WirelessBluetoothPeer(it, "iPhone")
            }
        }
        val peers = linkedMapOf<String, WirelessBluetoothPeer>()
        val adapterPeers = runCatching {
            BluetoothAdapter.getDefaultAdapter()?.bondedDevices.orEmpty().map {
                WirelessBluetoothPeer(normalizeAddress(it.address), it.name ?: "Bluetooth device")
            }
        }.getOrDefault(emptyList())
        adapterPeers.forEach { peer ->
            if (MAC.matches(peer.address)) peers[peer.address] = peer
        }
        return peers.values.toList()
    }

    override fun connect(address: String, uuid: UUID, timeoutMillis: Long): BlockingDuplexByteStream {
        if (closed) throw IOException("E01 GOC SPP transport is closed")
        val compact = normalizeAddress(address).replace(":", "")
        require(compact.matches(Regex("^[0-9A-Fa-f]{12}$"))) {
            "Bluetooth address must contain exactly 12 hexadecimal digits"
        }
        val deadline = System.nanoTime() + timeoutMillis.coerceIn(1, 60_000) * 1_000_000L
        var last: Throwable? = null
        repeat(3) { attempt ->
            if (System.nanoTime() >= deadline) throw IOException("E01 GOC SPP connection timed out")
            val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
            try {
                socket.connect(LocalSocketAddress(GOC_SPP_SOCKET, LocalSocketAddress.Namespace.RESERVED))
                val transport = E01GocSppStream(socket)
                transport.send(compact.uppercase(java.util.Locale.US).toByteArray(Charsets.US_ASCII))
                return transport
            } catch (error: Throwable) {
                last = error
                try { socket.close() } catch (_: Throwable) {}
                if (attempt < 2) {
                    try {
                        val remaining = (deadline - System.nanoTime()) / 1_000_000L
                        if (remaining <= 0) throw IOException("E01 GOC SPP connection timed out")
                        Thread.sleep(minOf(200, remaining))
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted while waiting for GOC SPP socket", interrupted)
                    }
                }
            }
        }
        throw IOException("Could not connect to reserved LocalSocket goc_spp after 3 attempts", last)
    }

    override fun close() {
        closed = true
    }

    companion object {
        const val GOC_SPP_SOCKET = "goc_spp"
        const val IAP2_UUID_HEX = "00000000DECAFADEDECADEAFDECACAFE"
        private val MAC = Regex("(?i)([0-9A-F]{2}:){5}[0-9A-F]{2}")

        fun available(context: Context): Boolean = false

        fun open(context: Context): WirelessBluetoothTransport =
            throw IOException("E01 GOC SPP activation is disabled until a compatible payload is approved")

        /** Public licensed VF wire format; read-only formatting helper, never writes or activates anything. */
        internal fun connectCommand(address: String): ByteArray =
            "AT#VF${normalizeAddress(address).replace(":", "")}$IAP2_UUID_HEX\r\n"
                .toByteArray(Charsets.US_ASCII)

        internal fun socketHello(address: String): ByteArray =
            normalizeAddress(address).replace(":", "").toByteArray(Charsets.US_ASCII)

        private fun normalizeAddress(value: String?): String =
            value?.trim()?.uppercase(java.util.Locale.US).orEmpty()
    }
}

private class E01GocSppStream(
    private val socket: LocalSocket,
) : BlockingDuplexByteStream {
    private val input = socket.inputStream
    private val output = socket.outputStream
    private val lock = Any()
    private val sendLock = Any()
    private var closed = false
    private val pending = ArrayDeque<ByteArray>()
    private var failure: IOException? = null

    override fun send(data: ByteArray) {
        synchronized(sendLock) {
            synchronized(lock) {
                failure?.let { throw it }
                if (closed) throw IOException("E01 GOC SPP transport is closed")
            }
            try {
                output.write(data)
            } catch (error: IOException) {
                synchronized(lock) { failure = error }
                try { socket.close() } catch (_: Throwable) {}
                throw error
            }
        }
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        synchronized(lock) {
            while (pending.isNotEmpty()) {
                val chunk = pending.removeFirst()
                if (chunk.size <= maxBytes) return chunk
                pending.addFirst(chunk.copyOfRange(maxBytes, chunk.size))
                return chunk.copyOf(maxBytes)
            }
            failure?.let { throw it }
            if (closed) return EMPTY
        }
        try {
            socket.soTimeout = timeoutMillis.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            val size = min(maxBytes, 16 * 1024)
            val buffer = ByteArray(size)
            val count = input.read(buffer)
            if (count < 0) return EMPTY
            if (count == 0) return null
            val result = if (count == buffer.size) buffer else buffer.copyOf(count)
            return synchronized(lock) {
                if (closed) return EMPTY
                if (result.size <= maxBytes) result else {
                    pending.addLast(result.copyOfRange(maxBytes, result.size))
                    result.copyOf(maxBytes)
                }
            }
        } catch (_: java.net.SocketTimeoutException) {
            return null
        } catch (error: InterruptedIOException) {
            Thread.currentThread().interrupt()
            return null
        } catch (error: IOException) {
            synchronized(lock) { failure = error }
            throw error
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        socket.close()
    }

    companion object {
        private val EMPTY = ByteArray(0)
    }
}
