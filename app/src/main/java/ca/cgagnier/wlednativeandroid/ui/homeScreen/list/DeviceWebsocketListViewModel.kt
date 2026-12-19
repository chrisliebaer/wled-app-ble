package ca.cgagnier.wlednativeandroid.ui.homeScreen.list

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.repository.UserPreferencesRepository
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.ble.BlePairingResult
import ca.cgagnier.wlednativeandroid.service.ble.NearbyBleBoard
import ca.cgagnier.wlednativeandroid.service.ble.NearbyBleBoards
import ca.cgagnier.wlednativeandroid.service.ble.keepBleConnectedWhileUsed
import ca.cgagnier.wlednativeandroid.service.soundsync.SoundSyncManager
import ca.cgagnier.wlednativeandroid.service.soundsync.UdpSoundSyncPacket
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import ca.cgagnier.wlednativeandroid.ui.components.ActiveSoundSyncTargets
import ca.cgagnier.wlednativeandroid.ui.components.resolveActiveSoundSyncTargets
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val SUBSCRIPTION_TIMEOUT_MS = 5000L

/**
 * UI adapter ViewModel exposing reactive device flows and delegating commands
 * to the shared [DeviceConnectionManager].
 */
class DeviceWebsocketListViewModel(
    userPreferencesRepository: UserPreferencesRepository,
    private val deviceConnectionManager: DeviceConnectionManager,
    soundSyncManager: SoundSyncManager,
    private val nearbyBleBoards: NearbyBleBoards,
) : ViewModel() {

    /** Boards found over Bluetooth that aren't paired yet ("found, not paired"), by name. */
    val nearbyBoards: StateFlow<List<NearbyBleBoard>> = nearbyBleBoards.sortedBoards

    private val _pairingResults = MutableSharedFlow<BlePairingResult>(extraBufferCapacity = 1)

    /** Outcome of each [pairBoard], to tell the user. */
    val pairingResults: SharedFlow<BlePairingResult> = _pairingResults.asSharedFlow()

    /** Pairs a found board (the phone shows its pairing prompt; the board must be in its pairing window). */
    fun pairBoard(board: NearbyBleBoard) {
        viewModelScope.launch {
            _pairingResults.emit(nearbyBleBoards.pair(board.bleId))
        }
    }

    val allDevicesWithState: StateFlow<List<DeviceWithState>> =
        deviceConnectionManager.allDevicesWithState

    val showOfflineDevicesLast: StateFlow<Boolean> =
        userPreferencesRepository.showOfflineDevicesLast.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
            initialValue = false,
        )

    val showHiddenDevices: StateFlow<Boolean> =
        userPreferencesRepository.showHiddenDevices.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
            initialValue = false,
        )

    val soundSyncBetaEnabled: StateFlow<Boolean> =
        userPreferencesRepository.soundSyncBetaEnabled.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
            initialValue = false,
        )

    val isSoundSyncRunning: StateFlow<Boolean> =
        soundSyncManager.state
            .map { it.isRunning }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
                initialValue = soundSyncManager.state.value.isRunning,
            )

    val soundSyncPacket: StateFlow<UdpSoundSyncPacket> = soundSyncManager.latestPacket

    val activeSoundSyncTargets: StateFlow<ActiveSoundSyncTargets> = combine(
        soundSyncManager.state.map { it.isRunning to it.sendMode }.distinctUntilChanged(),
        userPreferencesRepository.soundSyncTargetMacs,
        userPreferencesRepository.showHiddenDevices,
    ) { (isRunning, sendMode), selectedMacs, showHidden ->
        resolveActiveSoundSyncTargets(
            isRunning = isRunning,
            sendMode = sendMode,
            selectedDeviceMacs = selectedMacs,
            showHiddenDevices = showHidden,
        )
    }.distinctUntilChanged().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = ActiveSoundSyncTargets.None,
    )

    val isPaused: StateFlow<Boolean> = deviceConnectionManager.isPaused

    fun setBrightness(device: DeviceWithState, brightness: Int) {
        viewModelScope.launch {
            deviceConnectionManager.setBrightness(device.device.macAddress, brightness)
        }
    }

    fun setDevicePower(device: DeviceWithState, isOn: Boolean) {
        viewModelScope.launch {
            deviceConnectionManager.setPower(device.device.macAddress, isOn)
        }
    }

    /** @see DeviceConnectionManager.keepBleConnectedWhileUsed */
    suspend fun keepBleConnectedWhileUsed(macAddress: String): Nothing =
        deviceConnectionManager.keepBleConnectedWhileUsed(macAddress)

    fun refreshOfflineDevices() {
        deviceConnectionManager.refreshOfflineDevices()
    }

    fun deleteDevice(device: Device) {
        viewModelScope.launch {
            deviceConnectionManager.deleteDevice(device)
        }
    }
}
