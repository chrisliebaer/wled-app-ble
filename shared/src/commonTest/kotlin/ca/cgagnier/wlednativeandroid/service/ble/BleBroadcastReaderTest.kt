package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class BleBroadcastReaderTest {

    private val advertisements = MutableSharedFlow<BleAdvertisement>()
    private val availability = MutableStateFlow(BleAvailability.READY)
    private var scansStarted = 0

    private fun TestScope.reader() =
        BleBroadcastReader({ advertisements.onStart { scansStarted++ } }, availability, backgroundScope)

    private fun broadcast(brightness: Int) =
        BleBroadcast(isOn = true, isBusy = false, brightness = brightness, color = listOf(1, 2, 3), rssi = -60)

    @Test
    fun severalReadersShareOneScanAndGetTheirOwnBoard() = runTest {
        val reader = reader()
        val first = async { reader.read("AA") }
        val second = async { reader.read("BB") }
        runCurrent()

        advertisements.emit(BleAdvertisement("AA", "WLED", -60, broadcast(1)))
        advertisements.emit(BleAdvertisement("BB", "WLED", -60, broadcast(2)))

        assertEquals(1, first.await()?.brightness)
        assertEquals(2, second.await()?.brightness)
        assertEquals(1, scansStarted)
    }

    @Test
    fun aBoardOutOfRangeGivesNothing() = runTest {
        assertNull(reader().read("AA"))
    }

    @Test
    fun withoutBluetoothItDoesntWait() = runTest {
        availability.value = BleAvailability.BLUETOOTH_OFF

        assertNull(reader().read("AA"))
        assertEquals(0, currentTime)
        assertEquals(0, scansStarted)
    }
}
