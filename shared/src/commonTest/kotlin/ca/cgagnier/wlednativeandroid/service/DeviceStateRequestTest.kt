package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceStateRequestTest {
    private val paired = Device(macAddress = "AABBCCDDEEFF", address = ADDRESS, bleId = "9C:13:9E:BA:75:02")
    private val light = State(isOn = true, brightness = 9)
    private val dark = State(isOn = false, brightness = 9)
    private val turnOff = JsonPost(isOn = false, verbose = true)
    private val refresh = JsonPost(verbose = true)
    private val used = mutableListOf<String>()

    /** @param wifi The answer over Wi-Fi, after [wifiTime] ms. */
    private fun request(
        wifi: State? = null,
        wifiTime: Long = WIFI_TIMEOUT,
        broadcast: BleBroadcast? = null,
        ble: State? = null,
        preference: ConnectionPreference = ConnectionPreference.PreferWifi,
    ) = DeviceStateRequest(
        sendOverWifi = { _, _ ->
            delay(wifiTime)
            wifi
        },
        readBroadcast = {
            used += "broadcast"
            delay(BROADCAST_TIME)
            broadcast
        },
        sendOverBle = { _, _ ->
            used += "connection"
            delay(BLE_TIME)
            ble
        },
        connectionPreference = { preference },
    )

    @Test
    fun aQuickAnswerOverWifiNeedsNoBle() = runTest {
        val reached = request(wifi = dark, wifiTime = 100).send(paired, ADDRESS, turnOff)

        assertEquals(dark, reached?.state)
        assertNull(reached?.bleRssi)
        assertTrue(used.isEmpty())
    }

    @Test
    fun withBluetoothOnlyWifiIsNotUsed() = runTest {
        val preference = ConnectionPreference.BluetoothOnly
        val reached = request(wifi = light, wifiTime = 0, ble = dark, preference = preference)
            .send(paired, ADDRESS, turnOff)

        assertEquals(dark, reached?.state)
    }

    @Test
    fun withBluetoothOnlyWifiIsNotUsedWhenBleFails() = runTest {
        val reached = request(wifi = dark, wifiTime = 0, preference = ConnectionPreference.BluetoothOnly)
            .send(paired, ADDRESS, turnOff)

        assertNull(reached)
    }

    @Test
    fun withBlePreferredWifiIsUsedWhenBleFails() = runTest {
        val preference = ConnectionPreference.PreferBluetooth

        val overBle = request(wifi = light, wifiTime = 0, ble = dark, preference = preference)
        assertEquals(dark, overBle.send(paired, ADDRESS, turnOff)?.state)
        val overWifi = request(wifi = light, wifiTime = 0, preference = preference)
        assertEquals(light, overWifi.send(paired, ADDRESS, turnOff)?.state)
    }

    @Test
    fun withBluetoothOnlyAnUnpairedDeviceUsesWifi() = runTest {
        val preference = ConnectionPreference.BluetoothOnly
        val reached = request(wifi = dark, wifiTime = 100, preference = preference)
            .send(paired.copy(bleId = null), ADDRESS, turnOff)

        assertEquals(dark, reached?.state)
    }

    @Test
    fun withoutWifiTheBroadcastShowsTheState() = runTest {
        val reached = request(broadcast = BleBroadcast.of(light, RSSI)).send(paired, ADDRESS, refresh)

        assertEquals(true, reached?.state?.isOn)
        assertEquals(RSSI, reached?.bleRssi)
        assertEquals(listOf("broadcast"), used)
        assertTrue(currentTime < WIFI_TIMEOUT) // Doesn't wait for Wi-Fi to fail
    }

    @Test
    fun withoutWifiAChangeGoesOverBle() = runTest {
        val reached = request(broadcast = BleBroadcast.of(light, RSSI), ble = dark).send(paired, ADDRESS, turnOff)

        assertEquals(dark, reached?.state)
        assertEquals(RSSI, reached?.bleRssi)
        assertEquals(true, reached?.isApplied)
    }

    @Test
    fun aFailedChangeShowsTheRealState() = runTest {
        val reached = request(broadcast = BleBroadcast.of(light, RSSI)).send(paired, ADDRESS, turnOff)

        assertEquals(true, reached?.state?.isOn)
        assertEquals(false, reached?.isApplied)
    }

    @Test
    fun aLateAnswerOverWifiCountsWhenTheChangeFailsOverBle() = runTest {
        val reached = request(wifi = dark, wifiTime = 4_900, broadcast = BleBroadcast.of(light, RSSI))
            .send(paired, ADDRESS, turnOff)

        assertEquals(dark, reached?.state)
        assertEquals(true, reached?.isApplied)
    }

    @Test
    fun aDeviceThatIsntPairedIsReachedOverWifiOnly() = runTest {
        assertNull(request(ble = dark).send(paired.copy(bleId = null), ADDRESS, turnOff))
        assertTrue(used.isEmpty())
    }

    @Test
    fun aBoardOutOfRangeGivesNothing() = runTest {
        assertNull(request().send(paired, ADDRESS, turnOff))
    }

    @Test
    fun aBoardWithoutAnAddressIsReachedOverBle() = runTest {
        assertEquals(dark, request(wifi = light, wifiTime = 0, ble = dark).send(paired, "", turnOff)?.state)
    }

    private companion object {
        const val ADDRESS = "192.168.1.50"
        const val RSSI = -60
        const val WIFI_TIMEOUT = 5_000L
        const val BROADCAST_TIME = 500L
        const val BLE_TIME = 2_000L
    }
}
