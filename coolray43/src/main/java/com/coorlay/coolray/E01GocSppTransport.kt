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
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.min

/**
 * Service-selecting GOC socket transport for a future stock-derived VF12LQJ
 * bridge. The original daemon does not expose this listener or UUID selection,
 * so activation remains disabled.
 */
class E01GocSppTransport private constructor(
    private val context: Context,
    private val socketFactory: () -> E01GocSppSocket,
    private val connectAttempts: Int,
    private val retryDelayMillis: Long,
    private val connectionSettleDelayMillis: Long,
    private val allowedServices: Set<E01RfcommService>,
    private val sleeper: (Long) -> Unit,
) : WirelessBluetoothTransport {
    init {
        require(connectAttempts > 0) { "connectAttempts must be positive" }
        require(retryDelayMillis >= 0) { "retryDelayMillis must not be negative" }
        require(connectionSettleDelayMillis >= 0) { "connection settle delay must not be negative" }
        require(allowedServices.isNotEmpty()) { "At least one RFCOMM service must be allowed" }
    }

    private var closed = false
    private var connected = false

    @SuppressLint("HardwareIds", "MissingPermission")
    override fun localAddress(): String {
        val snapshot = runCatching { OkavangoFactoryBluetooth.read(context) }.getOrNull()
        snapshot?.localAddress?.let { address ->
            val normalized = normalizeAddress(address)
            if (MAC.matches(normalized) && normalized != "00:00:00:00:00:00") return normalized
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
        val factory = runCatching { OkavangoFactoryBluetooth.read(context) }.getOrNull()
        if (factory != null && factory.paired.isNotEmpty()) return factory.paired
        val connected = linkedSetOf<String>()
        factory?.hfpAddress?.let(connected::add)
        factory?.a2dpAddress?.let(connected::add)
        if (connected.isNotEmpty()) return connected.map {
            WirelessBluetoothPeer(it, "iPhone")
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
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        val service = E01GocSppProtocol.service(uuid)
        if (service !in allowedServices) {
            throw IOException("VF12LQJ RFCOMM service $service is disabled for this test")
        }
        val handshake = E01GocSppProtocol.handshake(address, uuid)
        val deadline = System.nanoTime() + timeoutMillis.coerceIn(1, 60_000) * 1_000_000L
        var last: IOException? = null
        for (attempt in 0 until connectAttempts) {
            if (System.nanoTime() >= deadline) throw IOException("E01 GOC SPP connection timed out")
            val socket = socketFactory()
            try {
                socket.connectReserved(E01GocSppProtocol.SOCKET_NAME)
                val transport = E01GocSppStream(socket)
                transport.send(handshake)
                if (connectionSettleDelayMillis > 0) {
                    val remaining = (deadline - System.nanoTime()) / 1_000_000L
                    if (remaining <= 0) throw IOException("E01 GOC connection timed out before SPP settled")
                    sleeper(minOf(connectionSettleDelayMillis, remaining))
                }
                connected = true
                return transport
            } catch (error: IOException) {
                last = error
                try { socket.close() } catch (_: Throwable) {}
                if (!isSocketNotReady(error) || attempt == connectAttempts - 1) {
                    break
                }
                if (attempt < connectAttempts - 1) {
                    try {
                        val remaining = (deadline - System.nanoTime()) / 1_000_000L
                        if (remaining <= 0) throw IOException("E01 GOC SPP connection timed out")
                        sleeper(minOf(retryDelayMillis, remaining))
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted while waiting for GOC SPP socket", interrupted)
                    }
                }
            }
        }
        throw IOException(
            "Could not connect to reserved LocalSocket goc_spp after $connectAttempts attempts",
            last,
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        if (connected) E01GocLifecycle.requestRestore(context)
    }

    companion object {
        const val GOC_SPP_SOCKET = E01GocSppProtocol.SOCKET_NAME
        private const val ACTIVATION_MARKER = "e01-goc-iap2-bootstrap-only"
        private const val ACTIVATION_VALUE = "iap2-bootstrap-only"
        private const val FULL_HANDOVER_MARKER = "e01-goc-iap2-full-handover"
        private const val FULL_HANDOVER_VALUE = "iap2-full-handover"
        private val MAC = Regex("(?i)([0-9A-F]{2}:){5}[0-9A-F]{2}")

        fun bootstrapOnly(context: Context): Boolean =
            activationMarker(context).let { it.isFile && it.readText().trim() == ACTIVATION_VALUE }

        fun fullHandover(context: Context): Boolean =
            fullHandoverMarker(context).let { it.isFile && it.readText().trim() == FULL_HANDOVER_VALUE }

        fun activationRequested(context: Context): Boolean =
            bootstrapOnly(context) || fullHandover(context)

        fun available(context: Context): Boolean =
            E01GocLifecycle.packaged() ||
                (BuildConfig.DEBUG && activationRequested(context))

        fun open(context: Context): WirelessBluetoothTransport {
            val marker = activationMarker(context)
            val fullMarker = fullHandoverMarker(context)
            val selectedMarker = when {
                BuildConfig.DEBUG && marker.isFile &&
                    marker.readText().trim() == ACTIVATION_VALUE -> marker
                BuildConfig.DEBUG && fullMarker.isFile &&
                    fullMarker.readText().trim() == FULL_HANDOVER_VALUE -> fullMarker
                else -> null
            }
            if (selectedMarker == null && !E01GocLifecycle.packaged()) {
                throw IOException("E01 GOC iAP2 bootstrap activation marker is missing")
            }
            if (selectedMarker != null && !selectedMarker.delete()) {
                throw IOException("Could not consume E01 GOC activation marker")
            }
            if (E01GocLifecycle.packaged() && !E01GocLifecycle.socketReady()) {
                E01GocLifecycle.start(context)
            }
            return E01GocSppTransport(
                context = context,
                socketFactory = ::AndroidE01GocSppSocket,
                connectAttempts = 3,
                retryDelayMillis = 250,
                connectionSettleDelayMillis = 5_000,
                allowedServices = setOf(E01RfcommService.IAP2),
                sleeper = Thread::sleep,
            )
        }

        internal fun forTest(
            context: Context,
            socketFactory: () -> E01GocSppSocket,
            connectAttempts: Int = 3,
            retryDelayMillis: Long = 0,
            connectionSettleDelayMillis: Long = 0,
            allowedServices: Set<E01RfcommService> = setOf(
                E01RfcommService.IAP2,
                E01RfcommService.SERIAL_PORT,
            ),
            sleeper: (Long) -> Unit = Thread::sleep,
        ): E01GocSppTransport =
            E01GocSppTransport(
                context,
                socketFactory,
                connectAttempts,
                retryDelayMillis,
                connectionSettleDelayMillis,
                allowedServices,
                sleeper,
            )

        private fun normalizeAddress(value: String?): String =
            value?.trim()?.uppercase(java.util.Locale.US).orEmpty()

        private fun activationMarker(context: Context) =
            java.io.File(context.filesDir, ACTIVATION_MARKER)

        private fun fullHandoverMarker(context: Context) =
            java.io.File(context.filesDir, FULL_HANDOVER_MARKER)

        private fun isSocketNotReady(error: IOException): Boolean {
            var cause: Throwable? = error
            while (cause != null) {
                val message = cause.message.orEmpty()
                if (
                    message.contains("ENOENT", true) ||
                    message.contains("ECONNREFUSED", true) ||
                    message.contains("No such file", true) ||
                    message.contains("Connection refused", true)
                ) {
                    return true
                }
                cause = cause.cause
            }
            return false
        }
    }
}

private class E01GocSppStream(
    private val socket: E01GocSppSocket,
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
                output.flush()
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
            if (timeoutMillis == 0L && input.available() == 0) return null
            socket.setReadTimeout(timeoutMillis.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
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
            if (
                error.message?.contains("Try again", ignoreCase = true) == true ||
                error.message?.contains("EAGAIN", ignoreCase = true) == true
            ) {
                return null
            }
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

internal interface E01GocSppSocket : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream

    fun connectReserved(socketName: String)

    fun setReadTimeout(timeoutMillis: Int)
}

private class AndroidE01GocSppSocket : E01GocSppSocket {
    private val socket = LocalSocket(LocalSocket.SOCKET_STREAM)

    override val inputStream: InputStream
        get() = socket.inputStream

    override val outputStream: OutputStream
        get() = socket.outputStream

    override fun connectReserved(socketName: String) {
        socket.connect(
            LocalSocketAddress(socketName, LocalSocketAddress.Namespace.RESERVED),
        )
    }

    override fun setReadTimeout(timeoutMillis: Int) {
        socket.soTimeout = timeoutMillis
    }

    override fun close() {
        socket.close()
    }
}
