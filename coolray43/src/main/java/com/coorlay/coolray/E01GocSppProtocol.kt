package com.coorlay.coolray

import java.io.IOException
import java.util.Locale
import java.util.UUID

internal enum class E01RfcommService(
    val selector: Int,
) {
    IAP2(1),
    SERIAL_PORT(2),
}

/**
 * Application side of the service-selecting GOC socket contract used by the
 * stock-derived reference integrations. Stock VF12LQJ does not implement this
 * contract; activation remains gated in [E01GocSppTransport].
 */
internal object E01GocSppProtocol {
    const val SOCKET_NAME = "goc_spp"
    const val HANDSHAKE_SIZE = 13
    const val IAP2_UUID = "00000000-deca-fade-deca-deafdecacafe"
    const val SERIAL_PORT_UUID = "00001101-0000-1000-8000-00805f9b34fb"

    private val PLAIN_ADDRESS = Regex("^[0-9A-Fa-f]{12}$")
    private val COLON_ADDRESS = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    fun normalizeAddress(address: String): String {
        val value = address.trim()
        require(PLAIN_ADDRESS.matches(value) || COLON_ADDRESS.matches(value)) {
            "Bluetooth address must contain exactly 12 hexadecimal digits"
        }
        return value.replace(":", "").uppercase(Locale.US)
    }

    fun service(uuid: UUID): E01RfcommService = when (uuid.toString().lowercase(Locale.US)) {
        IAP2_UUID -> E01RfcommService.IAP2
        SERIAL_PORT_UUID -> E01RfcommService.SERIAL_PORT
        else -> throw IOException("Unsupported VF12LQJ RFCOMM service UUID: $uuid")
    }

    fun handshake(address: String, uuid: UUID): ByteArray {
        val normalized = normalizeAddress(address)
        return ByteArray(HANDSHAKE_SIZE).also { bytes ->
            bytes[0] = service(uuid).selector.toByte()
            normalized.toByteArray(Charsets.US_ASCII).copyInto(bytes, 1)
        }
    }
}
