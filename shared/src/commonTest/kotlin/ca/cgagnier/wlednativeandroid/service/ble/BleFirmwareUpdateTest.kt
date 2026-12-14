package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class BleFirmwareUpdateTest {

    private val device = Device(macAddress = "AABBCCDDEEFF", address = "")
    private val observer = object : BleUpdateObserver {
        var starts = 0
        val results = mutableListOf<Triple<Device, Boolean, String>>()

        override fun onStarted() {
            starts++
        }

        override fun onFinished(device: Device, isOk: Boolean, answer: String) {
            results += Triple(device, isOk, answer)
        }
    }
    private val boardAnswers = CompletableDeferred<BlePageResponse>()

    private fun TestScope.update() = BleFirmwareUpdate(CoroutineScope(backgroundScope.coroutineContext), observer)

    private fun answer(status: Int, text: String) = BlePageResponse(status, "text/plain", text.encodeToByteArray())

    private suspend fun BleFirmwareUpdate.start(onProgress: (Int) -> Unit = {}) = run(device, onProgress) { sent ->
        sent(42)
        boardAnswers.await()
    }

    @Test
    fun thePageAndTheAppGetTheProgress() = runTest {
        val update = update()
        val onPage = mutableListOf<Int>()

        backgroundScope.launch { update.start { onPage += it } }
        runCurrent()

        assertEquals(listOf(42), onPage)
        assertEquals(BleUpdateProgress(device, 42), update.progress.value)
        assertEquals(1, observer.starts)
    }

    @Test
    fun theUpdateGoesOnWithoutItsPage() = runTest {
        val update = update()
        val page = backgroundScope.launch { update.start() }
        runCurrent()

        page.cancel()
        runCurrent()
        assertEquals(42, update.progress.value?.percent)
        boardAnswers.complete(answer(200, "Update successful!"))
        runCurrent()

        assertEquals(listOf(Triple(device, true, "Update successful!")), observer.results)
        assertNull(update.progress.value)
    }

    @Test
    fun aLostConnectionIsReported() = runTest {
        boardAnswers.complete(answer(503, ""))

        update().start()

        assertEquals(listOf(Triple(device, false, "")), observer.results)
    }

    @Test
    fun aSecondUpdateIsRefusedWhileOneIsRunning() = runTest {
        val update = update()
        backgroundScope.launch { update.start() }
        runCurrent()

        assertEquals(503, update.start().status)
        assertEquals(1, observer.starts)
    }
}
