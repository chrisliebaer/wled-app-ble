package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds

private val logger = Logger.withTag("BleStateSender")

/**
 * Changes a device's state over BLE while the app isn't open, e.g. for a widget: connects, sends and disconnects.
 * While the app is open, its own connection is used ([DeviceConnectionManager]).
 *
 * @param readBroadcast Listens for the broadcast of the board with a BLE id.
 * @param connectionPreference With BLE preferred, a board is only tried when it is heard and no other phone uses it:
 *   Wi-Fi can be used instead.
 */
class BleStateSender(
    private val connectionManager: DeviceConnectionManager,
    private val connectionFactory: BleConnectionFactory,
    private val json: Json,
    private val scope: CoroutineScope,
    private val readBroadcast: suspend (bleId: String) -> BleBroadcast? = { null },
    private val connectionPreference: suspend () -> ConnectionPreference = { ConnectionPreference.PreferWifi },
) {
    /** A board accepts one connection. */
    private val mutex = Mutex()

    /** @return the device's new state; null when it couldn't be reached or refused the change. */
    suspend fun send(device: Device, patch: JsonPost): State? = when {
        device.bleId.isNullOrEmpty() -> null
        connectionManager.isPaused.value -> mutex.withLock { sendOnce(device.bleId, patch) }
        else -> sendOverOpenConnection(device.macAddress, patch)
    }

    private suspend fun sendOverOpenConnection(mac: String, patch: JsonPost): State? {
        val isSent = connectionManager.sendState(mac, State(isOn = patch.isOn, brightness = patch.brightness))
        if (!isSent) return null
        return connectionManager.allDevicesWithState.value.firstOrNull { it.device.macAddress == mac }?.state
    }

    private suspend fun sendOnce(bleId: String, patch: JsonPost): State? {
        val isBlePreferred = connectionPreference() == ConnectionPreference.PreferBluetooth
        if (isBlePreferred && readBroadcast(bleId)?.isBusy != false) return null
        val connection = connectionFactory.create(bleId, scope)
        return try {
            val answer = withTimeoutOrNull(TIMEOUT) {
                if (connection.connect() != BleStatus.CONNECTED) return@withTimeoutOrNull null
                connection.request("POST /json/state\n" + json.encodeToString(JsonPost.serializer(), patch))
            }
            answer?.takeIf { it.isOk }?.let { json.decodeFromString(State.serializer(), it.bodyText()) }
        } catch (e: SerializationException) {
            logger.w(e) { "Unreadable state from $bleId" }
            null
        } finally {
            withContext(NonCancellable) { connection.disconnect() }
        }
    }

    private companion object {
        /** Connecting usually takes a few seconds; out of range, Android would try for 30. */
        val TIMEOUT = 10.seconds
    }
}
