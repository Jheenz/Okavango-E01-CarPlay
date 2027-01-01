package com.coorlay.coolray

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import android.bluetooth.BluetoothAdapter

class E01PhoneSelectionTest {
    private val dock = PairedPhone("60:83:73:2F:DF:03", "Dock’s iPhone")
    private val other = PairedPhone("11:22:33:44:55:66", "Other iPhone")
    private val audio = PairedPhone("AA:BB:CC:DD:EE:FF", "Car Audio")

    @Test fun connectedIphoneWinsOverOlderPreference() {
        assertEquals(
            dock,
            selectAutomaticWirelessPhone(
                listOf(dock, other),
                setOf(dock.address),
                preferredAddress = other.address,
                chosenAddress = other.address,
            ),
        )
    }

    @Test fun factoryAudioOnlyNeverBecomesAutomaticTarget() {
        assertNull(
            selectAutomaticWirelessPhone(
                listOf(audio, dock),
                setOf(audio.address),
                preferredAddress = dock.address,
                chosenAddress = null,
            ),
        )
    }

    @Test fun multipleAmbiguousIphonesRequireUserChoice() {
        assertNull(
            selectAutomaticWirelessPhone(
                listOf(dock, other),
                emptySet(),
                preferredAddress = null,
                chosenAddress = null,
            ),
        )
    }

    @Test fun pairedIphoneIsNotSelectedUntilFactoryBluetoothConnects() {
        assertNull(
            selectAutomaticWirelessPhone(
                listOf(audio, dock),
                emptySet(),
                preferredAddress = null,
                chosenAddress = null,
            ),
        )
    }

    @Test fun invalidExplicitFactoryAudioChoiceIsIgnored() {
        assertNull(
            selectAutomaticWirelessPhone(
                listOf(audio, other, dock),
                emptySet(),
                preferredAddress = null,
                chosenAddress = audio.address,
            ),
        )
    }

    @Test fun pairedIphoneIsInsufficientForWirelessStart() {
        assertNull(
            selectAutomaticWirelessPhone(
                listOf(dock),
                emptySet(),
                preferredAddress = dock.address,
                chosenAddress = dock.address,
            ),
        )
        assertEquals(
            false,
            hasConnectedCompatibleIphone(
                BluetoothSnapshot(
                    BluetoothAdapter.STATE_ON,
                    phones = listOf(dock),
                    connected = emptySet(),
                ),
            ),
        )
    }

    @Test fun connectedFactoryIphoneAllowsWirelessStart() {
        assertEquals(
            true,
            hasConnectedCompatibleIphone(
                BluetoothSnapshot(
                    BluetoothAdapter.STATE_ON,
                    phones = listOf(dock),
                    connected = setOf(dock.address),
                ),
            ),
        )
    }

    @Test fun renamedPhoneUsesLiveFactoryHfpEvidence() {
        val renamed = PairedPhone("66:77:88:99:AA:BB", "Dock Personal")
        assertEquals(
            true,
            hasConnectedCompatibleIphone(
                BluetoothSnapshot(
                    BluetoothAdapter.STATE_ON,
                    phones = listOf(renamed),
                    connected = setOf(renamed.address),
                    hfpConnected = setOf(renamed.address),
                ),
            ),
        )
    }

    @Test fun renamedHfpPhoneCanBypassNameClassifier() {
        val renamed = PairedPhone("66:77:88:99:AA:BB", "Dock Personal")
        assertEquals(
            renamed,
            selectConnectedFactoryPhone(
                BluetoothSnapshot(
                    BluetoothAdapter.STATE_ON,
                    phones = listOf(renamed),
                    connected = setOf(renamed.address),
                    hfpConnected = setOf(renamed.address),
                ),
                preferredAddress = null,
                chosenAddress = null,
            ),
        )
    }

    @Test fun audioOnlyDeviceIsNotTreatAsPhone() {
        val audio = PairedPhone("66:77:88:99:AA:BC", "Car Audio")
        assertEquals(
            false,
            hasConnectedCompatibleIphone(
                BluetoothSnapshot(
                    BluetoothAdapter.STATE_ON,
                    phones = listOf(audio),
                    connected = setOf(audio.address),
                ),
            ),
        )
    }
}
