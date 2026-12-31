package com.coorlay.coolray

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class E01GocSppTransportTest {
    @Test fun iap2HandshakeSelectsIap2WithoutReformattingTheMac() {
        assertArrayEquals(
            byteArrayOf(
                1,
                '1'.code.toByte(), '1'.code.toByte(),
                '2'.code.toByte(), '2'.code.toByte(),
                '3'.code.toByte(), '3'.code.toByte(),
                '4'.code.toByte(), '4'.code.toByte(),
                '5'.code.toByte(), '5'.code.toByte(),
                '6'.code.toByte(), '6'.code.toByte(),
            ),
            E01GocSppProtocol.handshake(
                "11:22:33:44:55:66",
                UUID.fromString(E01GocSppProtocol.IAP2_UUID),
            ),
        )
    }

    @Test fun standardSerialPortHandshakeUsesSeparateSelector() {
        val handshake = E01GocSppProtocol.handshake(
            "aabbccddeeff",
            UUID.fromString(E01GocSppProtocol.SERIAL_PORT_UUID),
        )
        assertEquals(2, handshake[0].toInt())
        assertEquals("AABBCCDDEEFF", handshake.copyOfRange(1, handshake.size).toString(Charsets.US_ASCII))
    }

    @Test fun unsupportedUuidAndMalformedAddressAreRejectedBeforeConnecting() {
        val sockets = mutableListOf<FakeSocket>()
        val transport = transport { FakeSocket().also(sockets::add) }
        try {
            transport.connect(
                "11:22:33:44:55:66",
                UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
                100,
            )
            fail("Unsupported UUID should fail")
        } catch (_: IOException) {
        }
        try {
            transport.connect(
                "not-a-mac",
                UUID.fromString(E01GocSppProtocol.IAP2_UUID),
                100,
            )
            fail("Malformed address should fail")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(sockets.isEmpty())
    }

    @Test fun streamWritesHandshakeThenPreservesBinaryApplicationData() {
        val socket = FakeSocket(incoming = byteArrayOf(0, 1, 127, 0x80.toByte(), 0xff.toByte()))
        val transport = transport { socket }
        val stream = transport.connect(
            "11:22:33:44:55:66",
            UUID.fromString(E01GocSppProtocol.IAP2_UUID),
            100,
        )
        val application = byteArrayOf(0, 13, 10, 0xfe.toByte(), 0xff.toByte())
        stream.send(application)

        assertEquals(E01GocSppProtocol.HANDSHAKE_SIZE + application.size, socket.output.size())
        assertArrayEquals(
            application,
            socket.output.toByteArray().copyOfRange(E01GocSppProtocol.HANDSHAKE_SIZE, socket.output.size()),
        )
        assertArrayEquals(
            byteArrayOf(0, 1, 127, 0x80.toByte(), 0xff.toByte()),
            stream.recv(8, 100),
        )
        stream.close()
        assertTrue(socket.closed)
        assertThrowsIOException { stream.send(application) }
    }

    @Test fun unavailableSocketIsRetriedAndEveryAttemptIsClosed() {
        val sockets = mutableListOf<FakeSocket>()
        val transport = transport(connectAttempts = 3) {
            FakeSocket(connectError = IOException("ENOENT goc_spp")).also(sockets::add)
        }
        assertThrowsIOException {
            transport.connect(
                "11:22:33:44:55:66",
                UUID.fromString(E01GocSppProtocol.IAP2_UUID),
                1_000,
            )
        }
        assertEquals(3, sockets.size)
        assertTrue(sockets.all { it.closed })
    }

    @Test fun permanentConnectFailureIsNotRetried() {
        val sockets = mutableListOf<FakeSocket>()
        val transport = transport {
            FakeSocket(connectError = IOException("EACCES")).also(sockets::add)
        }
        assertThrowsIOException {
            transport.connect(
                "11:22:33:44:55:66",
                UUID.fromString(E01GocSppProtocol.IAP2_UUID),
                1_000,
            )
        }
        assertEquals(1, sockets.size)
        assertTrue(sockets.single().closed)
    }

    @Test fun closingTransportCancelsFutureConnections() {
        val transport = transport { FakeSocket() }
        transport.close()
        assertThrowsIOException {
            transport.connect(
                "11:22:33:44:55:66",
                UUID.fromString(E01GocSppProtocol.IAP2_UUID),
                100,
            )
        }
        assertFalse(E01GocSppTransport.available(context()))
    }

    @Test fun zeroTimeoutDoesNotBlockOnAnEmptySocket() {
        val transport = transport { FakeSocket() }
        val stream = transport.connect(
            "11:22:33:44:55:66",
            UUID.fromString(E01GocSppProtocol.IAP2_UUID),
            100,
        )
        assertEquals(null, stream.recv(8, 0))
        stream.close()
    }

    @Test fun eagainWhileRfcommIsBecomingReadyIsTransient() {
        val socket = FakeSocket(
            incomingStream = object : InputStream() {
                override fun read(): Int = throw IOException("Try again")
            },
        )
        val stream = transport { socket }.connect(
            "11:22:33:44:55:66",
            UUID.fromString(E01GocSppProtocol.IAP2_UUID),
            100,
        )

        assertEquals(null, stream.recv(8, 100))
    }

    @Test fun connectionSettleDelayOccursAfterHandshakeAndBeforeApplicationData() {
        val socket = FakeSocket()
        val sleeps = mutableListOf<Long>()
        val transport = E01GocSppTransport.forTest(
            context(),
            { socket },
            connectionSettleDelayMillis = 2_000,
            sleeper = sleeps::add,
        )

        transport.connect(
            "11:22:33:44:55:66",
            UUID.fromString(E01GocSppProtocol.SERIAL_PORT_UUID),
            5_000,
        )

        assertEquals(listOf(2_000L), sleeps)
        assertEquals(E01GocSppProtocol.HANDSHAKE_SIZE, socket.output.size())
    }

    @Test fun hostNativeEndpointAcceptsIap2HandshakeAndEchoesBinaryData() {
        val endpoint = NativeEndpointSocket()
        val transport = transport { endpoint }
        val stream = transport.connect(
            "11:22:33:44:55:66",
            UUID.fromString(E01GocSppProtocol.IAP2_UUID),
            1_000,
        )

        assertEquals(E01RfcommService.IAP2, endpoint.service)
        assertEquals("112233445566", endpoint.address)
        val binary = byteArrayOf(0, 1, 2, 13, 10, 0x80.toByte(), 0xfe.toByte(), 0xff.toByte())
        stream.send(binary)
        assertArrayEquals(binary, stream.recv(binary.size, 1_000))
        stream.close()
        assertTrue(endpoint.closed)
    }

    private fun transport(
        connectAttempts: Int = 3,
        factory: () -> E01GocSppSocket,
    ): E01GocSppTransport =
        E01GocSppTransport.forTest(
            context(),
            factory,
            connectAttempts = connectAttempts,
            retryDelayMillis = 0,
        )

    private fun context(): Context = RuntimeEnvironment.getApplication()

    private fun assertThrowsIOException(block: () -> Unit) {
        try {
            block()
            fail("Expected IOException")
        } catch (_: IOException) {
        }
    }

    private class FakeSocket(
        incoming: ByteArray = ByteArray(0),
        private val connectError: IOException? = null,
        incomingStream: InputStream? = null,
    ) : E01GocSppSocket {
        override val inputStream: InputStream = incomingStream ?: ByteArrayInputStream(incoming)
        override val outputStream: OutputStream = object : ByteArrayOutputStream() {}
        var closed = false
            private set
        val output: ByteArrayOutputStream
            get() = outputStream as ByteArrayOutputStream

        override fun connectReserved(socketName: String) {
            assertEquals(E01GocSppProtocol.SOCKET_NAME, socketName)
            connectError?.let { throw it }
        }

        override fun setReadTimeout(timeoutMillis: Int) {
            assertTrue(timeoutMillis >= 0)
        }

        override fun close() {
            closed = true
        }
    }

    private class NativeEndpointSocket : E01GocSppSocket {
        private val clientInput = PipedInputStream(16 * 1024)
        private val endpointOutput = PipedOutputStream(clientInput)
        private val handshake = ByteArray(E01GocSppProtocol.HANDSHAKE_SIZE)
        private var handshakeBytes = 0
        private var endpointService: E01RfcommService? = null
        private var endpointAddress: String? = null
        var closed = false
            private set

        val service: E01RfcommService?
            get() = endpointService
        val address: String?
            get() = endpointAddress

        override val inputStream: InputStream = clientInput
        override val outputStream: OutputStream = object : OutputStream() {
            override fun write(value: Int) {
                if (handshakeBytes < handshake.size) {
                    handshake[handshakeBytes++] = value.toByte()
                    if (handshakeBytes == handshake.size) {
                        endpointService = when (handshake[0].toInt()) {
                            E01RfcommService.IAP2.selector -> E01RfcommService.IAP2
                            E01RfcommService.SERIAL_PORT.selector -> E01RfcommService.SERIAL_PORT
                            else -> throw IOException("Unknown service selector")
                        }
                        endpointAddress = handshake.copyOfRange(1, handshake.size)
                            .toString(Charsets.US_ASCII)
                    }
                } else {
                    check(endpointService != null)
                    endpointOutput.write(value)
                }
            }

            override fun flush() {
                endpointOutput.flush()
            }
        }

        override fun connectReserved(socketName: String) {
            assertEquals(E01GocSppProtocol.SOCKET_NAME, socketName)
        }

        override fun setReadTimeout(timeoutMillis: Int) {
            assertTrue(timeoutMillis >= 0)
        }

        override fun close() {
            if (closed) return
            closed = true
            endpointOutput.close()
            clientInput.close()
        }
    }
}
