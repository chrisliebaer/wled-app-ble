package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Reads a board's broadcast once, e.g. for a widget while the app isn't open. */
class BleBroadcastReader(scanner: BleScanner, private val availability: Flow<BleAvailability>, scope: CoroutineScope) {
    /** One scan for all readers: Android blocks apps that start scans too often. */
    private val advertisements = scanner.scan(isFast = false).shareIn(scope, SharingStarted.WhileSubscribed())

    /** @return null when the board with [bleId] isn't heard within [LISTEN_TIME], or BLE can't be used now. */
    suspend fun read(bleId: String): BleBroadcast? = withTimeoutOrNull(LISTEN_TIME) {
        if (availability.first() != BleAvailability.READY) return@withTimeoutOrNull null
        advertisements.first { it.broadcast != null && it.bleId.equals(bleId, ignoreCase = true) }.broadcast
    }

    companion object {
        /** Android listens for half a second every five seconds by default. A widget has about 10 s to update. */
        val LISTEN_TIME = 8.seconds
    }
}
