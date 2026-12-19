package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** How long a device page reached over BLE stays open unused, see [awaitBlePageIdle]. */
val BLE_PAGE_IDLE_TIMEOUT: Duration = 2.minutes

/**
 * The requests to the devices over BLE: which run, and when each device was last used (asked something, or its page
 * touched).
 */
internal class BleRequests {
    private val running = MutableStateFlow(0)

    /** MAC address of the device of each request, when it starts and when it ends, and of each page touch. */
    private val marks = MutableSharedFlow<String>(extraBufferCapacity = MARKS_BUFFER)

    /** Runs [block], a request to the device [mac]. */
    suspend fun <T> track(mac: String, block: suspend () -> T): T {
        marks.tryEmit(mac)
        running.update { it + 1 }
        return try {
            block()
        } finally {
            running.update { it - 1 }
            marks.tryEmit(mac)
        }
    }

    /** Marks the device [mac] as used without a request: its page was touched. */
    fun touch(mac: String) {
        marks.tryEmit(mac)
    }

    /** Returns at the next use of the device [mac]: a request or a page touch. */
    suspend fun awaitUse(mac: String) {
        marks.first { it == mac }
    }

    /** Returns once no request runs, e.g. a firmware update. */
    suspend fun awaitNoneRunning() {
        running.first { it == 0 }
    }

    /**
     * Returns once the device [mac] hasn't been used for [timeout], counted while [isCounted] and no request runs.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun awaitIdle(mac: String, isCounted: Flow<Boolean>, timeout: Duration) {
        val requests = marks.filter { it == mac }.onStart { emit(mac) }
        combine(requests, isCounted, running) { _, counted, runningCount -> counted && runningCount == 0 }
            .transformLatest { counts ->
                if (counts) {
                    delay(timeout)
                    emit(Unit)
                }
            }
            .first()
    }

    private companion object {
        /** Room for the marks of a page that asks for several files at once. */
        const val MARKS_BUFFER = 16
    }
}

/**
 * Returns once the device's open page has had no request over BLE and no touch ([onBlePageTouched]) for
 * [BLE_PAGE_IDLE_TIMEOUT], so the board can be released for other phones. Only counted while the device is reached over
 * BLE and no request runs, e.g. a firmware update.
 *
 * @param macAddress The device's MAC address ([Device.macAddress]).
 */
suspend fun DeviceConnectionManager.awaitBlePageIdle(macAddress: String) {
    val isOverBle = allDevicesWithState.map { devices ->
        devices.any { it.device.macAddress == macAddress && it.isOnline && it.link.transport == DeviceTransport.BLE }
    }.distinctUntilChanged()
    bleRequests.awaitIdle(macAddress, isOverBle, BLE_PAGE_IDLE_TIMEOUT)
}

/**
 * Keeps the device reachable over BLE while its page is used, until cancelled: released after [BLE_PAGE_IDLE_TIMEOUT]
 * unused ([awaitBlePageIdle]), connected again at the next touch or request, and kept again from then on.
 *
 * @param macAddress The device's MAC address ([Device.macAddress]).
 */
suspend fun DeviceConnectionManager.keepBleConnectedWhileUsed(macAddress: String): Nothing {
    while (true) {
        coroutineScope {
            val held = launch { keepBleConnected(macAddress) }
            awaitBlePageIdle(macAddress)
            held.cancel()
        }
        bleRequests.awaitUse(macAddress)
    }
}

/**
 * The device's open page was touched: the page is in use even without a request, and a board released while it was
 * idle connects again right away, so it is ready for the next request and the page gets its updates again.
 *
 * @param macAddress The device's MAC address ([Device.macAddress]).
 */
fun DeviceConnectionManager.onBlePageTouched(macAddress: String) = bleRequests.touch(macAddress)
