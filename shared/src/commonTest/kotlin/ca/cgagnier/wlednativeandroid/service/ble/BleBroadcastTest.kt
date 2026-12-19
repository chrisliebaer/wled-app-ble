package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.wledapi.Segment
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BleBroadcastTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun theMacAddressFollowsTheState() {
        val data = bytes(0x01, 200, 1, 2, 3, 0, 0, 0, 0x9C, 0x13, 0x9E, 0xBA, 0x75, 0x00)
        assertEquals("9c139eba7500", BleBroadcast.parseMacAddress(data))
        assertEquals(listOf(1, 2, 3), BleBroadcast.parse(data, rssi = -60)?.color)
    }

    @Test
    fun theStateIsRead() {
        assertEquals(
            BleBroadcast(
                isOn = true,
                isBusy = false,
                brightness = 200,
                color = listOf(255, 160, 0),
                rssi = -60,
                effect = 66,
                preset = 250,
                palette = 72,
            ),
            BleBroadcast.parse(bytes(0x01, 200, 255, 160, 0, 66, 250, 72), rssi = -60),
        )
    }

    @Test
    fun aConnectedPhoneIsRead() {
        assertEquals(true, BleBroadcast.parse(bytes(0x02, 200, 255, 160, 0, 0, 0, 0), rssi = -60)?.isBusy)
    }

    @Test
    fun theBoardsWifiIsRead() {
        assertEquals(true, BleBroadcast.parse(bytes(0x05, 200, 255, 160, 0, 0, 0, 0), rssi = -60)?.hasWifi)
        assertEquals(false, BleBroadcast.parse(bytes(0x03, 200, 255, 160, 0, 0, 0, 0), rssi = -60)?.hasWifi)
    }

    @Test
    fun aRunningPlaylistIsThePreset() {
        val segment = Segment(effect = 9, palette = 4)
        val state = State(selectedPresetId = 3, selectedPlaylistId = 7, segment = listOf(segment))
        val broadcast = BleBroadcast.of(state, rssi = -60)
        assertEquals(listOf(9, 7, 4), listOf(broadcast.effect, broadcast.preset, broadcast.palette))
        assertEquals(3, BleBroadcast.of(state.copy(selectedPlaylistId = -1), rssi = -60).preset)
    }

    @Test
    fun firmwareWithoutBroadcastHasNone() {
        assertNull(BleBroadcast.parse(null, rssi = -60))
        assertNull(BleBroadcast.parseMacAddress(null))
        assertNull(BleBroadcast.parseMacAddress(bytes(0x01, 200, 1, 2, 3, 0, 0, 0)))
        assertNull(BleBroadcast.parse(bytes(0x01, 200, 1, 2, 3, 0, 0), rssi = -60))
    }
}
