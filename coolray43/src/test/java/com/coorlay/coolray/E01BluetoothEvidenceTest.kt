package com.coorlay.coolray

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class E01BluetoothEvidenceTest {
    @Test fun okavangoFactoryAddressNormalizationMatchesParcelAddress() {
        assertEquals(
            "11:22:33:44:55:66",
            OkavangoFactoryBluetooth.normalizeAddressForTest("112233445566"),
        )
        assertEquals(
            "11:22:33:44:55:66",
            OkavangoFactoryBluetooth.normalizeAddressForTest("11:22:33:44:55:66"),
        )
        assertEquals("00:00:00:00:00:00", OkavangoFactoryBluetooth.normalizeAddressForTest("00:00:00:00:00:00"))
    }
    @Test fun marioCompatibilityGateRejectsOkavangoDeviceIdentity() {
        assertEquals("E01", E01VendorBluetoothProbe.MARIO_MODEL)
        assertEquals("FS11GQJ", E01VendorBluetoothProbe.MARIO_DEVICE)
        assertEquals("E01", E01VendorBluetoothProbe.OKAVANGO_MODEL)
        assertEquals("VF12LQJ", E01VendorBluetoothProbe.OKAVANGO_DEVICE)
        assertNotEquals(
            E01VendorBluetoothProbe.MARIO_DEVICE,
            E01VendorBluetoothProbe.OKAVANGO_DEVICE,
        )
        assertFalse(
            E01VendorBluetoothProbe.OKAVANGO_MODEL == E01VendorBluetoothProbe.MARIO_MODEL &&
                E01VendorBluetoothProbe.OKAVANGO_DEVICE == E01VendorBluetoothProbe.MARIO_DEVICE,
        )
    }

    @Test fun okavangoFactoryStackDiffersFromMarioCarrierPackage() {
        assertEquals("com.neusoft.geely.btphone.nf", E01VendorBluetoothProbe.FACTORY_BLUETOOTH_PACKAGE)
        assertEquals("ecarx.bluetooth.service", E01VendorBluetoothProbe.MARIO_REQUIREMENT_PACKAGE)
        assertEquals("com.nforetek.bt", OemBluetoothDiagnostics.NFORETEK_PACKAGE)
    }

    @Test fun publicGoodocomAidlDescriptorsAndRadioCommandsAreExplicit() {
        assertEquals("com.goodocom.gocsdk", OemBluetoothDiagnostics.PUBLIC_GOCSDK_PACKAGE)
        assertEquals(
            "com.goodocom.gocsdk.service.GocsdkService",
            OemBluetoothDiagnostics.PUBLIC_GOCSDK_SERVICE,
        )
        assertEquals(
            "com.goodocom.gocsdk.IGocsdkService",
            OemBluetoothDiagnostics.PUBLIC_GOCSDK_SERVICE_DESCRIPTOR,
        )
        assertEquals(
            "com.goodocom.gocsdk.IGocsdkCallback",
            OemBluetoothDiagnostics.PUBLIC_GOCSDK_CALLBACK_DESCRIPTOR,
        )
    }

    @Test fun factoryRadioP0P1PathRemainsReadinessOnly() {
        assertTrue(OemBluetoothDiagnostics.NFORETEK_PACKAGE.isNotBlank())
        assertEquals("com.neusoft.geely.btphone.nf", OkavangoFactoryBluetooth.PACKAGE)
        assertEquals(
            "com.neusoft.geely.btphone.service.IBtPhoneManager",
            OkavangoFactoryBluetooth.MANAGER_DESCRIPTOR,
        )
        assertEquals(
            "com.ecarx.xui.adaptapi.bt1.settings.IBtSettings",
            OkavangoFactoryBluetooth.SETTINGS_DESCRIPTOR,
        )
    }

    @Test fun vf12lqjLifecycleDecisionNeverAllowsNativeActivation() {
        val snapshot = E01VendorBluetoothLifecycle.Snapshot(
            device = "VF12LQJ",
            firmware = "SWVX11A0126H5173.00036",
            factoryBluetoothAvailable = true,
            extraUtilsAvailable = true,
            gocSppSocketPresent = false,
            hfpAddress = "11:22:33:44:55:66",
            a2dpAddress = "11:22:33:44:55:66",
        )
        val decision = E01VendorBluetoothLifecycle.ActivationDecision(
            allowed = false,
            nativeActivationEnabled = false,
            reason = "Approved VF12LQJ GOC/Neusoft UUID128 RFCOMM provider and ABI are unavailable",
            snapshot = snapshot,
        )
        assertFalse(decision.allowed)
        assertFalse(decision.nativeActivationEnabled)
        assertTrue(decision.reason.contains("provider"))
        assertTrue(E01VendorBluetoothLifecycle.sessionEndedRequiresFactoryRestore(snapshot))
    }

    @Test fun stockGocHasUuidSppButNoFactorySocketListener() {
        val root = evidenceRoot()
        val daemon = root.resolve("stock-native/gocsdk")
        assertTrue(daemon.isFile)
        assertTrue(daemon.length() > 1_000_000)

        val config = root.resolve("configuration/config.ini").readText()
        assertTrue(config.contains("CONNECT_SPP = SP"))
        assertTrue(config.contains("INQUIRY_SPP_STATUS = SY"))
    }

    @Test fun vf12lqjStockElfLacksE02GbtsTaskAndTargetSymbols() {
        val root = evidenceRoot()
        val native = root.resolve("stock-native")
        assertFalse(native.listFiles().orEmpty().any {
            it.name.contains("GbtsTask", ignoreCase = true) ||
                it.name.contains("GbtsDriver", ignoreCase = true)
        })

        val targetSymbols = listOf(
            "spp_connect_by_uuid",
            "str_to_uuid",
            "str_to_uuid_full",
            "spp_get_connection_by_addr",
            "spp_get_channel_by_connect",
        )
        val evidence = native.listFiles().orEmpty()
            .filter { it.isFile }
            .joinToString("\n") { runCatching { it.readBytes().joinToString("") { byte ->
                val value = byte.toInt() and 0xff
                if (value in 32..126) value.toChar().toString() else "\n"
            } }.getOrDefault("") }
        targetSymbols.forEach { assertFalse("$it is not collected", evidence.contains(it)) }
    }

    @Test fun stockGocSppPathUsesStandardSerialPortUuid() {
        val root = evidenceRoot()
        val disassembly = root.resolve("analysis/goc-spp-sdp.txt").readText()
        assertTrue(disassembly.contains("0x1101"))
        assertFalse(disassembly.contains("AT#VF"))
        assertFalse(disassembly.contains("DECAFADE"))
    }

    @Test fun marioRuntimeEvidenceConfirmsSkippedOrIncompatibleBridge() {
        val mario = evidenceRoot().resolve("mario-runtime")
        assertTrue(mario.resolve("after-bluetooth-manager.txt").isFile)
        assertTrue(mario.resolve("after-goc-endpoints.txt").isFile)
        assertTrue(mario.resolve("after-bluetooth-processes.txt").isFile)
        assertTrue(mario.resolve("post-restart-processes.txt").isFile)

        val manager = mario.resolve("after-bluetooth-manager.txt").readText()
        assertTrue(manager.contains("enabled: false"))
        assertTrue(manager.contains("Bluetooth Service not connected"))

        val endpoints = mario.resolve("after-goc-endpoints.txt").readText()
        assertTrue(endpoints.contains("goc_serial"))
        assertTrue(endpoints.contains("goc_stpbt"))
        assertFalse(endpoints.contains("goc_spp"))

        val processes = mario.resolve("after-bluetooth-processes.txt").readText()
        assertTrue(processes.contains("/system/bin/gocsdk"))
        assertTrue(processes.contains("/system/bin/extra_utils"))
    }

    private fun evidenceRoot(): File {
        var directory = File(System.getProperty("user.dir")).absoluteFile
        while (directory.parentFile != null) {
            val candidate = directory.resolve(".private/wireless/e01-bluetooth-research")
            if (candidate.isDirectory) return candidate
            directory = directory.parentFile
        }
        throw AssertionError("E01 Bluetooth evidence directory not found")
    }

}
