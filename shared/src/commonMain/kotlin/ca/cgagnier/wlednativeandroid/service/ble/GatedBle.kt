package ca.cgagnier.wlednativeandroid.service.ble

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = Logger.withTag("GatedBle")

/** Scans only while BLE is [BleAvailability.READY]; stops (without error) as soon as it isn't. */
class GatedBleScanner(private val scanner: BleScanner, private val availability: Flow<BleAvailability>) : BleScanner {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun scan(isFast: Boolean): Flow<BleAdvertisement> = availability.flatMapLatest { current ->
        if (current == BleAvailability.READY) {
            // Bluetooth can turn off between the check and the scan
            scanner.scan(isFast).catch { e -> logger.w(e) { "Scan stopped" } }
        } else {
            logger.d { "Not scanning: $current" }
            emptyFlow()
        }
    }
}

/** Makes connections that only connect while BLE is [BleAvailability.READY], see [GatedBleConnection]. */
class GatedBleConnectionFactory(
    private val factory: BleConnectionFactory,
    private val availability: Flow<BleAvailability>,
) : BleConnectionFactory {
    override fun create(bleId: String, scope: CoroutineScope): BleConnection =
        GatedBleConnection(factory.create(bleId, scope), availability, scope)
}

/**
 * [connect] returns [BleStatus.DISCONNECTED] without touching Bluetooth unless BLE is [BleAvailability.READY],
 * and a connection is closed when BLE stops being available (e.g. the setting is turned off).
 */
internal class GatedBleConnection(
    private val connection: BleConnection,
    private val availability: Flow<BleAvailability>,
    private val scope: CoroutineScope,
    private val checkTimeout: Duration = AVAILABILITY_CHECK_TIMEOUT,
) : BleConnection by connection {

    private var watcher: Job? = null

    override suspend fun connect(): BleStatus {
        // iOS reports the radio's state shortly after it is first asked; don't wait forever for it
        val current = withTimeoutOrNull(checkTimeout) { availability.first() }
        if (current != BleAvailability.READY) {
            logger.d { "Not connecting to $bleId: ${current ?: "availability unknown"}" }
            return BleStatus.DISCONNECTED
        }
        val result = connection.connect()
        if (result == BleStatus.CONNECTED) {
            watcher?.cancel()
            watcher = scope.launch {
                val reason = availability.first { it != BleAvailability.READY }
                logger.i { "Disconnecting from $bleId: $reason" }
                connection.disconnect()
            }
        }
        return result
    }

    override suspend fun disconnect() {
        watcher?.cancel()
        watcher = null
        connection.disconnect()
    }

    companion object {
        val AVAILABILITY_CHECK_TIMEOUT: Duration = 2.seconds
    }
}
