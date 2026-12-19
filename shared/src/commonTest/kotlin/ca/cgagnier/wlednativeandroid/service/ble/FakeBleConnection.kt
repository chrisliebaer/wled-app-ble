package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration

/** [BleConnection] with scripted results; records what was asked of it. */
internal class FakeBleConnection(
    override val bleId: String = "9C:13:9E:BA:75:02",
    var connectResult: BleStatus = BleStatus.CONNECTED,
    var answers: Map<String, BleMessage> = emptyMap(),
) : BleConnection {
    override val status = MutableStateFlow(BleStatus.DISCONNECTED)
    var connectCalls = 0

    /** When set, [connect] waits for it, e.g. to observe what happens while connecting. */
    var connectGate: CompletableDeferred<Unit>? = null
    var disconnectCalls = 0

    /** Results of the first [connect] calls, before [connectResult] applies. */
    val connectResults = ArrayDeque<BleStatus>()

    override suspend fun connect(): BleStatus {
        connectCalls++
        connectGate?.await()
        val result = connectResults.removeFirstOrNull() ?: connectResult
        status.value = result
        return result
    }

    override val siMessages = MutableSharedFlow<BleMessage>()
    var rssi: Int? = -62
    val requests = mutableListOf<String>()

    override suspend fun rssi(): Int? = rssi.takeIf { status.value == BleStatus.CONNECTED }

    override suspend fun request(data: ByteArray, timeout: Duration, onProgress: (Int) -> Unit): BleMessage? {
        val line = data.decodeToString()
        requests += line
        return answers[line].takeIf { status.value == BleStatus.CONNECTED }
    }

    override suspend fun disconnect() {
        disconnectCalls++
        status.value = BleStatus.DISCONNECTED
    }
}
