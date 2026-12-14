package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Branch
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.repository.DeviceStore
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.update.RepositoryIdResolver
import ca.cgagnier.wlednativeandroid.service.update.UpdateTagResolver
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration

// Fakes shared by the DeviceConnectionManager tests

internal class FakeDeviceStore : DeviceStore {
    val allDevicesFlow = MutableStateFlow<List<Device>>(emptyList())
    override val allDevices: Flow<List<Device>> = allDevicesFlow

    val updatedOriginalNames = mutableMapOf<String, String>()
    val updatedBranches = mutableMapOf<String, Branch>()
    val updatedSkipUpdateTags = mutableMapOf<String, String>()
    val updatedRepositoryIds = mutableMapOf<String, Long>()
    val updatedLastSeens = mutableMapOf<String, Long>()
    val updatedAddresses = mutableMapOf<String, String>()

    override suspend fun updateAddress(macAddress: String, address: String) {
        updatedAddresses[macAddress] = address
    }
    val deletedDevices = mutableListOf<Device>()

    override suspend fun updateOriginalName(macAddress: String, originalName: String) {
        updatedOriginalNames[macAddress] = originalName
    }

    override suspend fun updateBranch(macAddress: String, branch: Branch) {
        updatedBranches[macAddress] = branch
    }

    override suspend fun updateSkipUpdateTag(macAddress: String, skipUpdateTag: String) {
        updatedSkipUpdateTags[macAddress] = skipUpdateTag
    }

    override suspend fun updateRepositoryId(macAddress: String, repositoryId: Long) {
        updatedRepositoryIds[macAddress] = repositoryId
    }

    override suspend fun updateLastSeen(macAddress: String, lastSeen: Long) {
        updatedLastSeens[macAddress] = lastSeen
    }

    override suspend fun delete(device: Device) {
        deletedDevices.add(device)
        allDevicesFlow.update { list -> list.filterNot { it.macAddress == device.macAddress } }
    }
}

internal class FakeDeviceConnection(val address: String) : DeviceConnection {
    private val _status = MutableStateFlow(WebsocketStatus.DISCONNECTED)
    override val status: StateFlow<WebsocketStatus> = _status.asStateFlow()

    private val _incomingStateInfo = MutableSharedFlow<DeviceStateInfo>(replay = 1, extraBufferCapacity = 16)
    override val incomingStateInfo: SharedFlow<DeviceStateInfo> = _incomingStateInfo.asSharedFlow()

    override val link = MutableStateFlow(ConnectionLink())

    var connectCallCount = 0
    var pauseCallCount = 0
    var resumeCallCount = 0
    var destroyCallCount = 0
    var sendStateResult = true
    var sendStateDeferred: CompletableDeferred<Boolean>? = null
    var onConnect: (() -> Unit)? = null
    val sentStates = mutableListOf<State>()
    var bleAnswer: BleMessage? = null
    val bleRequests = mutableListOf<String>()
    var bleSeenNearbyCount = 0
    var bleSeenBusyCount = 0
    override var isConnectingOverBle = false
    var isBleWanted = false
        private set

    override fun setBleWanted(isWanted: Boolean) {
        isBleWanted = isWanted
    }

    override fun connect() {
        connectCallCount++
        _status.value = WebsocketStatus.CONNECTED
        onConnect?.invoke()
    }

    override fun pause() {
        pauseCallCount++
        _status.value = WebsocketStatus.DISCONNECTED
    }

    override fun resume() {
        resumeCallCount++
        _status.value = WebsocketStatus.CONNECTED
    }

    override fun destroy() {
        destroyCallCount++
        _status.value = WebsocketStatus.DISCONNECTED
    }

    override suspend fun sendState(state: State): Boolean {
        sentStates.add(state)
        return sendStateDeferred?.await() ?: sendStateResult
    }

    override fun onBleSeenNearby(isBusy: Boolean, hasWifi: Boolean?) {
        if (isBusy) bleSeenBusyCount++ else bleSeenNearbyCount++
    }

    /** When set, [requestOverBle] waits for it, e.g. to observe what happens during a long request. */
    var bleGate: CompletableDeferred<Unit>? = null

    override val bleUpdates = MutableSharedFlow<BleMessage>()

    override suspend fun requestOverBle(data: ByteArray, timeout: Duration, onProgress: (Int) -> Unit): BleMessage? {
        bleRequests += data.decodeToString()
        bleGate?.await()
        return bleAnswer
    }

    fun emitStateInfo(stateInfo: DeviceStateInfo) {
        _incomingStateInfo.tryEmit(stateInfo)
    }
}

internal class FakeDeviceConnectionFactory : DeviceConnectionFactory {
    val createdConnections = mutableMapOf<String, FakeDeviceConnection>()
    val requestedBleIds = mutableListOf<String?>()
    val requestedPreferences = mutableListOf<ConnectionPreference>()
    var onConnectionCreated: ((FakeDeviceConnection) -> Unit)? = null

    override fun createConnection(
        address: String,
        bleId: String?,
        scope: CoroutineScope,
        preference: ConnectionPreference,
    ): DeviceConnection {
        requestedBleIds += bleId
        requestedPreferences += preference
        val connection = FakeDeviceConnection(address)
        onConnectionCreated?.invoke(connection)
        createdConnections[address] = connection
        return connection
    }
}

internal class FakeUpdateTagResolver : UpdateTagResolver {
    var tagToReturn: String? = null
    var failureToThrow: Exception? = null
    var callCount = 0

    override suspend fun checkForUpdate(device: Device, stateInfo: DeviceStateInfo?): String? {
        callCount++
        failureToThrow?.let { throw it }
        return tagToReturn
    }
}

internal class FakeRepositoryIdResolver : RepositoryIdResolver {
    var idToReturn: Long = 1L
    var callCount = 0

    override suspend fun getOrCreateRepositoryId(ownerAndRepo: String): Long {
        callCount++
        return idToReturn
    }
}

/** A manager over [store] and [factory] that runs on the test scheduler. */
internal fun TestScope.createTestManager(
    store: FakeDeviceStore,
    factory: FakeDeviceConnectionFactory,
    config: DeviceConnectionManagerConfig = DeviceConnectionManagerConfig(),
    connectionPreference: Flow<ConnectionPreference> = flowOf(ConnectionPreference.PreferWifi),
): DeviceConnectionManager {
    val testDispatcher = StandardTestDispatcher(testScheduler)
    val scope = CoroutineScope(testDispatcher + SupervisorJob())
    coroutineContext.job.invokeOnCompletion { scope.cancel() }
    return DeviceConnectionManager(
        store = store,
        connectionFactory = factory,
        connectivity = FakeNetworkConnectivityManager(isConnected = true),
        updateTagResolver = FakeUpdateTagResolver(),
        repositoryIdResolver = FakeRepositoryIdResolver(),
        coroutineScope = scope,
        backgroundDispatcher = testDispatcher,
        ioDispatcher = testDispatcher,
        config = config,
        connectionPreference = connectionPreference,
        timeProvider = { testScheduler.currentTime },
    )
}
