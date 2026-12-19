package ca.cgagnier.wlednativeandroid.widget

import android.content.Context
import androidx.glance.GlanceId
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.WifiSignalLevel
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.Segment
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import ca.cgagnier.wlednativeandroid.service.api.ApiResponse
import ca.cgagnier.wlednativeandroid.service.api.DeviceApi
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WledWidgetManagerTest {

    private lateinit var context: Context
    private lateinit var deviceApiFactory: DeviceApiFactory
    private lateinit var deviceRepository: DeviceRepository
    private lateinit var widgetStorage: FakeWidgetStorage
    private lateinit var widgetManager: WledWidgetManager
    private var readBroadcast: suspend (String) -> BleBroadcast? = { null }
    private var connectionPreference = ConnectionPreference.PreferWifi
    private var sendOverBle: suspend (JsonPost) -> State? = { null }

    @BeforeEach
    fun setUp() {
        context = mockk(relaxed = true) {
            every { getString(R.string.default_device_name) } returns "(New Device)"
        }
        deviceApiFactory = mockk()
        deviceRepository = mockk()
        widgetStorage = FakeWidgetStorage()
        widgetManager = WledWidgetManager(
            deviceApiFactory,
            deviceRepository,
            widgetStorage,
            readBroadcast = { readBroadcast(it) },
            sendOverBle = { _, patch -> sendOverBle(patch) },
            connectionPreference = { connectionPreference },
        )
    }

    @Test
    fun `updateAllWidgets refreshes widgets concurrently so offline timeout does not block online widget`() = runTest {
        val offlineId =
            registerWidget(mac = "AA1122334455", address = "192.168.1.50", isOnline = true)
        val onlineId =
            registerWidget(mac = "BB1122334455", address = "192.168.1.100", isOnline = false)

        val offlineApi = mockk<DeviceApi> {
            coEvery { postJson(any()) } coAnswers {
                delay(5_000L)
                throw java.io.IOException("Connect timeout")
            }
        }
        val onlineApi = mockk<DeviceApi> {
            coEvery { postJson(any()) } returns ApiResponse(code = 200, body = onlineState(isOn = true))
        }

        every {
            deviceApiFactory.create("192.168.1.50", WledWidgetManager.WIDGET_REQUEST_TIMEOUT_SECONDS)
        } returns offlineApi
        every {
            deviceApiFactory.create("192.168.1.100", WledWidgetManager.WIDGET_REQUEST_TIMEOUT_SECONDS)
        } returns onlineApi

        val job = launch { widgetManager.updateAllWidgets(context) }

        // Run immediate tasks before the 5s timeout elapses
        runCurrent()

        // Online widget should already be updated and online while offline widget is still waiting
        val onlineSaved = widgetStorage.savedUpdates[onlineId]
        assertNotNull(onlineSaved)
        assertTrue(onlineSaved!!.isOnline)
        assertTrue(onlineSaved.isOn)
        assertNull(widgetStorage.savedUpdates[offlineId])

        // Advance virtual time past the 5s timeout so the offline widget completes
        advanceTimeBy(5_000L)
        runCurrent()
        job.join()

        val offlineSaved = widgetStorage.savedUpdates[offlineId]
        assertNotNull(offlineSaved)
        assertFalse(offlineSaved!!.isOnline)
    }

    @Test
    fun `refreshWidget creates DeviceApi with 5s timeout and marks widget offline on non-2xx response`() = runTest {
        val glanceId =
            registerWidget(mac = "AA1122334455", address = "192.168.1.10", isOn = true, isOnline = true)

        val api = mockk<DeviceApi> {
            coEvery { postJson(any()) } returns ApiResponse(code = 503, errorBody = "Unavailable")
        }
        every {
            deviceApiFactory.create("192.168.1.10", WledWidgetManager.WIDGET_REQUEST_TIMEOUT_SECONDS)
        } returns api

        widgetManager.refreshWidget(context, glanceId)

        val saved = widgetStorage.savedUpdates[glanceId]
        assertNotNull(saved)
        assertFalse(saved!!.isOnline)
        assertEquals(WifiSignalLevel.OFFLINE, saved.signalLevel)
        assertEquals(true, saved.isOn)
        coVerify(exactly = 1) { api.postJson(any()) }
    }

    @Test
    fun `refreshWidget preserves cached signalLevel when HTTP response succeeds`() = runTest {
        val glanceId = registerWidget(
            mac = "AA1122334455",
            address = "192.168.1.10",
            isOn = true,
            isOnline = true,
            signalLevel = WifiSignalLevel.FAIR,
        )

        val api = mockk<DeviceApi> {
            coEvery { postJson(any()) } returns ApiResponse(code = 200, body = onlineState(isOn = true))
        }
        every {
            deviceApiFactory.create("192.168.1.10", WledWidgetManager.WIDGET_REQUEST_TIMEOUT_SECONDS)
        } returns api

        widgetManager.refreshWidget(context, glanceId)

        val saved = widgetStorage.savedUpdates[glanceId]
        assertNotNull(saved)
        assertTrue(saved!!.isOnline)
        assertEquals(WifiSignalLevel.FAIR, saved.signalLevel)
    }

    /** A widget of a device paired over BLE that answers over Wi-Fi with [answer], or not at all (null). */
    private fun registerPairedWidget(answer: State?): GlanceId {
        val glanceId = registerWidget(mac = "AA1122334455", address = "192.168.1.10", isOn = false)
        coEvery { deviceRepository.findDeviceByMacAddress("AA1122334455") } returns
            Device(macAddress = "AA1122334455", address = "192.168.1.10", originalName = "Lamp", bleId = "BLE-1")
        every { deviceApiFactory.create(any<String>(), any()) } returns mockk<DeviceApi> {
            coEvery { postJson(any()) } coAnswers {
                delay(1_000L)
                answer?.let { ApiResponse(code = 200, body = it) } ?: throw java.io.IOException("Connect timeout")
            }
        }
        return glanceId
    }

    private val broadcast =
        BleBroadcast(isOn = true, isBusy = false, brightness = 128, color = listOf(255, 0, 0), rssi = -71)

    @Test
    fun `refreshWidget shows the broadcast when Wi-Fi gives no answer`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        readBroadcast = { id -> broadcast.takeIf { id == "BLE-1" } }

        widgetManager.refreshWidget(context, glanceId)

        val saved = widgetStorage.savedUpdates.getValue(glanceId)
        assertTrue(saved.isOnline)
        assertTrue(saved.isOn)
        assertEquals(-71, saved.bleRssi)
    }

    @Test
    fun `refreshWidget prefers the answer over Wi-Fi`() = runTest {
        val glanceId = registerPairedWidget(answer = onlineState(isOn = false))
        readBroadcast = { broadcast }

        widgetManager.refreshWidget(context, glanceId)

        val saved = widgetStorage.savedUpdates.getValue(glanceId)
        assertFalse(saved.isOn)
        assertNull(saved.bleRssi)
    }

    @Test
    fun `refreshWidget doesn't wait for a broadcast once Wi-Fi has answered`() = runTest {
        val glanceId = registerPairedWidget(answer = onlineState(isOn = true))
        readBroadcast = { awaitCancellation() }

        widgetManager.refreshWidget(context, glanceId)

        assertEquals(1_000L, currentTime)
    }

    @Test
    fun `refreshWidget shows offline when neither Wi-Fi nor a broadcast arrives`() = runTest {
        val glanceId = registerPairedWidget(answer = null)

        widgetManager.refreshWidget(context, glanceId)

        assertFalse(widgetStorage.savedUpdates.getValue(glanceId).isOnline)
    }

    @Test
    fun `refreshFromBroadcast shows the broadcast without asking over Wi-Fi`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        readBroadcast = { broadcast }

        widgetManager.refreshFromBroadcast(context, glanceId, requestedAtMillis = Long.MAX_VALUE)

        assertEquals(-71, widgetStorage.savedUpdates.getValue(glanceId).bleRssi)
        verify(exactly = 0) { deviceApiFactory.create(any<String>(), any()) }
    }

    @Test
    fun `refreshFromBroadcast shows offline when the board isn't heard`() = runTest {
        val glanceId = registerPairedWidget(answer = null)

        widgetManager.refreshFromBroadcast(context, glanceId, requestedAtMillis = Long.MAX_VALUE)

        assertFalse(widgetStorage.savedUpdates.getValue(glanceId).isOnline)
    }

    @Test
    fun `refreshFromBroadcast keeps an update that arrived meanwhile`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        readBroadcast = { broadcast }

        widgetManager.refreshFromBroadcast(context, glanceId, requestedAtMillis = 0L)

        assertNull(widgetStorage.savedUpdates[glanceId])
    }

    @Test
    fun `showBroadcast shows a board heard in the background on its widgets`() = runTest {
        val glanceId = registerPairedWidget(answer = null)

        widgetManager.showBroadcast(context, "AA1122334455", broadcast)

        val saved = widgetStorage.savedUpdates.getValue(glanceId)
        assertTrue(saved.isOnline)
        assertTrue(saved.isOn)
        assertEquals(-71, saved.bleRssi)
        verify(exactly = 0) { deviceApiFactory.create(any<String>(), any()) }
    }

    @Test
    fun `showBroadcast skips an unchanged broadcast shortly after the last update`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        widgetManager.showBroadcast(context, "AA1122334455", broadcast)
        widgetStorage.savedUpdates.clear()

        widgetManager.showBroadcast(context, "AA1122334455", broadcast.copy(rssi = -80))
        assertNull(widgetStorage.savedUpdates[glanceId])

        widgetManager.showBroadcast(context, "AA1122334455", broadcast.copy(isOn = false))
        assertFalse(widgetStorage.savedUpdates.getValue(glanceId).isOn)
    }

    @Test
    fun `showBroadcast ignores boards without a widget`() = runTest {
        registerPairedWidget(answer = null)

        widgetManager.showBroadcast(context, "BB0000000000", broadcast)

        assertTrue(widgetStorage.savedUpdates.isEmpty())
    }

    @Test
    fun `toggleOverBle shows the target at once and then the board's state`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        readBroadcast = { broadcast.copy(isOn = false) }
        sendOverBle = { patch ->
            delay(2_000L)
            onlineState(isOn = patch.isOn == true)
        }

        val job = launch {
            widgetManager.toggleOverBle(context, glanceId, targetState = true, requestedAtMillis = Long.MAX_VALUE)
        }
        advanceTimeBy(WledWidgetManager.WIFI_HEAD_START_MILLIS + 1)
        assertTrue(widgetStorage.savedUpdates.getValue(glanceId).isOn)
        assertNull(widgetStorage.savedUpdates.getValue(glanceId).bleRssi)
        job.join()

        val saved = widgetStorage.savedUpdates.getValue(glanceId)
        assertTrue(saved.isOn)
        assertEquals(-71, saved.bleRssi)
    }

    @Test
    fun `with Bluetooth only the widget doesn't use Wi-Fi or wait for it`() = runTest {
        val glanceId = registerPairedWidget(answer = onlineState(isOn = false))
        connectionPreference = ConnectionPreference.BluetoothOnly
        sendOverBle = { patch -> onlineState(isOn = patch.isOn == true) }

        widgetManager.toggleState(context, glanceId, targetState = true)
        widgetManager.toggleOverBle(context, glanceId, targetState = true, requestedAtMillis = Long.MAX_VALUE)

        verify(exactly = 0) { deviceApiFactory.create(any<String>(), any()) }
        assertTrue(widgetStorage.savedUpdates.getValue(glanceId).isOn)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `with BLE preferred the widget uses Wi-Fi when BLE fails`() = runTest {
        val glanceId = registerPairedWidget(answer = onlineState(isOn = true))
        connectionPreference = ConnectionPreference.PreferBluetooth

        widgetManager.toggleOverBle(context, glanceId, targetState = true, requestedAtMillis = Long.MAX_VALUE)

        val saved = widgetStorage.savedUpdates.getValue(glanceId)
        assertTrue(saved.isOnline)
        assertTrue(saved.isOn)
        assertNull(saved.bleRssi)
    }

    @Test
    fun `with BLE preferred a refresh asks over Wi-Fi only when the broadcast isn't heard`() = runTest {
        val glanceId = registerPairedWidget(answer = onlineState(isOn = false))
        connectionPreference = ConnectionPreference.PreferBluetooth
        readBroadcast = { broadcast.copy(isOn = true) }

        widgetManager.refreshWidget(context, glanceId)
        assertTrue(widgetStorage.savedUpdates.getValue(glanceId).isOn)

        readBroadcast = { null }
        widgetManager.refreshWidget(context, glanceId)
        assertFalse(widgetStorage.savedUpdates.getValue(glanceId).isOn)
        assertTrue(widgetStorage.savedUpdates.getValue(glanceId).isOnline)
    }

    @Test
    fun `toggleOverBle shows the real state again when the board can't be reached`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        readBroadcast = { broadcast.copy(isOn = false) }

        widgetManager.toggleOverBle(context, glanceId, targetState = true, requestedAtMillis = Long.MAX_VALUE)

        val saved = widgetStorage.savedUpdates.getValue(glanceId)
        assertTrue(saved.isOnline)
        assertFalse(saved.isOn)
    }

    @Test
    fun `toggleOverBle doesn't connect when Wi-Fi has answered`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        var isSent = false
        sendOverBle = {
            isSent = true
            null
        }

        // The widget was updated after the tap and shows the target
        widgetManager.toggleOverBle(context, glanceId, targetState = false, requestedAtMillis = 0L)

        assertFalse(isSent)
        assertNull(widgetStorage.savedUpdates[glanceId])
    }

    @Test
    fun `toggleOverBle still switches when a refresh brought the old state after the tap`() = runTest {
        val glanceId = registerPairedWidget(answer = null)
        sendOverBle = { patch -> onlineState(isOn = patch.isOn == true) }

        widgetManager.toggleOverBle(context, glanceId, targetState = true, requestedAtMillis = 0L)

        assertTrue(widgetStorage.savedUpdates.getValue(glanceId).isOn)
    }

    @Test
    fun `toggleState without an answer leaves a device paired over BLE to toggleOverBle`() = runTest {
        val glanceId = registerPairedWidget(answer = null)

        widgetManager.toggleState(context, glanceId, targetState = true)

        assertNull(widgetStorage.savedUpdates[glanceId])
    }

    @Test
    fun `getAssignedDeviceMac returns null for unconfigured widget`() = runTest {
        val unconfiguredId = mockk<GlanceId>()

        assertNull(widgetManager.getAssignedDeviceMac(context, unconfiguredId))
    }

    @Test
    fun `getAssignedDeviceMac returns current device MAC for configured widget`() = runTest {
        val glanceId = registerWidget(mac = "AA1122334455", address = "192.168.1.10")

        assertEquals("AA1122334455", widgetManager.getAssignedDeviceMac(context, glanceId))
    }

    @Test
    fun `configureWidget reassigns existing widget to new device`() = runTest {
        val editedWidgetId = registerWidget(
            mac = "AA1122334455",
            address = "192.168.1.10",
            isOn = true,
            isOnline = true,
        )
        val newDevice = Device(
            macAddress = "CC9988776655",
            address = "192.168.1.25",
            originalName = "wled-patio",
            customName = "Patio Strip",
        )

        widgetManager.configureWidget(context, editedWidgetId, newDevice)

        val reassigned = checkNotNull(widgetStorage.savedUpdates[editedWidgetId])
        assertEquals("CC9988776655", reassigned.macAddress)
        assertEquals("192.168.1.25", reassigned.address)
        assertEquals("Patio Strip", reassigned.name)
        assertFalse(reassigned.isOn)
    }

    @Test
    fun `configureWidget does not modify other widgets tracking previous device`() = runTest {
        val editedWidgetId = registerWidget(
            mac = "AA1122334455",
            address = "192.168.1.10",
            isOn = true,
            isOnline = true,
        )
        val untouchedWidgetId = registerWidget(
            mac = "AA1122334455",
            address = "192.168.1.10",
            isOn = true,
            isOnline = true,
        )
        val newDevice = Device(
            macAddress = "CC9988776655",
            address = "192.168.1.25",
            originalName = "wled-patio",
        )

        widgetManager.configureWidget(context, editedWidgetId, newDevice)

        assertNull(widgetStorage.savedUpdates[untouchedWidgetId])
        assertEquals("AA1122334455", widgetStorage.states[untouchedWidgetId]?.macAddress)
    }

    @Test
    fun `configureWidget seeds state from sibling widget already assigned to target device`() = runTest {
        val siblingState = WidgetStateData(
            macAddress = "DD1122334455",
            address = "192.168.1.40",
            name = "Old Name",
            isOn = true,
            isOnline = true,
            color = 0xFFFF8800.toInt(),
            signalLevel = WifiSignalLevel.FAIR,
        )
        registerWidget(siblingState)
        val newWidgetId = mockk<GlanceId>()
        val targetDevice = Device(
            macAddress = "DD1122334455",
            address = "192.168.1.42",
            originalName = "Kitchen Strip",
        )

        widgetManager.configureWidget(context, newWidgetId, targetDevice)

        assertEquals(
            siblingState.copy(name = "Kitchen Strip", address = "192.168.1.42"),
            widgetStorage.savedUpdates[newWidgetId],
        )
    }

    @Test
    fun `configureWidget preserves cached live state when re-selecting the already-assigned device`() = runTest {
        val existingState = WidgetStateData(
            macAddress = "EE1122334455",
            address = "192.168.1.60",
            name = "Desk Lamp",
            isOn = true,
            isOnline = true,
            color = 0xFF00FF88.toInt(),
            signalLevel = WifiSignalLevel.WEAK,
        )
        val glanceId = registerWidget(existingState)
        val sameDevice = Device(
            macAddress = "EE1122334455",
            address = "192.168.1.61",
            originalName = "Desk Lamp",
        )

        widgetManager.configureWidget(context, glanceId, sameDevice)

        assertEquals(
            existingState.copy(address = "192.168.1.61"),
            widgetStorage.savedUpdates[glanceId],
        )
    }

    private fun registerWidget(state: WidgetStateData): GlanceId {
        val glanceId = mockk<GlanceId>()
        widgetStorage.states[glanceId] = state
        coEvery { deviceRepository.findDeviceByMacAddress(state.macAddress) } returns Device(
            macAddress = state.macAddress,
            address = state.address,
            originalName = state.name,
        )
        return glanceId
    }

    private fun registerWidget(
        mac: String,
        address: String,
        isOn: Boolean = false,
        isOnline: Boolean = true,
        signalLevel: WifiSignalLevel = if (isOnline) WifiSignalLevel.GOOD else WifiSignalLevel.OFFLINE,
    ): GlanceId = registerWidget(
        WidgetStateData(
            macAddress = mac,
            address = address,
            name = "Lamp",
            isOn = isOn,
            isOnline = isOnline,
            signalLevel = signalLevel,
        ),
    )

    private fun onlineState(isOn: Boolean) = State(
        isOn = isOn,
        brightness = 255,
        segment = listOf(Segment(colors = listOf(listOf(0, 255, 0)))),
    )

    private class FakeWidgetStorage : WidgetStorage {
        val states = LinkedHashMap<GlanceId, WidgetStateData>()
        val savedUpdates = LinkedHashMap<GlanceId, WidgetStateData>()
        val clearedIds = mutableListOf<GlanceId>()

        override suspend fun getGlanceIds(context: Context): List<GlanceId> = states.keys.toList()

        override suspend fun getWidgetState(context: Context, glanceId: GlanceId): WidgetStateData? = states[glanceId]

        override suspend fun saveStateAndPush(context: Context, glanceId: GlanceId, data: WidgetStateData) {
            states[glanceId] = data
            savedUpdates[glanceId] = data
        }

        override suspend fun clearStateAndPush(context: Context, glanceId: GlanceId) {
            states.remove(glanceId)
            clearedIds.add(glanceId)
        }
    }
}
