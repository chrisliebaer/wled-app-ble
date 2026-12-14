package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * The changes sent to devices over BLE that the devices haven't reported back yet.
 *
 * Until then, a device may still report older states: in its broadcasts, as its first state after connecting for the
 * change, or in an update that was already on its way. Showing one would bring back the old state for a moment.
 *
 * @param onExpired Gets the last state a device reported, when that doesn't contain a change it accepted: something
 *   else has changed the device again.
 */
internal class PendingChanges(
    private val scope: CoroutineScope,
    private val onExpired: (mac: String, reported: DeviceStateInfo) -> Unit,
) {
    private class Change(val patch: State, var isAccepted: Boolean = false)

    private class DeviceChanges(var pending: List<Change> = emptyList(), var reported: DeviceStateInfo? = null)

    private val lock = SynchronizedObject()
    private val devices = mutableMapOf<String, DeviceChanges>()

    /**
     * Runs [send], which returns whether the device accepted [patch].
     *
     * @param isOverBle Asked when the device has accepted it.
     * @param onRefused Gets the last state the device reported meanwhile, if any.
     */
    suspend fun during(
        mac: String,
        patch: State,
        isOverBle: () -> Boolean,
        onRefused: (reported: DeviceStateInfo?) -> Unit,
        send: suspend () -> Boolean,
    ): Boolean {
        val change = Change(patch)
        synchronized(lock) { devices.getOrPut(mac) { DeviceChanges() }.let { it.pending += change } }
        var isReportExpected = false
        try {
            val isAccepted = send()
            isReportExpected = isAccepted && isOverBle()
            if (!isAccepted) onRefused(remove(mac, change))
            return isAccepted
        } finally {
            if (isReportExpected) awaitReport(mac, change) else remove(mac, change)
        }
    }

    private fun awaitReport(mac: String, change: Change) {
        synchronized(lock) {
            change.isAccepted = true
            devices[mac]?.reported = null // From before the change
        }
        scope.launch {
            delay(REPORT_TIME)
            remove(mac, change)?.let { onExpired(mac, it) }
        }
    }

    /** @return the last state the device reported since; null if none, or if [change] had been reported. */
    private fun remove(mac: String, change: Change): DeviceStateInfo? = synchronized(lock) {
        val device = devices[mac]?.takeIf { change in it.pending } ?: return@synchronized null
        device.pending -= change
        if (device.pending.isEmpty()) devices.remove(mac)
        device.reported?.let { it.copy(state = it.state.with(device.pending)) }
    }

    /** What a device reported over BLE, with the changes that aren't in it yet. */
    fun applyTo(mac: String, reported: DeviceStateInfo): DeviceStateInfo = synchronized(lock) {
        val device = devices[mac] ?: return@synchronized reported
        // A change in it has been reported, and so have those before it
        val lastReported = device.pending.indexOfLast {
            it.isAccepted && applyPatch(reported.state, it.patch) == reported.state
        }
        device.pending = device.pending.drop(lastReported + 1)
        device.reported = reported
        if (device.pending.isEmpty()) devices.remove(mac)
        reported.copy(state = reported.state.with(device.pending))
    }

    /** The device is reached over Wi-Fi now: what it reports there counts. */
    fun forget(mac: String) {
        synchronized(lock) { devices.remove(mac) }
    }

    /** What a device broadcast, with the changes it may not have had yet. */
    fun applyTo(mac: String, broadcast: BleBroadcast): BleBroadcast = synchronized(lock) {
        devices[mac]?.pending.orEmpty().fold(broadcast) { shown, change -> shown.with(change.patch) }
    }

    private fun State.with(changes: List<Change>): State = changes.fold(this) { state, change ->
        applyPatch(state, change.patch)
    }

    private companion object {
        /** A board reports a change at most once a second. */
        val REPORT_TIME = 3.seconds
    }
}

internal fun applyPatch(original: State, patch: State): State = original.copy(
    isOn = patch.isOn ?: original.isOn,
    brightness = patch.brightness ?: original.brightness,
    transition = patch.transition ?: original.transition,
    selectedPresetId = patch.selectedPresetId ?: original.selectedPresetId,
    selectedPlaylistId = patch.selectedPlaylistId ?: original.selectedPlaylistId,
    nightlight = patch.nightlight ?: original.nightlight,
    liveDataOverride = patch.liveDataOverride ?: original.liveDataOverride,
    mainSegment = patch.mainSegment ?: original.mainSegment,
    segment = patch.segment ?: original.segment,
)
