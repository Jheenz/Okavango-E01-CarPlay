package com.coorlay.coolray

import com.coorlay.AirPlayPersistence
import com.coorlay.transport.LockdownPairRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.ConscryptMode
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class AirPlayPersistenceTest {
    @Test fun lockdownRecordsRemainIndependentByDeviceFingerprint() {
        val context = RuntimeEnvironment.getApplication()
        val first = record(1)
        val second = record(2)
        val firstId = fingerprint(first)
        val secondId = fingerprint(second)

        AirPlayPersistence.saveLockdownRecord(context, firstId, first)
        AirPlayPersistence.saveLockdownRecord(context, secondId, second)

        assertEquals(first.hostId, AirPlayPersistence.loadLockdownRecord(context, firstId)?.hostId)
        assertEquals(second.hostId, AirPlayPersistence.loadLockdownRecord(context, secondId)?.hostId)

        AirPlayPersistence.clearLockdownRecord(context, firstId)
        assertEquals(null, AirPlayPersistence.loadLockdownRecord(context, firstId))
        assertNotNull(AirPlayPersistence.loadLockdownRecord(context, secondId))
    }

    private fun record(id: Int) = LockdownPairRecord.restore(
        hostId = "host-$id",
        systemBuid = "system-$id",
        wifiMacAddress = "02:00:00:00:00:0$id",
        devicePublicKeyPem = byteArrayOf(id.toByte()),
        deviceCertificatePem = byteArrayOf((id + 10).toByte()),
        hostPrivateKeyPem = byteArrayOf((id + 20).toByte()),
        hostCertificatePem = byteArrayOf((id + 30).toByte()),
        rootPrivateKeyPem = byteArrayOf((id + 40).toByte()),
        rootCertificatePem = byteArrayOf((id + 50).toByte()),
    )

    private fun fingerprint(record: LockdownPairRecord) =
        MessageDigest.getInstance("SHA-256")
            .digest(record.devicePublicKeyPem)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
}
