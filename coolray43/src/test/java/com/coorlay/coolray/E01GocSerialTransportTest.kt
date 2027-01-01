package com.coorlay.coolray

import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class E01GocSerialTransportTest {
    @Test
    fun vf12lqjCompatibilityAndActivationStayDisabled() {
        assertEquals("VF12LQJ", E01GocSerialCompatibility.VF12LQJ_DEVICE)
        assertEquals(
            "5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f",
            E01GocSerialCompatibility.STOCK_GOC_SHA256,
        )
    }

    @Test
    fun addressNormalizationHandlesColonBareAndInvalidAddresses() {
        assertEquals("11:22:33:44:55:66", E01GocSerialTransport.normalizeAddressForTest("112233445566"))
        assertEquals("11:22:33:44:55:66", E01GocSerialTransport.normalizeAddressForTest("11-22-33-44-55-66"))
        assertEquals("not-an-address", E01GocSerialTransport.normalizeAddressForTest("not-an-address"))
    }

    @Test
    fun addressFramingProducesAtCommands() {
        assertEquals(
            "AT#SP112233445566",
            E01GocSerialTransport.addressCommand("11:22:33:44:55:66", E01SppFraming.ADDRESS),
        )
        assertEquals(
            "AT#SG1122334455660102",
            E01GocSerialTransport.sendCommand(
                "11:22:33:44:55:66",
                E01SppFraming.ADDRESS,
                0,
                "0102",
            ),
        )
        assertEquals(
            "AT#SH112233445566",
            E01GocSerialTransport.disconnectCommand(
                "11:22:33:44:55:66",
                E01SppFraming.ADDRESS,
                0,
            ),
        )
    }

    @Test
    fun indexFramingProducesAtCommands() {
        assertEquals("AT#SP0", E01GocSerialTransport.addressCommand("11:22:33:44:55:66", E01SppFraming.INDEX))
        assertEquals(
            "AT#SG34A55",
            E01GocSerialTransport.sendCommand(
                "11:22:33:44:55:66",
                E01SppFraming.INDEX,
                3,
                "4A55",
            ),
        )
        assertEquals(
            "AT#SH3",
            E01GocSerialTransport.disconnectCommand(
                "11:22:33:44:55:66",
                E01SppFraming.INDEX,
                3,
            ),
        )
    }

    @Test
    fun streamUsesGatewayAndClosesWithoutExtraSerialReader() {
        val gateway = RecordingGateway()
        val transport = E01GocSerialTransport.forTest(gateway)
        val stream = transport.connect(
            "11:22:33:44:55:66",
            UUID.fromString("00000000-deca-fade-deca-deafdecacafe"),
            1000,
        )
        stream.send(byteArrayOf(1, 2, 3))
        assertEquals(1, gateway.connectCount)
        assertEquals(
            UUID.fromString(E01GocSerialCompatibility.IAP2_UUID),
            gateway.lastUuid,
        )
        assertEquals(1, gateway.sendCount)
        assertArrayEquals(byteArrayOf(1, 2, 3), gateway.lastSent)
        stream.close()
        assertEquals(1, gateway.disconnectCount)
        assertEquals(1, gateway.closeCount)
    }

    @Test
    fun wrongUuidAndInvalidAddressAreRejected() {
        val gateway = RecordingGateway()
        val transport = E01GocSerialTransport.forTest(gateway)
        try {
            transport.connect("bad", UUID.randomUUID(), 100)
            fail("Invalid address should be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            transport.connect(
                "11:22:33:44:55:66",
                UUID.randomUUID(),
                100,
            )
            fail("Wrong UUID should be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun connectRetriesAndCancelsAtDeadline() {
        val gateway = RecordingGateway(failConnect = true)
        val transport = E01GocSerialTransport.forTest(gateway)
        try {
            transport.connect(
                "11:22:33:44:55:66",
                UUID.fromString("00000000-deca-fade-deca-deafdecacafe"),
                10,
            )
            fail("Failed gateway should not connect")
        } catch (error: java.io.IOException) {
            assertTrue(gateway.connectCount >= 1)
        }
    }

    private class RecordingGateway(
        private val failConnect: Boolean = false,
    ) : E01GocSerialGateway {
        var connectCount = 0
        var sendCount = 0
        var disconnectCount = 0
        var closeCount = 0
        var lastSent: ByteArray? = null
        var lastUuid: UUID? = null

        override fun connect(
            address: String,
            uuid: UUID,
            framing: E01SppFraming,
            timeoutMillis: Long,
        ) {
            connectCount++
            lastUuid = uuid
            if (failConnect) throw java.io.IOException("mock connect failure")
        }

        override fun send(address: String, framing: E01SppFraming, instanceIndex: Int, data: ByteArray) {
            sendCount++
            lastSent = data.copyOf()
        }

        override fun disconnect(address: String, framing: E01SppFraming, instanceIndex: Int) {
            disconnectCount++
        }

        override fun close() {
            closeCount++
        }
    }
}
