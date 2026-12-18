package ca.cgagnier.wlednativeandroid.service

import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

class ShownScreensTest {
    private val connectionManager: DeviceConnectionManager = mockk(relaxed = true)
    private val shownScreens = ShownScreens(connectionManager)

    @Test
    fun `connections run while the phone app or the car screen is shown`() {
        shownScreens.shown(ShownScreens.Where.Phone)
        shownScreens.shown(ShownScreens.Where.Car)
        shownScreens.hidden(ShownScreens.Where.Phone)

        verify(exactly = 2) { connectionManager.onForeground() }
        verify(exactly = 0) { connectionManager.onBackground() }

        shownScreens.hidden(ShownScreens.Where.Car)

        verify(exactly = 1) { connectionManager.onBackground() }
    }

    @Test
    fun `hiding a screen that wasn't shown pauses nothing`() {
        shownScreens.hidden(ShownScreens.Where.Car)

        verify(exactly = 0) { connectionManager.onBackground() }
    }
}
