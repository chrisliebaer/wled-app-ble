package ca.cgagnier.wlednativeandroid.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.ble.devicePageUrl

/** [devicePageUrl] of [device] as its connection changes. */
@Composable
fun rememberDevicePageUrl(device: Device, connectionManager: DeviceConnectionManager, displayedUrl: String?): String {
    val devices = connectionManager.allDevicesWithState.collectAsState()
    val pageUrl by remember(device, displayedUrl) {
        derivedStateOf {
            val state = devices.value.firstOrNull { it.device.macAddress == device.macAddress }
            devicePageUrl(device, state, displayedUrl)
        }
    }
    return pageUrl
}
