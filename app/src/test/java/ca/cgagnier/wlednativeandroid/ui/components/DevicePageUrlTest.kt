package ca.cgagnier.wlednativeandroid.ui.components

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DevicePageUrlTest {

    private val device = Device(macAddress = "AABBCCDDEEFF", address = "192.168.1.50")
    private val wifiUrl = device.getDeviceUrl()
    private val bleUrl = blePageUrl(device.macAddress)

    private fun pageUrl(transport: DeviceTransport, status: WebsocketStatus, displayedUrl: String?): String {
        val state = DeviceWithState(device, websocketStatus = status, link = ConnectionLink(transport))
        return devicePageUrl(device, state.isReachedOverBle(), displayedUrl)
    }

    @Test
    fun `a device connected over BLE is loaded over BLE`() {
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.CONNECTED, null))
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.CONNECTED, wifiUrl))
    }

    @Test
    fun `a page loaded over BLE stays when the connection is lost`() {
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.DISCONNECTED, bleUrl))
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.CONNECTING, bleUrl))
    }

    @Test
    fun `a page loaded over BLE is replaced when Wi-Fi connects`() {
        assertEquals(wifiUrl, pageUrl(DeviceTransport.WIFI, WebsocketStatus.CONNECTED, bleUrl))
    }

    @Test
    fun `opening a device whose BLE connection is lost tries Wi-Fi`() {
        assertEquals(wifiUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.DISCONNECTED, null))
    }

    @Test
    fun `the BLE page of another device doesn't count`() {
        val other = blePageUrl("112233445566")

        assertEquals(wifiUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.DISCONNECTED, other))
    }
}
