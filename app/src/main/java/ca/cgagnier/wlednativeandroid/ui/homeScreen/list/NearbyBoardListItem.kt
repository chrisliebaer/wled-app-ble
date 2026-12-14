package ca.cgagnier.wlednativeandroid.ui.homeScreen.list

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.service.ble.NearbyBleBoard
import ca.cgagnier.wlednativeandroid.ui.components.BleSignalIcon
import ca.cgagnier.wlednativeandroid.ui.theme.holiday.holidayCardContainerColor

/** A board found over Bluetooth that isn't paired yet; tapping it pairs it. */
@Composable
fun NearbyBoardListItem(board: NearbyBleBoard, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val cardColor = MaterialTheme.colorScheme.surfaceContainerHighest
    OutlinedCard(
        modifier = modifier.padding(bottom = 8.dp),
        colors = CardDefaults.outlinedCardColors(
            containerColor = holidayCardContainerColor(cardColor),
            contentColor = contentColorFor(cardColor),
        ),
        shape = MaterialTheme.shapes.extraLarge,
        enabled = !board.isPairing,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    board.name ?: stringResource(R.string.ble_unnamed_board),
                    style = MaterialTheme.typography.titleMedium,
                )
                val status = when {
                    board.isPairing -> R.string.ble_pairing
                    board.isInList -> R.string.ble_found_in_list
                    else -> R.string.ble_found_not_paired
                }
                Text(
                    stringResource(status),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            if (board.isPairing) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                BleSignalIcon(rssi = board.rssi, modifier = Modifier.size(24.dp))
            }
        }
    }
}
