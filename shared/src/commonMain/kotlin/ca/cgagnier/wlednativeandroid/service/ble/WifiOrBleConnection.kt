package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val logger = Logger.withTag("WifiOrBleConnection")

/**
 * Makes [WifiOrBleConnection]s for devices paired over BLE; other devices get a plain Wi-Fi connection.
 *
 * @param wifi Makes the Wi-Fi (WebSocket) connections.
 */
class WifiOrBleConnectionFactory(
    private val wifi: DeviceConnectionFactory,
    private val ble: BleConnectionFactory,
    private val json: Json,
    private val config: WifiOrBleConfig = WifiOrBleConfig(),
) : DeviceConnectionFactory {
    override fun createConnection(
        address: String,
        bleId: String?,
        scope: CoroutineScope,
        preference: ConnectionPreference,
    ): DeviceConnection {
        if (bleId.isNullOrEmpty()) return wifi.createConnection(address, null, scope, preference)
        val canUseWifi = address.isNotEmpty() && preference != ConnectionPreference.BluetoothOnly
        return WifiOrBleConnection(
            wifi = if (canUseWifi) wifi.createConnection(address, null, scope, preference) else null,
            ble = ble.create(bleId, scope),
            json = json,
            scope = scope,
            config = config,
            isBlePreferred = preference == ConnectionPreference.PreferBluetooth,
        )
    }
}

/**
 * @property wifiAttemptsBeforeBle Failed Wi-Fi attempts in a row before falling back to BLE.
 * @property bleRetryDelay Longest wait between BLE connection attempts while Wi-Fi stays unreachable. The first ones
 *   follow quickly: on Android, an attempt sometimes fails at once although the board is in range.
 * @property bleHeadStart With BLE preferred: how long BLE may take to reach the board before Wi-Fi is used.
 * @property rssiInterval How often the BLE signal strength is read while connected over BLE.
 */
data class WifiOrBleConfig(
    val wifiAttemptsBeforeBle: Int = 2,
    val bleRetryDelay: Duration = 15.seconds,
    val rssiInterval: Duration = 5.seconds,
    val bleHeadStart: Duration = 10.seconds,
)

/**
 * Reaches a device over Wi-Fi first and over BLE when Wi-Fi can't, or the other way around ([isBlePreferred]).
 *
 * BLE is only used while something needs it ([setBleWanted]):
 * - With an address and a BLE id: Wi-Fi is tried; BLE connects as soon as a scan sees the board ([onBleSeenNearby]),
 *   or after [WifiOrBleConfig.wifiAttemptsBeforeBle] failed Wi-Fi attempts in a row. Wi-Fi keeps retrying meanwhile,
 *   and BLE is dropped as soon as Wi-Fi connects (the board only accepts one BLE connection, so it isn't held longer
 *   than needed). What the board says about its own Wi-Fi decides when Wi-Fi is tried ([WifiRetries]).
 * - With [isBlePreferred]: Wi-Fi is held back while a scan sees the board or BLE is connected ([WifiFallback]). It is
 *   used when the board isn't seen, or BLE doesn't connect, for [WifiOrBleConfig.bleHeadStart], and right away when
 *   BLE can't be used (another phone is connected, or the board refuses). Once nothing needs BLE, seeing the board
 *   again ends the use of Wi-Fi; an open page stays on it.
 * - Without an address (paired over BLE, IP not known yet): BLE only.
 * - Without a BLE id: Wi-Fi only.
 *
 * After the board refuses BLE ([ConnectionLink.needsRePairing]), BLE is only tried again on [connect] (e.g. a
 * refresh) or the next time it is needed: every attempt makes the phone ask to pair, so it isn't retried on its own.
 *
 * While another phone is connected to the board ([onBleSeenNearby]), BLE isn't tried.
 *
 * The [link] stays on BLE when BLE is lost or dropped by [pause], until Wi-Fi connects: an open device page stays
 * instead of reloading over Wi-Fi. [resume] reconnects BLE right away when it was in use, instead of waiting for Wi-Fi
 * to fail again.
 *
 * Over BLE, the device's state and info come from `GET /json/si` once connected; after that, the board's SI pushes
 * carry both, like the Wi-Fi WebSocket.
 *
 * @param wifi The Wi-Fi connection, or null when the device has no address.
 * @param ble The BLE connection, or null when the device was never paired over BLE.
 * @param isBlePreferred Wi-Fi is only used while BLE can't reach the device.
 */
class WifiOrBleConnection(
    private val wifi: DeviceConnection?,
    private val ble: BleConnection?,
    private val json: Json,
    scope: CoroutineScope,
    private val config: WifiOrBleConfig = WifiOrBleConfig(),
    isBlePreferred: Boolean = false,
) : DeviceConnection {

    private val parentScope = scope
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val scope = CoroutineScope(scope.coroutineContext + job)
    private val lock = SynchronizedObject()
    private var bleJob: Job? = null
    private var isPaused = false
    private var resumeOverBle = false
    private var isDestroyed = false
    private var isBleWanted = false

    /** The board refused the last BLE connection ([ConnectionLink.needsRePairing] ends when Wi-Fi connects). */
    private var isBleRefused = false

    /** Whether another phone is connected to the board; null: the board wasn't seen. */
    private var isBusy: Boolean? = null

    /** Null unless BLE is preferred. */
    private val wifiFallback =
        if (wifi != null && isBlePreferred) WifiFallback(wifi, this.scope, config.bleHeadStart) else null

    /** Null if BLE is preferred: Wi-Fi is held back anyway then. */
    private val wifiRetries = if (wifi != null && ble != null &&
        !isBlePreferred
    ) {
        WifiRetries(wifi, this.scope)
    } else {
        null
    }

    private val bleStatus = MutableStateFlow(WebsocketStatus.DISCONNECTED)

    override val status: StateFlow<WebsocketStatus> =
        combine(wifi?.status ?: flowOf(WebsocketStatus.DISCONNECTED), bleStatus, ::combinedStatus)
            .stateIn(this.scope, SharingStarted.Eagerly, WebsocketStatus.DISCONNECTED)

    private val _incomingStateInfo = MutableSharedFlow<DeviceStateInfo>(extraBufferCapacity = STATE_BUFFER)
    override val incomingStateInfo: SharedFlow<DeviceStateInfo> = _incomingStateInfo.asSharedFlow()

    override val failedConnectAttempts: StateFlow<Int> = wifi?.failedConnectAttempts ?: MutableStateFlow(0)

    /** The state and info read on connecting over BLE: the board only pushes what changes after that. */
    private val connectedStates = MutableSharedFlow<BleMessage>(extraBufferCapacity = 1)

    override val bleUpdates: Flow<BleMessage> get() = ble?.siMessages?.let { merge(connectedStates, it) } ?: emptyFlow()

    private val _link = MutableStateFlow(ConnectionLink())
    override val link: StateFlow<ConnectionLink> = _link.asStateFlow()

    init {
        if (wifi != null) {
            this.scope.launch { wifi.incomingStateInfo.collect { _incomingStateInfo.emit(it) } }
            if (ble != null) watchWifi(wifi)
        }
    }

    private fun watchWifi(wifi: DeviceConnection) {
        scope.launch {
            wifi.status.collect { status ->
                if (status == WebsocketStatus.CONNECTED) {
                    logger.d { "Wi-Fi connected to ${ble?.bleId}; BLE not needed" }
                    stopBle()
                    _link.value = ConnectionLink()
                }
            }
        }
        scope.launch {
            wifi.failedConnectAttempts.collect {
                if (isWifiUnreachable) startBle()
            }
        }
    }

    override fun connect() {
        wifiRetries?.setStarted(true)
        if (wifiFallback != null) wifiFallback.start() else wifi?.connect()
        if (isWifiUnreachable) startBle(isAskedFor = true)
    }

    /** With BLE preferred, a board is only tried once it was seen: another phone may be connected to it. */
    private val isWifiUnreachable: Boolean
        get() = wifi == null ||
            (wifiFallback == null && wifi.failedConnectAttempts.value >= config.wifiAttemptsBeforeBle)

    override fun setBleWanted(isWanted: Boolean) {
        val isNearby = synchronized(lock) {
            isBleWanted = isWanted
            isBusy == false
        }
        if (isWanted) {
            if (status.value != WebsocketStatus.CONNECTED &&
                (isNearby || isWifiUnreachable)
            ) {
                startBle(isAskedFor = true)
            }
            wifiFallback?.useLater()
        } else {
            stopBle()
            wifiFallback?.useLater()
            _link.update { ConnectionLink(needsRePairing = it.needsRePairing) }
        }
    }

    override fun pause() {
        synchronized(lock) {
            isPaused = true
            isBusy = null // No longer known: nothing scans meanwhile
            resumeOverBle = bleJob?.isActive == true // connected or connecting over BLE
        }
        wifiRetries?.setStarted(false)
        if (wifiFallback != null) wifiFallback.stop() else wifi?.pause()
        stopBle()
    }

    override fun resume() {
        val overBle = synchronized(lock) {
            isPaused = false
            resumeOverBle.also { resumeOverBle = false }
        }
        wifiRetries?.setStarted(true)
        // Wi-Fi is tried meanwhile: BLE is dropped again as soon as it connects
        if (wifiFallback != null) wifiFallback.start() else wifi?.resume()
        if (wifi == null || (overBle && wifiFallback == null)) startBle()
    }

    override fun destroy() {
        synchronized(lock) { isDestroyed = true }
        wifiRetries?.setStarted(false)
        wifi?.destroy()
        stopBle()
        job.cancel()
    }

    override suspend fun sendState(state: State): Boolean {
        if (ble != null && synchronized(lock) { isBusy == false }) awaitConnected()
        if (wifi != null && wifi.status.value == WebsocketStatus.CONNECTED) return wifi.sendState(state)
        if (ble != null && bleStatus.value == WebsocketStatus.CONNECTED) {
            val patch = json.encodeToString(State.serializer(), state)
            return ble.request("$STATE_PATCH_REQUEST\n$patch")?.isOk == true
        }
        return wifi?.sendState(state) ?: false
    }

    /** Also between two attempts. */
    override val isConnectingOverBle: Boolean
        get() = synchronized(lock) { bleJob?.isActive == true } && bleStatus.value != WebsocketStatus.CONNECTED

    /**
     * Started alongside Wi-Fi, which still wins unless BLE is preferred: a board out of range isn't tried (an attempt
     * takes ~30 s to fail).
     */
    override fun onBleSeenNearby(isBusy: Boolean, hasWifi: Boolean?) {
        val isConnected = if (wifiFallback == null) status.value else bleStatus.value
        if (isConnected == WebsocketStatus.CONNECTED) return
        if (hasWifi != null) wifiRetries?.onBroadcast(hasWifi)
        val isBleEnough = synchronized(lock) {
            this.isBusy = isBusy
            !isBusy && !isBleWanted && !isBleRefused
        }
        when {
            isBusy -> {
                stopBle()
                wifiFallback?.useNow()
            }

            isBleEnough -> {
                wifiFallback?.holdBack()
                wifiFallback?.useLater()
            }

            status.value != WebsocketStatus.CONNECTED -> startBle()
        }
    }

    override suspend fun requestOverBle(data: ByteArray, timeout: Duration, onProgress: (Int) -> Unit): BleMessage? {
        if (ble == null) return null
        // The board may only be being connected, for this request or again after a pause: e.g. a page uploads a file as
        // soon as the phone's file picker, which paused the app, has closed
        awaitConnected()
        if (bleStatus.value != WebsocketStatus.CONNECTED) return null
        return ble.request(data, timeout, onProgress)
    }

    private suspend fun awaitConnected() {
        withTimeoutOrNull(RECONNECT_TIMEOUT) { status.first { it == WebsocketStatus.CONNECTED } }
    }

    /** @param isAskedFor By the user: also tried when the board needs pairing again. */
    private fun startBle(isAskedFor: Boolean = false) {
        val connection = ble ?: return
        if (!isAskedFor && _link.value.needsRePairing) return
        synchronized(lock) {
            if (!isBleWanted || isBusy == true) return
            if (isPaused || isDestroyed || bleJob?.isActive == true) return
            bleJob = scope.launch { runBle(connection) }
        }
    }

    private fun stopBle() {
        val connection = ble ?: return
        val running = synchronized(lock) { bleJob.also { bleJob = null } } ?: return
        running.cancel()
        bleStatus.value = WebsocketStatus.DISCONNECTED
        // Same dispatcher, but not cancelled with this connection: it must also run when the connection is destroyed
        parentScope.launch(NonCancellable) { connection.disconnect() }
    }

    /** Connects over BLE and serves the device until the link drops, retrying while Wi-Fi stays unreachable. */
    private suspend fun runBle(connection: BleConnection) {
        var retryDelay = FIRST_BLE_RETRY_DELAY
        try {
            while (true) {
                bleStatus.value = WebsocketStatus.CONNECTING
                when (connection.connect()) {
                    BleStatus.CONNECTED -> {
                        synchronized(lock) { isBleRefused = false }
                        _link.update { it.copy(needsRePairing = false) }
                        retryDelay = FIRST_BLE_RETRY_DELAY
                        serveBle(connection)
                    }

                    BleStatus.NOT_PAIRED -> {
                        logger.i { "${connection.bleId} needs to be paired again" }
                        synchronized(lock) { isBleRefused = true }
                        _link.value = ConnectionLink(needsRePairing = true)
                        wifiFallback?.useNow()
                        return
                    }

                    else -> Unit
                }
                bleStatus.value = WebsocketStatus.DISCONNECTED
                delay(retryDelay)
                retryDelay = minOf(retryDelay * 2, config.bleRetryDelay)
            }
        } finally {
            bleStatus.value = WebsocketStatus.DISCONNECTED
        }
    }

    private suspend fun serveBle(connection: BleConnection) = coroutineScope {
        // Pushes count once the state and info below went out (with the BLE link set): ignored before that
        val ready = MutableStateFlow(false)
        val pushes = launch {
            connection.siMessages.collect { message ->
                if (!ready.value) return@collect
                decodeOrNull(message, DeviceStateInfo.serializer())?.let {
                    wifiRetries?.onInfo(it.info.ipAddress)
                    _incomingStateInfo.emit(it)
                }
            }
        }
        val answer = connection.request(STATE_INFO_REQUEST)
        val stateInfo = answer?.let { decodeOrNull(it, DeviceStateInfo.serializer()) }
        if (stateInfo == null) {
            logger.w { "${connection.bleId} didn't send its state and info" }
            pushes.cancel()
            withContext(NonCancellable) { connection.disconnect() }
            return@coroutineScope
        }
        // Before the state: whoever receives it can tell it came over BLE
        _link.value = ConnectionLink(transport = DeviceTransport.BLE, bleRssi = connection.rssi())
        bleStatus.value = WebsocketStatus.CONNECTED
        wifiFallback?.holdBack()
        wifiRetries?.onBleConnected()
        wifiRetries?.onInfo(stateInfo.info.ipAddress)
        _incomingStateInfo.emit(stateInfo)
        // An open page shows it too: it may have been released meanwhile (e.g. idle) and missed changes
        answer?.let { connectedStates.tryEmit(it) }
        ready.value = true
        val signal = launch {
            while (true) {
                delay(config.rssiInterval)
                connection.rssi()?.let { rssi -> _link.update { it.copy(bleRssi = rssi) } }
            }
        }
        try {
            connection.status.first { it != BleStatus.CONNECTED }
        } finally {
            wifiRetries?.onBleDisconnected()
        }
        logger.i { "BLE link to ${connection.bleId} lost" }
        signal.cancel()
        pushes.cancel()
        _link.update { it.copy(bleRssi = null) }
        wifiFallback?.useLater()
    }

    private fun <T> decodeOrNull(message: BleMessage, serializer: KSerializer<T>): T? {
        if (!message.isOk) return null
        return try {
            json.decodeFromString(serializer, message.bodyText())
        } catch (e: SerializationException) {
            logger.w(e) { "Unreadable message from ${ble?.bleId}" }
            null
        } catch (e: IllegalArgumentException) {
            logger.w(e) { "Unreadable message from ${ble?.bleId}" }
            null
        }
    }

    private companion object {
        const val STATE_INFO_REQUEST = "GET /json/si"
        const val STATE_PATCH_REQUEST = "POST /json/si"
        const val STATE_BUFFER = 8
        val RECONNECT_TIMEOUT = 15.seconds
        /**
         * Now and then a board doesn't answer the phone's single connection request (Bluetooth error 0x3E, more often
         * with the classic ESP32): the attempt fails within a fraction of a second, and the next one usually connects.
         */
        val FIRST_BLE_RETRY_DELAY = 200.milliseconds

        fun combinedStatus(wifi: WebsocketStatus, ble: WebsocketStatus): WebsocketStatus = when {
            wifi == WebsocketStatus.CONNECTED || ble == WebsocketStatus.CONNECTED -> WebsocketStatus.CONNECTED
            wifi == WebsocketStatus.CONNECTING || ble == WebsocketStatus.CONNECTING -> WebsocketStatus.CONNECTING
            else -> WebsocketStatus.DISCONNECTED
        }
    }
}
