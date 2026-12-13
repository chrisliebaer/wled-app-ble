package ca.cgagnier.wlednativeandroid.service.bleupdate

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.ui.components.BlePageResponse
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleFirmwareUpdateTest {

    private val device = Device(macAddress = "AABBCCDDEEFF", address = "")
    private val notifications = mockk<BleUpdateNotifications>(relaxed = true)
    private var serviceStarts = 0
    private val boardAnswers = CompletableDeferred<BlePageResponse>()

    private fun TestScope.update() = BleFirmwareUpdate(
        CoroutineScope(backgroundScope.coroutineContext),
        notifications,
        startService = { serviceStarts++ },
    )

    private fun answer(status: Int, text: String) = BlePageResponse(status, "text/plain", text.encodeToByteArray())

    private suspend fun BleFirmwareUpdate.start(onProgress: (Int) -> Unit = {}) = run(device, onProgress) { sent ->
        sent(42)
        boardAnswers.await()
    }

    @Test
    fun `the page and the service get the progress`() = runTest {
        val update = update()
        val onPage = mutableListOf<Int>()

        backgroundScope.launch { update.start { onPage += it } }
        runCurrent()

        assertEquals(listOf(42), onPage)
        assertEquals(BleUpdateProgress(device, 42), update.progress.value)
        assertEquals(1, serviceStarts)
    }

    @Test
    fun `the update goes on without its page`() = runTest {
        val update = update()
        val page = backgroundScope.launch { update.start() }
        runCurrent()

        page.cancel()
        runCurrent()
        assertEquals(42, update.progress.value?.percent)
        boardAnswers.complete(answer(200, "Update successful!"))
        runCurrent()

        verify { notifications.showResult(device, true, "Update successful!") }
        assertNull(update.progress.value)
    }

    @Test
    fun `a lost connection is reported`() = runTest {
        boardAnswers.complete(answer(503, ""))

        update().start()

        verify { notifications.showResult(device, false, "") }
    }

    @Test
    fun `a second update is refused while one is running`() = runTest {
        val update = update()
        backgroundScope.launch { update.start() }
        runCurrent()

        assertEquals(503, update.start().status)
        assertEquals(1, serviceStarts)
    }
}
