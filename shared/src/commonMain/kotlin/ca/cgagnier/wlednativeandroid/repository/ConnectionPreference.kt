package ca.cgagnier.wlednativeandroid.repository

import ca.cgagnier.wlednativeandroid.model.Device
import kotlinx.serialization.Serializable

/** How devices paired over BLE are reached. Other devices always use Wi-Fi. */
@Serializable
enum class ConnectionPreference {
    /** BLE is used when Wi-Fi can't reach the device. */
    PreferWifi,

    /** Wi-Fi is used when BLE can't reach the device: out of range, or another phone is connected to it. */
    PreferBluetooth,

    /** Wi-Fi is never used: out of Bluetooth range, the device is offline. */
    BluetoothOnly,
    ;

    /** The preference that counts for [device]. */
    fun forDevice(device: Device): ConnectionPreference = if (device.bleId.isNullOrEmpty()) PreferWifi else this
}
