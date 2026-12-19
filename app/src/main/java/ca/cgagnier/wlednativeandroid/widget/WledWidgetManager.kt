package ca.cgagnier.wlednativeandroid.widget

import android.content.Context
import android.util.Log
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.WidgetSnapshot
import ca.cgagnier.wlednativeandroid.model.WifiSignalLevel
import ca.cgagnier.wlednativeandroid.model.createWidgetSnapshotFromState
import ca.cgagnier.wlednativeandroid.model.resolveDeviceName
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcastReader
import ca.cgagnier.wlednativeandroid.service.ble.BleStateSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal interface WidgetStorage {
    suspend fun getGlanceIds(context: Context): List<GlanceId>
    suspend fun getWidgetState(context: Context, glanceId: GlanceId): WidgetStateData?
    suspend fun saveStateAndPush(context: Context, glanceId: GlanceId, data: WidgetStateData)
    suspend fun clearStateAndPush(context: Context, glanceId: GlanceId)
}

internal object GlanceWidgetStorage : WidgetStorage {
    private const val TAG = "GlanceWidgetStorage"

    override suspend fun getGlanceIds(context: Context): List<GlanceId> =
        GlanceAppWidgetManager(context).getGlanceIds(WledWidget::class.java)

    override suspend fun getWidgetState(context: Context, glanceId: GlanceId): WidgetStateData? {
        val prefs = getAppWidgetState(context, PreferencesGlanceStateDefinition, glanceId)
        val jsonString = prefs[WIDGET_DATA_KEY] ?: return null
        return try {
            Json.decodeFromString<WidgetStateData>(jsonString)
        } catch (e: SerializationException) {
            Log.e(TAG, "Failed to parse widget data", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Failed to parse widget data", e)
            null
        }
    }

    override suspend fun saveStateAndPush(context: Context, glanceId: GlanceId, data: WidgetStateData) {
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs[WIDGET_DATA_KEY] = Json.encodeToString(data)
        }
        WledWidget().update(context, glanceId)
    }

    override suspend fun clearStateAndPush(context: Context, glanceId: GlanceId) {
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs.remove(WIDGET_DATA_KEY)
        }
        WledWidget().update(context, glanceId)
    }
}

/**
 * @param readBroadcast Listens for the broadcast of the board with this BLE id ([BleBroadcastReader.read]).
 * @param sendOverBle Changes the device's state over BLE and returns the new one ([BleStateSender.send]).
 * @param connectionPreference Whether devices paired over BLE use Wi-Fi or BLE first, or BLE only.
 */
class WledWidgetManager internal constructor(
    private val deviceApiFactory: DeviceApiFactory,
    private val deviceRepository: DeviceRepository,
    private val widgetStorage: WidgetStorage,
    private val readBroadcast: suspend (bleId: String) -> BleBroadcast?,
    private val sendOverBle: suspend (device: Device, patch: JsonPost) -> State?,
    private val connectionPreference: suspend () -> ConnectionPreference = { ConnectionPreference.PreferWifi },
) {
    constructor(
        deviceApiFactory: DeviceApiFactory,
        deviceRepository: DeviceRepository,
        readBroadcast: suspend (bleId: String) -> BleBroadcast?,
        sendOverBle: suspend (device: Device, patch: JsonPost) -> State?,
        connectionPreference: suspend () -> ConnectionPreference,
    ) : this(
        deviceApiFactory,
        deviceRepository,
        GlanceWidgetStorage,
        readBroadcast,
        sendOverBle,
        connectionPreference,
    )

    companion object {
        private const val TAG = "WledWidgetManager"
        internal const val WIDGET_REQUEST_TIMEOUT_SECONDS = 5L

        /** Over Wi-Fi, a device usually answers within this time; then nothing has to connect over BLE. */
        internal const val WIFI_HEAD_START_MILLIS = 1_000L

        /** An unchanged broadcast updates the widget only after this time, for its "updated" time. */
        internal const val UNCHANGED_BROADCAST_MILLIS = 30_000L
    }

    /**
     * Returns the MAC address of the device currently assigned to [glanceId], or `null` if
     * the widget has not been configured yet.
     */
    suspend fun getAssignedDeviceMac(context: Context, glanceId: GlanceId): String? =
        widgetStorage.getWidgetState(context, glanceId)?.macAddress

    /**
     * Assigns (or reassigns) [glanceId] to [device] and pushes an immediate initial state update.
     * Preserves cached state when re-selecting the already-assigned device or when another widget
     * is already tracking the same device.
     */
    suspend fun configureWidget(context: Context, glanceId: GlanceId, device: Device) {
        val displayName = resolveDeviceName(device, context.getString(R.string.default_device_name))
        val existingState = widgetStorage.getWidgetState(context, glanceId)
            ?.takeIf { it.macAddress == device.macAddress }
            ?: widgetStorage.getGlanceIds(context).firstNotNullOfOrNull { id ->
                if (id == glanceId) {
                    null
                } else {
                    widgetStorage.getWidgetState(context, id)?.takeIf { it.macAddress == device.macAddress }
                }
            }

        val widgetData = existingState?.copy(
            name = displayName,
            address = device.address,
        ) ?: WidgetStateData(
            macAddress = device.macAddress,
            address = device.address,
            name = displayName,
            isOn = false,
            lastUpdated = System.currentTimeMillis(),
        )

        widgetStorage.saveStateAndPush(context, glanceId, widgetData)
    }

    /**
     * Updates all widgets for a device based on a projected [WidgetSnapshot]
     * received from an external source (e.g., WebSocket state sync).
     *
     * @param context Application context
     * @param snapshot The projected widget snapshot for the device
     */
    suspend fun updateWidgetsFromSnapshot(context: Context, snapshot: WidgetSnapshot) {
        // Create a complete, authoritative state from scratch
        // This ensures all widgets for the device get the exact same state
        val newData = WidgetStateData.fromSnapshot(snapshot)

        Log.d(TAG, "Updating widgets from snapshot for MAC ${snapshot.macAddress}")
        updateWidgetsForMacAddress(context, snapshot.macAddress, newData)
    }

    suspend fun updateAllWidgets(context: Context) = coroutineScope {
        val glanceIds = widgetStorage.getGlanceIds(context)
        glanceIds.forEach { glanceId ->
            launch {
                refreshWidget(context, glanceId)
            }
        }
    }

    /**
     * Asks the device over Wi-Fi and listens for its broadcast meanwhile: without an answer, the widget shows what the
     * board broadcasts, and "offline" only when neither arrives. With another [connectionPreference], the device is
     * only asked over Wi-Fi when its broadcast isn't heard, or never.
     */
    suspend fun refreshWidget(context: Context, glanceId: GlanceId) {
        val stateData = widgetStorage.getWidgetState(context, glanceId) ?: return
        val device = deviceRepository.findDeviceByMacAddress(stateData.macAddress)
        if (preferenceFor(device) != ConnectionPreference.PreferWifi) {
            val newData = broadcastState(context, stateData, device) ?: sendRequest(context, stateData, device)
            updateWidgetsForMacAddress(context, newData ?: stateData.offline())
            return
        }

        coroutineScope {
            val nearby = async {
                broadcastState(context, stateData, device)?.also { updateWidgetsForMacAddress(context, it) }
            }
            val answer = sendRequest(context, stateData, device)
            if (answer != null) {
                nearby.cancelAndJoin()
                updateWidgetsForMacAddress(context, answer)
            } else if (nearby.await() == null) {
                updateWidgetsForMacAddress(context, stateData.offline())
            }
        }
    }

    suspend fun isPairedOverBle(context: Context, glanceId: GlanceId): Boolean {
        val mac = getAssignedDeviceMac(context, glanceId) ?: return false
        return !deviceRepository.findDeviceByMacAddress(mac)?.bleId.isNullOrEmpty()
    }

    /**
     * Shows what the board broadcasts, or "offline" when it isn't heard. Skipped when the widget was updated after
     * [requestedAtMillis]: [refreshWidget] runs at the same time if the app may use the network.
     */
    suspend fun refreshFromBroadcast(context: Context, glanceId: GlanceId, requestedAtMillis: Long) {
        val stateData = widgetStorage.getWidgetState(context, glanceId) ?: return
        val device = deviceRepository.findDeviceByMacAddress(stateData.macAddress)
        val newData = broadcastState(context, stateData, device) ?: stateData.offline()

        if (isUpdatedSince(context, glanceId, stateData, requestedAtMillis)) return
        updateWidgetsForMacAddress(context, newData)
    }

    /**
     * Shows [broadcast], heard while the app is closed ([WidgetBroadcastScan]), on the widgets of the device with
     * [macAddress]. Skipped when the widget shows the same and was updated within [UNCHANGED_BROADCAST_MILLIS].
     */
    suspend fun showBroadcast(context: Context, macAddress: String, broadcast: BleBroadcast) {
        val widgetData = findWidgetData(context, macAddress) ?: return
        val device = deviceRepository.findDeviceByMacAddress(macAddress) ?: return
        val newData = bleState(context, widgetData, device, broadcast.state, broadcast.rssi)

        val isUnchanged = newData.copy(lastUpdated = widgetData.lastUpdated, bleRssi = widgetData.bleRssi) == widgetData
        if (isUnchanged && newData.lastUpdated - widgetData.lastUpdated < UNCHANGED_BROADCAST_MILLIS) return
        updateWidgetsForMacAddress(context, newData)
    }

    private suspend fun findWidgetData(context: Context, macAddress: String): WidgetStateData? =
        widgetStorage.getGlanceIds(context).firstNotNullOfOrNull { glanceId ->
            widgetStorage.getWidgetState(context, glanceId)?.takeIf { it.macAddress == macAddress }
        }

    suspend fun toggleState(context: Context, glanceId: GlanceId, targetState: Boolean) {
        val stateData = widgetStorage.getWidgetState(context, glanceId) ?: return
        val device = deviceRepository.findDeviceByMacAddress(stateData.macAddress)
        if (preferenceFor(device) != ConnectionPreference.PreferWifi) return // toggleOverBle() does it

        val answer = sendRequest(context, stateData, device, JsonPost(isOn = targetState, verbose = true))
        when {
            answer != null -> updateWidgetsForMacAddress(context, answer)
            device?.bleId.isNullOrEmpty() -> updateWidgetsForMacAddress(context, stateData.offline())
            else -> Unit // toggleOverBle() is running and shows the result
        }
    }

    /**
     * Switches the light over BLE unless [toggleState], which runs at the same time, has done it over Wi-Fi. Connecting
     * takes a few seconds, so the widget shows [targetState] meanwhile, and the real state again if it fails. With BLE
     * preferred, Wi-Fi is tried when BLE fails.
     */
    suspend fun toggleOverBle(context: Context, glanceId: GlanceId, targetState: Boolean, requestedAtMillis: Long) {
        val stateData = widgetStorage.getWidgetState(context, glanceId) ?: return
        val device = deviceRepository.findDeviceByMacAddress(stateData.macAddress) ?: return
        if (preferenceFor(device) == ConnectionPreference.PreferWifi) delay(WIFI_HEAD_START_MILLIS)
        // An update alone isn't enough: a refresh that was still running may have brought the old state
        val isUpdated = isUpdatedSince(context, glanceId, stateData, requestedAtMillis)
        if (isUpdated && widgetStorage.getWidgetState(context, glanceId)?.isOn == targetState) return
        updateWidgetsForMacAddress(context, stateData.copy(isOn = targetState))

        coroutineScope {
            val nearby = async { broadcastState(context, stateData, device) }
            val state = sendOverBle(device, JsonPost(isOn = targetState, verbose = true))
            if (state != null) {
                val heard = if (nearby.isCompleted) nearby.await() else null
                nearby.cancel()
                val bleRssi = heard?.bleRssi ?: stateData.bleRssi ?: BleBroadcast.UNKNOWN_RSSI
                updateWidgetsForMacAddress(context, bleState(context, stateData, device, state, bleRssi))
            } else {
                val answer = sendWhenBleFailed(context, stateData, device, targetState)
                val newData = answer ?: nearby.await() ?: stateData.offline()
                if (answer != null || !isUpdatedSince(context, glanceId, stateData, requestedAtMillis)) {
                    updateWidgetsForMacAddress(context, newData)
                }
            }
        }
    }

    /** With BLE preferred: switches the light over Wi-Fi. Otherwise [toggleState] has tried it, or it isn't allowed. */
    private suspend fun sendWhenBleFailed(
        context: Context,
        stateData: WidgetStateData,
        device: Device,
        targetState: Boolean,
    ): WidgetStateData? {
        if (preferenceFor(device) != ConnectionPreference.PreferBluetooth) return null
        return sendRequest(context, stateData, device, JsonPost(isOn = targetState, verbose = true))
    }

    private suspend fun preferenceFor(device: Device?): ConnectionPreference =
        device?.let { connectionPreference().forDevice(it) } ?: ConnectionPreference.PreferWifi

    /** Whether the widget was updated after [timeMillis], or shows another device than [stateData] by now. */
    private suspend fun isUpdatedSince(
        context: Context,
        glanceId: GlanceId,
        stateData: WidgetStateData,
        timeMillis: Long,
    ): Boolean {
        val current = widgetStorage.getWidgetState(context, glanceId)
        return current?.macAddress != stateData.macAddress || current.lastUpdated >= timeMillis
    }

    private fun WidgetStateData.offline(): WidgetStateData = copy(
        isOnline = false,
        signalLevel = WifiSignalLevel.OFFLINE,
        lastUpdated = System.currentTimeMillis(),
    )

    /** The device's state from its board's broadcast; null when it isn't paired over BLE or not in range. */
    private suspend fun broadcastState(
        context: Context,
        widgetData: WidgetStateData,
        device: Device?,
    ): WidgetStateData? {
        val broadcast = device?.bleId?.takeIf { it.isNotEmpty() }?.let { readBroadcast(it) } ?: return null
        return bleState(context, widgetData, device, broadcast.state, broadcast.rssi)
    }

    private fun bleState(
        context: Context,
        widgetData: WidgetStateData,
        device: Device,
        state: State,
        bleRssi: Int,
    ): WidgetStateData {
        val snapshot = createWidgetSnapshotFromState(
            device = device,
            targetAddress = device.address,
            defaultName = context.getString(R.string.default_device_name),
            state = state,
            isOnline = true,
            fallbackColor = android.graphics.Color.WHITE,
        )
        return widgetData.withSnapshot(snapshot.copy(bleRssi = bleRssi))
    }

    /**
     * Sends [jsonPost] over Wi-Fi and returns the device's new state; null when it gives no usable answer, or may only
     * be reached over BLE.
     */
    private suspend fun sendRequest(
        context: Context,
        widgetData: WidgetStateData,
        device: Device?,
        jsonPost: JsonPost = JsonPost(verbose = true),
    ): WidgetStateData? {
        if (preferenceFor(device) == ConnectionPreference.BluetoothOnly) return null
        val targetAddress = device?.address ?: widgetData.address
        val response = try {
            deviceApiFactory.create(targetAddress, WIDGET_REQUEST_TIMEOUT_SECONDS).postJson(jsonPost)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.e(TAG, "No answer for widget ${widgetData.macAddress}", e)
            return null
        }
        val body = response.body?.takeIf { response.isSuccessful } ?: return null
        val snapshot = createWidgetSnapshotFromState(
            device = device,
            targetAddress = targetAddress,
            defaultName = context.getString(R.string.default_device_name),
            state = body,
            isOnline = true,
            macAddress = widgetData.macAddress,
            fallbackIsOn = jsonPost.isOn ?: widgetData.isOn,
            fallbackColor = android.graphics.Color.WHITE,
            fallbackSignalLevel = widgetData.signalLevel,
        )
        return widgetData.withSnapshot(snapshot)
    }

    private suspend fun updateWidgetsForMacAddress(context: Context, newData: WidgetStateData) =
        updateWidgetsForMacAddress(context, newData.macAddress, newData)

    /**
     * Updates all widgets that share the given MAC address with the new state data.
     * This ensures that when a device's state changes, all widgets controlling that
     * device are updated simultaneously.
     */
    private suspend fun updateWidgetsForMacAddress(context: Context, macAddress: String, newData: WidgetStateData) {
        val glanceIds = widgetStorage.getGlanceIds(context)

        glanceIds.forEach { glanceId ->
            val widgetState = widgetStorage.getWidgetState(context, glanceId) ?: return@forEach
            if (widgetState.macAddress == macAddress) {
                Log.d(TAG, "Updating widget for MAC $macAddress")
                widgetStorage.saveStateAndPush(context, glanceId, newData)
            }
        }
    }

    /**
     * Updates the name and address displayed on all widgets for a device.
     * Call this when the device's customName, originalName or address changes.
     */
    suspend fun updateWidgetDeviceDetails(context: Context, device: Device) {
        val glanceIds = widgetStorage.getGlanceIds(context)
        val displayName = resolveDeviceName(device, context.getString(R.string.default_device_name))

        glanceIds.forEach { glanceId ->
            val widgetState = widgetStorage.getWidgetState(context, glanceId) ?: return@forEach
            if (widgetState.macAddress == device.macAddress) {
                Log.d(TAG, "Updating widget details for MAC ${device.macAddress} to $displayName at ${device.address}")
                val newData = widgetState.copy(name = displayName, address = device.address)
                widgetStorage.saveStateAndPush(context, glanceId, newData)
            }
        }
    }

    /**
     * Clears data for all widgets associated with a device.
     * Call this when a device is deleted from the app.
     * The widgets will show an error state prompting reconfiguration.
     */
    suspend fun deleteWidgetsForDevice(context: Context, macAddress: String) {
        val glanceIds = widgetStorage.getGlanceIds(context)

        glanceIds.forEach { glanceId ->
            val widgetState = widgetStorage.getWidgetState(context, glanceId) ?: return@forEach
            if (widgetState.macAddress == macAddress) {
                try {
                    // Clear state - widget will show error state prompting reconfiguration
                    widgetStorage.clearStateAndPush(context, glanceId)
                    Log.d(TAG, "Cleared widget data for deleted device: $macAddress")
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    Log.e(TAG, "Error clearing widget for device $macAddress", e)
                }
            }
        }
    }
}
