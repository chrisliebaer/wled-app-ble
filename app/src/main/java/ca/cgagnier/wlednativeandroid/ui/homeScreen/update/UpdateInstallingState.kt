package ca.cgagnier.wlednativeandroid.ui.homeScreen.update

data class UpdateInstallingState(
    val canDismiss: Boolean = false,
    val step: UpdateInstallingStep = UpdateInstallingStep.Installing(),
    val assetName: String = "",
)

sealed class UpdateInstallingStep {
    data object Starting : UpdateInstallingStep()
    data class Downloading(val progress: Int) : UpdateInstallingStep()

    /** @property progress The percentage sent over Bluetooth; null over Wi-Fi. */
    data class Installing(val progress: Int? = null) : UpdateInstallingStep()

    /** Asks the user: the new firmware has no Bluetooth support, but the board is paired. */
    data object LosesBluetooth : UpdateInstallingStep()
    data object NoCompatibleVersion : UpdateInstallingStep()
    data class Error(
        val error: String,
        val showError: Boolean = false,
        val canRetryWithoutValidation: Boolean = false,
    ) : UpdateInstallingStep()

    data object Done : UpdateInstallingStep()
}
