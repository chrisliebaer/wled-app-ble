package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class DevicePageUrlTest {

    private val device = Device(macAddress = "AABBCCDDEEFF", address = "192.168.1.50")
    private val wifiUrl = device.getDeviceUrl()
    private val bleUrl = blePageUrl(device.macAddress)

    private fun pageUrl(
        transport: DeviceTransport,
        status: WebsocketStatus,
        displayedUrl: String?,
        broadcast: BleBroadcast? = null,
    ): String {
        val state = DeviceWithState(
            device,
            websocketStatus = status,
            link = ConnectionLink(transport),
            broadcast = broadcast,
        )
        return devicePageUrl(device, state, displayedUrl)
    }

    private fun nearbyPageUrl(displayedUrl: String?, isBusy: Boolean = false): String {
        val broadcast = BleBroadcast(isOn = true, isBusy, brightness = 128, color = listOf(255, 160, 0), rssi = -60)
        return pageUrl(DeviceTransport.WIFI, WebsocketStatus.DISCONNECTED, displayedUrl, broadcast)
    }

    @Test
    fun aDeviceInBluetoothRangeIsOpenedOverBLE() {
        assertEquals(bleUrl, nearbyPageUrl(displayedUrl = null))
    }

    @Test
    fun aDeviceUsedByAnotherPhoneIsnTOpenedOverBLE() {
        assertEquals(wifiUrl, nearbyPageUrl(displayedUrl = null, isBusy = true))
    }

    @Test
    fun aPageLoadedOverWiFiStaysDuringAShortInterruption() {
        assertEquals(wifiUrl, nearbyPageUrl(displayedUrl = wifiUrl))
    }

    @Test
    fun aDeviceConnectedOverBLEIsLoadedOverBLE() {
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.CONNECTED, null))
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.CONNECTED, wifiUrl))
    }

    @Test
    fun aPageLoadedOverBLEStaysWhenTheConnectionIsLost() {
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.DISCONNECTED, bleUrl))
        assertEquals(bleUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.CONNECTING, bleUrl))
    }

    @Test
    fun aPageLoadedOverBLEIsReplacedWhenWiFiConnects() {
        assertEquals(wifiUrl, pageUrl(DeviceTransport.WIFI, WebsocketStatus.CONNECTED, bleUrl))
    }

    @Test
    fun openingADeviceWhoseBLEConnectionIsLostTriesWiFi() {
        assertEquals(wifiUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.DISCONNECTED, null))
    }

    @Test
    fun theBLEPageOfAnotherDeviceDoesnTCount() {
        val other = blePageUrl("112233445566")

        assertEquals(wifiUrl, pageUrl(DeviceTransport.BLE, WebsocketStatus.DISCONNECTED, other))
    }

    private fun offlinePageUrl(preference: ConnectionPreference, displayedUrl: String?, isBusy: Boolean = false) =
        devicePageUrl(
            device,
            DeviceWithState(
                device,
                connectionPreference = preference,
                broadcast = BleBroadcast(isOn = true, isBusy, brightness = 1, color = listOf(1, 2, 3), rssi = -60)
                    .takeIf { isBusy },
            ),
            displayedUrl,
        )

    @Test
    fun withBluetoothOnlyThePageIsAlwaysLoadedOverBLE() {
        val preference = ConnectionPreference.BluetoothOnly

        assertEquals(bleUrl, offlinePageUrl(preference, displayedUrl = null))
        assertEquals(bleUrl, offlinePageUrl(preference, displayedUrl = wifiUrl))
        assertEquals(bleUrl, offlinePageUrl(preference, displayedUrl = null, isBusy = true))
    }

    @Test
    fun withBLEPreferredAPageIsOpenedOverBLEUnlessAnotherPhoneUsesTheBoard() {
        val preference = ConnectionPreference.PreferBluetooth

        assertEquals(bleUrl, offlinePageUrl(preference, displayedUrl = null))
        assertEquals(wifiUrl, offlinePageUrl(preference, displayedUrl = null, isBusy = true))
        assertEquals(wifiUrl, offlinePageUrl(preference, displayedUrl = wifiUrl))
    }
}
