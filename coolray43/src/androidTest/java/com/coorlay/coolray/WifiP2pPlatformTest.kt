package com.coorlay.coolray

import android.content.Context
import android.net.wifi.WifiManager
import android.test.AndroidTestCase
import com.coorlay.network.WifiP2pGroupManager

class WifiP2pPlatformTest : AndroidTestCase() {
    fun testExtraUtilsHarmlessShellAccess() {
        val result = E01VendorBluetoothProbe.testHarmlessShellAccess()
        assertTrue("ExtraUtilsService must be available", result.available)
        assertTrue("Harmless shell transaction must succeed: ${result.output}", result.success)
    }

    fun testIndependentP2pGroupCreationAndRadioRestore() {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val feature = context.packageManager.hasSystemFeature("android.hardware.wifi.direct")
        assertTrue("E01 P2P feature is required", feature)
        val manager = WifiP2pGroupManager(context)
        try {
            val group = manager.start(20_000)
            assertTrue(group.ssid.isNotBlank())
            assertFalse(group.interfaceName.isNullOrBlank())
        } finally {
            manager.close()
        }
        assertTrue(wifi.isWifiEnabled)
    }
}