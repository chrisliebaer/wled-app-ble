package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Branch
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.Version
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.repository.DeviceStore
import ca.cgagnier.wlednativeandroid.repository.RepositoryDao
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcasts
import ca.cgagnier.wlednativeandroid.service.ble.BleConnection
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleUsers
import ca.cgagnier.wlednativeandroid.service.ble.isWaitingForBle
import ca.cgagnier.wlednativeandroid.service.update.RepositoryIdResolver
import ca.cgagnier.wlednativeandroid.service.update.UpdateTagResolver
import ca.cgagnier.wlednativeandroid.service.update.explicitRepository
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.currentTimeMillis
import ca.cgagnier.wlednativeandroid.shared.synchronized
import ca.cgagnier.wlednativeandroid.util.isIpAddress
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration

private const val TAG = "DeviceConnectionManager"
private val logger = Logger.withTag(TAG)

const val DEFAULT_BACKGROUND_PAUSE_DELAY_MS = 2_000L
const val DEFAULT_LAST_SEEN_PERSIST_INTERVAL_MS = 30_000L
const val DEFAULT_UPDATE_CHECK_CACHE_TTL_MS = 3_600_000L // 1 hour
const val DEFAULT_UPDATE_CHECK_RETRY_INTERVAL_MS = 60_000L // 1 minute

/**
 * @property isPausedAtStart Connects nothing before the app is opened ([DeviceConnectionManager.onForeground]): on
 *   Android, the app also starts without being opened, e.g. for a widget.
 */
data class DeviceConnectionManagerConfig(
    val backgroundPauseDelayMs: Long = DEFAULT_BACKGROUND_PAUSE_DELAY_MS,
    val lastSeenPersistIntervalMs: Long = DEFAULT_LAST_SEEN_PERSIST_INTERVAL_MS,
    val updateCheckCacheTtlMs: Long = DEFAULT_UPDATE_CHECK_CACHE_TTL_MS,
    val updateCheckRetryIntervalMs: Long = DEFAULT_UPDATE_CHECK_RETRY_INTERVAL_MS,
    val isPausedAtStart: Boolean = false,
)

/**
 * Shared coordinator managing real-time connections, optimistic commands,
 * targeted column persistence, and software update checks for WLED devices.
 */
@Suppress("LongParameterList")
class DeviceConnectionManager(
    private val store: DeviceStore,
    private val connectionFactory: DeviceConnectionFactory,
    private val connectivity: NetworkConnectivityManager,
    private val updateTagResolver: UpdateTagResolver,
    private val repositoryIdResolver: RepositoryIdResolver,
    coroutineScope: CoroutineScope,
    private val timeProvider: () -> Long = ::currentTimeMillis,
    backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val config: DeviceConnectionManagerConfig = DeviceConnectionManagerConfig(),
    connectionPreference: Flow<ConnectionPreference> = flowOf(ConnectionPreference.PreferWifi),
) {
    private val managerScope = CoroutineScope(
        coroutineScope.coroutineContext +
            SupervisorJob(coroutineScope.coroutineContext[Job]) +
            backgroundDispatcher,
    )

    private val _allDevicesWithState = MutableStateFlow<List<DeviceWithState>>(emptyList())
    val allDevicesWithState: StateFlow<List<DeviceWithState>> = _allDevicesWithState.asStateFlow()

    private val _isPaused = MutableStateFlow(config.isPausedAtStart)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    /** Number of requests over BLE that wait for their answer: [onBackground] lets them finish. */
    private val runningBleRequests = MutableStateFlow(0)

    private val pendingChanges = PendingChanges(managerScope) { mac, reported ->
        updateDevice(mac) { it.copy(stateInfo = reported) }
    }

    private val broadcasts = BleBroadcasts(managerScope, timeProvider) { mac, broadcast ->
        updateDevice(mac) {
            val lastSeen = if (broadcast == null) timeProvider() else it.device.lastSeen
            val shown = broadcast?.let { pendingChanges.applyTo(mac, it) }
            it.copy(device = it.device.copy(lastSeen = lastSeen), broadcast = shown)
        }
    }

    internal val bleUsers = BleUsers(managerScope) { mac, isUsed ->
        // Until the board broadcasts again, its last state is shown
        _allDevicesWithState.value.firstOrNull { it.device.macAddress == mac }
            ?.takeIf { !isUsed && it.isOnline && it.link.transport == DeviceTransport.BLE }
            ?.lastStateAsBroadcast()?.let { broadcasts.onDisconnecting(mac, it) }
        synchronized(lock) { sessions[mac]?.connection }?.setBleWanted(isUsed)
    }

    private val lock = SynchronizedObject()
    private val sessions = mutableMapOf<String, DeviceSession>()
    private val resolvedRepositoryIds = mutableMapOf<String, Long>()

    private var pauseJob: Job? = null

    init {
        managerScope.launch {
            combine(store.allDevices, connectionPreference, ::Pair).collect { (devices, preference) ->
                syncDevices(devices, preference)
            }
        }

        managerScope.launch {
            var wasConnected = connectivity.isConnected.value
            connectivity.isConnected.collect { isConnected ->
                if (isConnected && !wasConnected) {
                    refreshOfflineDevices()
                }
                wasConnected = isConnected
            }
        }
    }

    private suspend fun syncDevices(newDeviceList: List<Device>, preference: ConnectionPreference) {
        val newDeviceMap = newDeviceList.associateBy { it.macAddress }
        val previousStateMap = _allDevicesWithState.value.associateBy { it.device.macAddress }

        removeDeletedConnections(newDeviceMap.keys)
        val toConnect = createOrUpdateConnections(newDeviceMap, preference)
        mergeDeviceListState(newDeviceList, preference)
        toConnect.forEach { it.connect() }
        recheckModifiedDevicesAsync(newDeviceList, previousStateMap)
    }

    private fun removeTrackedDeviceLocked(mac: String): DeviceConnection? =
        sessions.remove(mac)?.also { it.cancelJobs() }?.connection

    private fun removeDeletedConnections(newMacs: Set<String>) {
        val toDestroy = synchronized(lock) {
            val removedMacs = sessions.keys - newMacs
            removedMacs.mapNotNull { mac -> removeTrackedDeviceLocked(mac) }
        }
        toDestroy.forEach { it.destroy() }
    }

    private fun createOrUpdateConnections(
        newDeviceMap: Map<String, Device>,
        preference: ConnectionPreference,
    ): List<DeviceConnection> {
        val toConnect = mutableListOf<DeviceConnection>()
        val toDestroy = mutableListOf<DeviceConnection>()
        val toObserve = mutableListOf<Pair<String, DeviceConnection>>()

        synchronized(lock) {
            for ((mac, device) in newDeviceMap) {
                val existing = sessions[mac]
                val devicePreference = preference.forDevice(device)
                if (existing == null || !existing.isFor(device, devicePreference)) {
                    val newConn = connectionFactory
                        .createConnection(device.address, device.bleId, managerScope, devicePreference)
                    if (existing != null) {
                        logger.d { "Address, BLE id or preference changed for $mac to ${device.address}; reconnecting" }
                        toDestroy.add(existing.connection)
                        existing.replaceConnection(newConn, device, devicePreference)
                    } else {
                        sessions[mac] = DeviceSession(
                            address = device.address,
                            bleId = device.bleId,
                            preference = devicePreference,
                            connection = newConn,
                            lastSeenPersisted = device.lastSeen,
                        )
                    }
                    toObserve.add(mac to newConn)
                    if (!_isPaused.value) {
                        toConnect.add(newConn)
                    }
                }
            }
        }

        toDestroy.forEach { it.destroy() }
        toObserve.forEach { (mac, conn) ->
            startObservingConnection(mac, conn)
            conn.setBleWanted(bleUsers.isUsed(mac))
        }
        return toConnect
    }

    /**
     * Applies a new device list. A device already listed keeps its status: the manager applies status changes
     * as its connection reports them, and a status set with [updateDeviceState] must survive the list arriving
     * again. A new device takes its connection's status.
     */
    private fun mergeDeviceListState(newDeviceList: List<Device>, preference: ConnectionPreference) {
        val statusByMac = synchronized(lock) {
            for (device in newDeviceList) {
                val session = sessions[device.macAddress] ?: continue
                if (device.lastSeen > session.lastSeenPersisted) {
                    session.lastSeenPersisted = device.lastSeen
                }
            }
            sessions.mapValues { (_, session) -> session.connection.status.value }
        }
        _allDevicesWithState.update { currentList ->
            val currentMap = currentList.associateBy { it.device.macAddress }
            newDeviceList.map { device ->
                val current = currentMap[device.macAddress]
                if (current != null) {
                    val effectiveLastSeen = maxOf(current.device.lastSeen, device.lastSeen)
                    val effectiveDevice = device.copy(lastSeen = effectiveLastSeen)
                    val updateTag = if (effectiveDevice.skipUpdateTag.isNotEmpty() &&
                        effectiveDevice.skipUpdateTag == current.updateVersionTag
                    ) {
                        null
                    } else {
                        current.updateVersionTag
                    }

                    current.copy(
                        device = effectiveDevice,
                        updateVersionTag = updateTag,
                        connectionPreference = preference.forDevice(device),
                    )
                } else {
                    DeviceWithState(
                        device = device,
                        stateInfo = null,
                        websocketStatus = statusByMac[device.macAddress] ?: WebsocketStatus.DISCONNECTED,
                        connectionPreference = preference.forDevice(device),
                    )
                }
            }
        }
    }

    private fun recheckModifiedDevicesAsync(
        newDeviceList: List<Device>,
        previousStateMap: Map<String, DeviceWithState>,
    ) {
        for (device in newDeviceList) {
            val previous = previousStateMap[device.macAddress]
            val stateInfo = previous?.stateInfo
            if (previous == null || stateInfo == null) {
                continue
            }
            val mac = device.macAddress

            val branchChanged = device.branch != previous.device.branch
            val repoChanged = device.repositoryId != previous.device.repositoryId
            val unskipped = device.skipUpdateTag.isEmpty() && previous.device.skipUpdateTag.isNotEmpty()
            if (branchChanged || repoChanged || unskipped) {
                scheduleModifiedUpdateCheck(mac, device, previous, stateInfo)
            }
        }
    }

    private fun scheduleModifiedUpdateCheck(
        mac: String,
        device: Device,
        previous: DeviceWithState,
        stateInfo: DeviceStateInfo,
    ) {
        synchronized(lock) {
            val session = sessions[mac] ?: return
            session.nextUpdateCheckAt = 0L
            session.updateCheckJob?.cancel()
            session.updateCheckJob = managerScope.launch {
                val newTag = determineUpdateTag(
                    current = previous,
                    deviceToUse = device,
                    stateInfo = stateInfo,
                    mac = mac,
                    now = timeProvider(),
                )
                val tag = if (device.skipUpdateTag.isNotEmpty() && device.skipUpdateTag == newTag) {
                    null
                } else {
                    newTag
                }
                updateDevice(mac) { current ->
                    current.copy(updateVersionTag = tag)
                }
            }
        }
    }

    private fun startObservingConnection(mac: String, connection: DeviceConnection) {
        val job = managerScope.launch {
            launch {
                connection.status.collect { status ->
                    onConnectionStatusChanged(mac, connection, status)
                }
            }
            launch {
                connection.link.collect { link ->
                    if (synchronized(lock) { sessions[mac]?.connection === connection }) {
                        updateDevice(mac) { it.copy(link = link) }
                    }
                }
            }
            launch {
                connection.incomingStateInfo.collect { stateInfo ->
                    runCatchingNonCancellation({ "Error processing frame for $mac" }) {
                        onIncomingStateInfo(mac, connection, stateInfo)
                    }
                }
            }
        }
        synchronized(lock) {
            val session = sessions[mac]
            if (session != null && session.connection === connection) {
                session.connectionJob?.cancel()
                session.connectionJob = job
            } else {
                job.cancel()
            }
        }
    }

    private inline fun updateDevice(mac: String, crossinline transform: (DeviceWithState) -> DeviceWithState) {
        _allDevicesWithState.update { list ->
            list.map { if (it.device.macAddress == mac) transform(it) else it }
        }
    }

    private inline fun <T> runCatchingNonCancellation(errorMessage: () -> String, block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        logger.e(e) { errorMessage() }
        null
    }

    private fun onConnectionStatusChanged(mac: String, connection: DeviceConnection, status: WebsocketStatus) {
        if (synchronized(lock) { sessions[mac]?.connection !== connection }) return
        updateDevice(mac) {
            it.copy(websocketStatus = status, broadcast = it.broadcast.takeIf { status != WebsocketStatus.CONNECTED })
        }
    }

    private suspend fun onIncomingStateInfo(mac: String, connection: DeviceConnection, received: DeviceStateInfo) {
        if (synchronized(lock) { sessions[mac]?.connection !== connection }) return
        val isOverBle = connection.link.value.transport == DeviceTransport.BLE
        if (!isOverBle) pendingChanges.forget(mac)
        val stateInfo = pendingChanges.applyTo(mac, received)
        val now = timeProvider()
        val current = _allDevicesWithState.value.firstOrNull { it.device.macAddress == mac } ?: return
        val currentDevice = current.device

        // 1. Targeted column writes if metadata changed. Only auto-update repositoryId when info
        //    explicitly carries one so legacy/fork builds omitting `repo` keep the user's source.
        val name = stateInfo.info.name
        val branch = inferBranch(currentDevice.branch, stateInfo.info.version)
        val resolvedRepoId = stateInfo.info.explicitRepository()?.let { explicitRepo ->
            resolveRepositoryIdSafe(explicitRepo, currentDevice.repositoryId)
        }
        val repoId = resolvedRepoId ?: currentDevice.repositoryId
        persistMetadataChanges(mac, currentDevice, name, branch, repoId)
        if (isOverBle) learnAddress(mac, currentDevice.address, stateInfo.info.ipAddress)

        // 2. Throttled lastSeen persistence
        persistThrottledLastSeen(mac, now)

        // 3. Determine software update tag
        val updatedDevice = currentDevice.copy(
            originalName = if (name.isNotBlank()) name else currentDevice.originalName,
            branch = branch,
            repositoryId = repoId,
            lastSeen = now,
        )
        val updateTag = determineUpdateTag(current, updatedDevice, stateInfo, mac, now)

        // 4. Update in-memory state
        updateInMemoryState(mac, updatedDevice, stateInfo, updateTag)
    }

    private suspend fun resolveRepositoryIdSafe(repoStr: String, fallback: Long): Long {
        synchronized(lock) { resolvedRepositoryIds[repoStr] }?.let { return it }
        return runCatchingNonCancellation({ "Failed to resolve repository ID for $repoStr" }) {
            val resolved = repositoryIdResolver.getOrCreateRepositoryId(repoStr)
            synchronized(lock) {
                resolvedRepositoryIds[repoStr] = resolved
            }
            resolved
        } ?: fallback
    }

    private suspend fun persistMetadataChanges(
        mac: String,
        currentDevice: Device,
        name: String,
        branch: Branch,
        repoId: Long,
    ) {
        if (name.isNotBlank() && name != currentDevice.originalName) {
            runCatchingNonCancellation({ "Failed to update originalName for $mac" }) {
                store.updateOriginalName(mac, name)
            }
        }

        if (branch != currentDevice.branch) {
            runCatchingNonCancellation({ "Failed to update branch for $mac" }) {
                store.updateBranch(mac, branch)
            }
        }

        if (repoId != currentDevice.repositoryId) {
            runCatchingNonCancellation({ "Failed to update repositoryId for $mac" }) {
                store.updateRepositoryId(mac, repoId)
            }
        }
    }

    /**
     * Saves the IP a board reports over BLE when the device has no address yet, or an IP that changed (so Wi-Fi is
     * tried at the right address). Host names and URLs set by the user are kept. Over Wi-Fi, the reported IP isn't
     * used: the device may be reached through another address (e.g. a forwarded port).
     */
    private suspend fun learnAddress(mac: String, address: String, reportedIp: String?) {
        // The board reports "" while it isn't connected to Wi-Fi
        val ip = reportedIp?.takeIf { it.isIpAddress() } ?: return
        if (ip == address || (address.isNotEmpty() && !address.isIpAddress())) return
        logger.i { "Board $mac reported its IP over BLE: $ip" }
        runCatchingNonCancellation({ "Failed to update address for $mac" }) {
            store.updateAddress(mac, ip)
        }
    }

    private suspend fun persistThrottledLastSeen(mac: String, now: Long) {
        val shouldPersist = synchronized(lock) {
            val session = sessions[mac] ?: return
            if (now - session.lastSeenPersisted >= config.lastSeenPersistIntervalMs) {
                session.lastSeenPersisted = now
                true
            } else {
                false
            }
        }
        if (shouldPersist) {
            runCatchingNonCancellation({ "Failed to update lastSeen for $mac" }) {
                store.updateLastSeen(mac, now)
            }
        }
    }

    private fun updateInMemoryState(
        mac: String,
        updatedDevice: Device,
        stateInfo: DeviceStateInfo,
        updateTag: String?,
    ) {
        updateDevice(mac) { item ->
            val mergedDevice = item.device.copy(
                originalName = updatedDevice.originalName,
                branch = if (item.device.branch == Branch.UNKNOWN) updatedDevice.branch else item.device.branch,
                repositoryId = updatedDevice.repositoryId,
                lastSeen = maxOf(item.device.lastSeen, updatedDevice.lastSeen),
            )
            val finalTag = if (mergedDevice.skipUpdateTag.isNotEmpty() &&
                mergedDevice.skipUpdateTag == updateTag
            ) {
                null
            } else {
                updateTag
            }
            item.copy(
                device = mergedDevice,
                stateInfo = stateInfo,
                updateVersionTag = finalTag,
            )
        }
    }

    private suspend fun determineUpdateTag(
        current: DeviceWithState,
        deviceToUse: Device,
        stateInfo: DeviceStateInfo,
        mac: String,
        now: Long,
    ): String? {
        val metadataChanged = hasMetadataChanged(current, deviceToUse, stateInfo)
        val shouldSkipCheck = synchronized(lock) {
            val session = sessions[mac] ?: return current.updateVersionTag
            if (!metadataChanged && now < session.nextUpdateCheckAt) {
                true
            } else {
                session.nextUpdateCheckAt = now + config.updateCheckRetryIntervalMs
                false
            }
        }

        if (shouldSkipCheck) {
            return current.updateVersionTag
        }

        var checkSucceeded = false
        val resolvedTag = runCatchingNonCancellation({ "Failed to check update for $mac" }) {
            val tag = updateTagResolver.checkForUpdate(deviceToUse, stateInfo)
            synchronized(lock) {
                sessions[mac]?.nextUpdateCheckAt = now + config.updateCheckCacheTtlMs
            }
            checkSucceeded = true
            tag
        }
        return if (checkSucceeded) resolvedTag else current.updateVersionTag
    }

    fun refreshOfflineDevices() {
        if (_isPaused.value) return
        val offline = synchronized(lock) {
            sessions.values.map { it.connection }.filter { it.status.value == WebsocketStatus.DISCONNECTED }
        }
        offline.forEach { it.connect() }
    }

    /**
     * Invalidates cached update-check timestamps and re-evaluates update availability
     * for all devices that currently have state info.
     *
     * Call this after refreshing release metadata from GitHub so connected devices
     * immediately reflect newly downloaded releases.
     */
    fun recheckUpdates() {
        val currentDevices = _allDevicesWithState.value
        for (item in currentDevices) {
            val stateInfo = item.stateInfo ?: continue
            scheduleModifiedUpdateCheck(
                mac = item.device.macAddress,
                device = item.device,
                previous = item,
                stateInfo = stateInfo,
            )
        }
    }

    fun onBackground() {
        managerScope.launch(ioDispatcher) {
            flushLastSeen()
        }
        synchronized(lock) {
            pauseJob?.cancel()
            pauseJob = managerScope.launch {
                delay(config.backgroundPauseDelayMs)
                runningBleRequests.first { it == 0 } // E.g. a firmware update
                val connections = synchronized(lock) {
                    if (!isActive) return@launch
                    _isPaused.value = true
                    sessions.values.map { it.connection }
                }
                connections.forEach { it.pause() }
            }
        }
    }

    fun onForeground() {
        val connectionsToResume = synchronized(lock) {
            pauseJob?.cancel()
            pauseJob = null
            if (_isPaused.value) {
                _isPaused.value = false
                sessions.values.map { it.connection }
            } else {
                emptyList()
            }
        }
        connectionsToResume.forEach { it.resume() }
    }

    fun onPause() = onBackground()

    fun onResume() = onForeground()

    suspend fun flushLastSeen() {
        val currentDevices = _allDevicesWithState.value
        val toPersist: List<Pair<String, Long>> = synchronized(lock) {
            currentDevices.mapNotNull { item ->
                val mac = item.device.macAddress
                val session = sessions[mac] ?: return@mapNotNull null
                val currentLastSeen = item.device.lastSeen
                if (currentLastSeen > session.lastSeenPersisted) {
                    session.lastSeenPersisted = currentLastSeen
                    mac to currentLastSeen
                } else {
                    null
                }
            }
        }
        for ((mac, lastSeen) in toPersist) {
            runCatchingNonCancellation({ "Failed to flush lastSeen for $mac" }) {
                store.updateLastSeen(mac, lastSeen)
            }
        }
    }

    suspend fun deleteDevice(device: Device) {
        val connection = synchronized(lock) {
            removeTrackedDeviceLocked(device.macAddress)
        }
        connection?.destroy()
        store.delete(device)
    }

    /**
     * A BLE scan saw the board with [bleId]: its [broadcast] is shown while the device isn't connected, and the
     * device's connection is told ([DeviceConnection.onBleSeenNearby]), also when BLE is preferred to its Wi-Fi.
     *
     * @param broadcast Null when only the first of the board's two packets was received. That is ignored: it doesn't
     *   tell whether another phone is connected to the board.
     */
    fun onBleSeenNearby(bleId: String, broadcast: BleBroadcast?) {
        if (broadcast == null) return
        val (mac, session) = synchronized(lock) {
            sessions.entries.firstOrNull { it.value.bleId.equals(bleId, ignoreCase = true) }?.toPair()
        } ?: return
        val connection = session.connection
        if (!isWaitingForBle(connection.status.value, connection.link.value, session.preference)) return
        val isBusy = broadcasts.onSeen(mac, broadcast, connection.isConnectingOverBle)
        connection.onBleSeenNearby(isBusy, broadcast.hasWifi)
    }

    /**
     * Sends a request to a device over BLE (see [DeviceConnection.requestOverBle]), e.g. for its web page.
     *
     * @param mac The device's MAC address ([Device.macAddress]).
     * @return the answer, or null when the device isn't known or isn't connected over BLE right now.
     */
    suspend fun requestOverBle(
        mac: String,
        data: ByteArray,
        timeout: Duration = BleConnection.DEFAULT_REQUEST_TIMEOUT,
        onProgress: (Int) -> Unit = {},
    ): BleMessage? {
        val connection = synchronized(lock) { sessions[mac]?.connection } ?: return null
        return runningBleRequests.countWhile {
            bleUsers.use(mac) { connection.requestOverBle(data, timeout, onProgress) }
        }
    }

    /**
     * The updates a device's board sends over BLE (see [DeviceConnection.bleUpdates]), e.g. for its web page.
     *
     * @param mac The device's MAC address ([Device.macAddress]).
     */
    fun bleUpdates(mac: String): Flow<BleMessage> = flow {
        synchronized(lock) { sessions[mac]?.connection }?.let { emitAll(it.bleUpdates) }
    }

    /**
     * For tests and previews: sets a device's state, and stops applying what its connection reports (which
     * would otherwise overwrite it, e.g. a connection's first "disconnected" arriving after this call).
     */
    fun updateDeviceState(deviceWithState: DeviceWithState) {
        val mac = deviceWithState.device.macAddress
        synchronized(lock) {
            sessions[mac]?.let {
                it.connectionJob?.cancel()
                it.connectionJob = null
            }
        }
        updateDevice(mac) { deviceWithState }
    }

    /**
     * Updates the cached [DeviceStateInfo] version, clears `skipUpdateTag` and pending
     * [DeviceWithState.updateVersionTag], and optionally updates [repositoryId] and
     * [repositoryOwnerAndRepo] when switching update sources.
     */
    fun markUpdateInstalled(
        macAddress: String,
        installedVersionTag: String,
        repositoryId: Long? = null,
        repositoryOwnerAndRepo: String? = null,
    ) {
        val cleanedVersion = Version.normalizeTagOrVersion(installedVersionTag)
        synchronized(lock) {
            sessions[macAddress]?.let { session ->
                session.nextUpdateCheckAt = 0L
                session.updateCheckJob?.cancel()
                session.updateCheckJob = null
            }
        }
        updateDevice(macAddress) { current ->
            val updatedDevice = current.device.copy(
                repositoryId = repositoryId ?: current.device.repositoryId,
                skipUpdateTag = "",
            )
            val updatedStateInfo = current.stateInfo?.withInstalledFirmware(
                newVersion = cleanedVersion,
                repositoryOwnerAndRepo = repositoryOwnerAndRepo,
            )
            current.copy(
                device = updatedDevice,
                stateInfo = updatedStateInfo,
                updateVersionTag = null,
            )
        }
    }

    /**
     * Persists updated firmware metadata (`repositoryId` when switching sources and clearing
     * `skipUpdateTag`) and synchronizes in-memory [DeviceWithState] after an OTA flash succeeds.
     *
     * @return The resolved `owner/repo` string for the installed release's repository, or `null`
     *   if lookup failed.
     */
    suspend fun completeFirmwareInstall(
        device: Device,
        installedVersion: Version,
        repositoryDao: RepositoryDao,
    ): String? = withContext(NonCancellable + ioDispatcher) {
        val mac = device.macAddress
        val targetRepoId = installedVersion.repositoryId
        val resolvedOwnerAndRepo = runCatchingNonCancellation({ "Failed to resolve repository $targetRepoId" }) {
            repositoryDao.getRepositoryById(targetRepoId)?.ownerAndRepo
        }

        // Apply in-memory before SQLite writes so Room re-emissions see the updated metadata and do
        // not re-evaluate update availability against the prior firmware.
        markUpdateInstalled(mac, installedVersion.tagName, targetRepoId, resolvedOwnerAndRepo)
        if (targetRepoId != device.repositoryId) {
            runCatchingNonCancellation({ "Failed to update repositoryId after install for $mac" }) {
                store.updateRepositoryId(mac, targetRepoId)
            }
        }
        if (device.skipUpdateTag.isNotEmpty()) {
            runCatchingNonCancellation({ "Failed to clear skipUpdateTag after install for $mac" }) {
                store.updateSkipUpdateTag(mac, "")
            }
        }
        resolvedOwnerAndRepo
    }

    suspend fun setBrightness(macAddress: String, brightness: Int): Boolean =
        sendState(macAddress, State(brightness = brightness))

    suspend fun setPower(macAddress: String, isOn: Boolean): Boolean = sendState(macAddress, State(isOn = isOn))

    suspend fun sendState(macAddress: String, patch: State): Boolean {
        val connection = synchronized(lock) { sessions[macAddress]?.connection } ?: return false

        val previousList = _allDevicesWithState.getAndUpdate { list ->
            list.map { if (it.device.macAddress == macAddress) it.patched(patch) else it }
        }
        val previous = previousList.firstOrNull { it.device.macAddress == macAddress } ?: return false

        return pendingChanges.during(
            macAddress,
            patch,
            isOverBle = { connection.link.value.transport == DeviceTransport.BLE },
            onRefused = { reported ->
                val latest = previous.copy(stateInfo = reported ?: previous.stateInfo)
                updateDevice(macAddress) { it.rolledBack(patch, latest) }
            },
        ) { bleUsers.use(macAddress) { connection.sendState(patch) } }
    }

    fun destroy() {
        managerScope.cancel()
        val toDestroy = synchronized(lock) {
            pauseJob = null
            resolvedRepositoryIds.clear()
            val connections = sessions.values.map { it.connection }
            sessions.clear()
            connections
        }
        toDestroy.forEach { it.destroy() }
    }
}

/** A listed device's connection, and what the manager keeps about it. */
private class DeviceSession(
    var address: String,
    var bleId: String?,
    var preference: ConnectionPreference,
    var connection: DeviceConnection,
    var lastSeenPersisted: Long,
) {
    var connectionJob: Job? = null
    var updateCheckJob: Job? = null
    var nextUpdateCheckAt: Long = 0L

    fun isFor(device: Device, preference: ConnectionPreference): Boolean =
        address == device.address && bleId == device.bleId && this.preference == preference

    fun replaceConnection(connection: DeviceConnection, device: Device, preference: ConnectionPreference) {
        connectionJob?.cancel()
        connectionJob = null
        address = device.address
        bleId = device.bleId
        this.preference = preference
        this.connection = connection
    }

    fun cancelJobs() {
        connectionJob?.cancel()
        updateCheckJob?.cancel()
    }
}

private fun inferBranch(currentBranch: Branch, version: String?): Branch {
    if (currentBranch != Branch.UNKNOWN || version.isNullOrBlank()) {
        return currentBranch
    }
    return if (version.contains("-b")) Branch.BETA else Branch.STABLE
}

private fun hasMetadataChanged(current: DeviceWithState, deviceToUse: Device, stateInfo: DeviceStateInfo): Boolean {
    val oldStateInfo = current.stateInfo ?: return true
    val info = stateInfo.info
    val oldInfo = oldStateInfo.info

    val firmwareChanged = oldInfo.version != info.version ||
        oldInfo.options != info.options ||
        oldInfo.repository != info.repository
    val hardwareChanged = oldInfo.brand != info.brand ||
        oldInfo.product != info.product
    val settingsChanged = current.device.branch != deviceToUse.branch ||
        current.device.repositoryId != deviceToUse.repositoryId ||
        current.device.skipUpdateTag != deviceToUse.skipUpdateTag

    return firmwareChanged || hardwareChanged || settingsChanged
}

/** Counts [block] in this number while it runs. */
private inline fun <T> MutableStateFlow<Int>.countWhile(block: () -> T): T {
    update { it + 1 }
    return try {
        block()
    } finally {
        update { it - 1 }
    }
}

/** The last state received, as the board will broadcast it. */
private fun DeviceWithState.lastStateAsBroadcast(): BleBroadcast? =
    stateInfo?.let { BleBroadcast.of(it.state, rssi = link.bleRssi ?: BleBroadcast.UNKNOWN_RSSI) }

private fun DeviceWithState.patched(patch: State): DeviceWithState = copy(
    stateInfo = stateInfo?.let { it.copy(state = applyPatch(it.state, patch)) },
    broadcast = broadcast?.with(patch),
)

private fun DeviceWithState.rolledBack(patch: State, previous: DeviceWithState): DeviceWithState = copy(
    stateInfo = stateInfo?.let { info ->
        previous.stateInfo?.let { info.copy(state = rollbackPatch(info.state, patch, it.state)) } ?: info
    },
    broadcast = broadcast?.let { previous.broadcast ?: it },
)

private fun <T> rollbackField(current: T?, patch: T?, previous: T?): T? =
    if (patch != null && current == patch) previous else current

private fun rollbackPatch(current: State, patch: State, previous: State): State = current.copy(
    isOn = rollbackField(current.isOn, patch.isOn, previous.isOn),
    brightness = rollbackField(current.brightness, patch.brightness, previous.brightness),
    transition = rollbackField(current.transition, patch.transition, previous.transition),
    selectedPresetId = rollbackField(current.selectedPresetId, patch.selectedPresetId, previous.selectedPresetId),
    selectedPlaylistId = rollbackField(
        current.selectedPlaylistId,
        patch.selectedPlaylistId,
        previous.selectedPlaylistId,
    ),
    nightlight = rollbackField(current.nightlight, patch.nightlight, previous.nightlight),
    liveDataOverride = rollbackField(current.liveDataOverride, patch.liveDataOverride, previous.liveDataOverride),
    mainSegment = rollbackField(current.mainSegment, patch.mainSegment, previous.mainSegment),
    segment = rollbackField(current.segment, patch.segment, previous.segment),
)
