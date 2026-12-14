package ca.cgagnier.wlednativeandroid.service.ble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BleBroadcastTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun theMacAddressFollowsTheState() {
        val data = bytes(0x01, 200, 1, 2, 3, 0x9C, 0x13, 0x9E, 0xBA, 0x75, 0x00)
        assertEquals("9c139eba7500", BleBroadcast.parseMacAddress(data))
        assertEquals(listOf(1, 2, 3), BleBroadcast.parse(data, rssi = -60)?.color)
    }

    @Test
    fun theStateIsRead() {
        assertEquals(
            BleBroadcast(isOn = true, isBusy = false, brightness = 200, color = listOf(255, 160, 0), rssi = -60),
            BleBroadcast.parse(bytes(0x01, 200, 255, 160, 0), rssi = -60),
        )
    }

    @Test
    fun aConnectedPhoneIsRead() {
        assertEquals(true, BleBroadcast.parse(bytes(0x02, 200, 255, 160, 0), rssi = -60)?.isBusy)
    }

    @Test
    fun theBoardsWifiIsRead() {
        assertEquals(true, BleBroadcast.parse(bytes(0x05, 200, 255, 160, 0), rssi = -60)?.hasWifi)
        assertEquals(false, BleBroadcast.parse(bytes(0x03, 200, 255, 160, 0), rssi = -60)?.hasWifi)
    }

    @Test
    fun laterFirmwareMaySendMore() {
        assertEquals(listOf(1, 2, 3), BleBroadcast.parse(bytes(0x01, 200, 1, 2, 3, 4, 5), rssi = -60)?.color)
    }

    @Test
    fun firmwareWithoutBroadcastHasNone() {
        assertNull(BleBroadcast.parse(null, rssi = -60))
        assertNull(BleBroadcast.parseMacAddress(null))
        assertNull(BleBroadcast.parseMacAddress(bytes(0x01, 200, 1, 2, 3)))
        assertNull(BleBroadcast.parse(bytes(0x01), rssi = -60))
    }
}
