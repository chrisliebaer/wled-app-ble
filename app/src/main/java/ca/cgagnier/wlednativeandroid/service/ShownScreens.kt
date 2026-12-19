package ca.cgagnier.wlednativeandroid.service

/**
 * Keeps the device connections running while the phone app or the car screen is shown: the connection manager
 * pauses them in the background, and with only Android Auto running the phone app counts as in the background.
 */
class ShownScreens(private val connectionManager: DeviceConnectionManager) {
    enum class Where { Phone, Car }

    private val shown = mutableSetOf<Where>()

    val isAnyShown: Boolean
        @Synchronized get() = shown.isNotEmpty()

    @Synchronized
    fun shown(where: Where) {
        shown += where
        connectionManager.onForeground()
    }

    @Synchronized
    fun hidden(where: Where) {
        if (shown.remove(where) && shown.isEmpty()) connectionManager.onBackground()
    }
}
