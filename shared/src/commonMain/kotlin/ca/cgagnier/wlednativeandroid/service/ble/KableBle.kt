package ca.cgagnier.wlednativeandroid.service.ble

import com.juul.kable.ExperimentalKableApi
import com.juul.kable.Peripheral
import com.juul.kable.Scanner
import com.juul.kable.ScannerBuilder
import com.juul.kable.State
import com.juul.kable.WriteType
import com.juul.kable.characteristicOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlin.uuid.Uuid

/**
 * Creates the Kable peripheral for a stored [BleAdvertisement.bleId]
 * (Android: requests [BleProtocol.PREFERRED_MTU]).
 */
internal expect fun createBlePeripheral(bleId: String): Peripheral

/** See [BleScanner.scan]. */
internal expect fun ScannerBuilder.setFast()

/** See [BleLink.setFast]. */
internal expect fun Peripheral.setFast(fast: Boolean)

/** True when [this] (or one of its causes) means the board refused encrypted access: no bond with this phone. */
internal expect fun Throwable.isBleAuthFailure(): Boolean

/** Scans for boards advertising [BleProtocol.SERVICE_UUID]. Needs the Bluetooth permissions and the radio on. */
class KableBleScanner : BleScanner {
    private val serviceUuid = Uuid.parse(BleProtocol.SERVICE_UUID)

    override fun scan(isFast: Boolean): Flow<BleAdvertisement> = Scanner {
        if (isFast) setFast()
        filters {
            match { services = listOf(serviceUuid) }
        }
    }.advertisements.map {
        val data = it.manufacturerData(BleBroadcast.COMPANY_ID)
        BleAdvertisement(
            bleId = it.identifier.toString(),
            name = it.name,
            rssi = it.rssi,
            broadcast = BleBroadcast.parse(data, it.rssi),
            macAddress = BleBroadcast.parseMacAddress(data),
        )
    }
}

/** Makes [BleConnection]s backed by Kable. */
class KableBleConnectionFactory : BleConnectionFactory {
    override fun create(bleId: String, scope: CoroutineScope): BleConnection =
        WledBleConnection(bleId, scope, createLink = { KableBleLink(createBlePeripheral(it)) })
}

internal class KableBleLink(private val peripheral: Peripheral) : BleLink {
    override val isConnected: Flow<Boolean> = peripheral.state.map { it is State.Connected }

    override suspend fun connect() {
        mapAuthFailure { peripheral.connect() }
    }

    override fun observe(characteristicUuid: String, onSubscription: suspend () -> Unit): Flow<ByteArray> =
        peripheral.observe(characteristic(characteristicUuid), onSubscription)
            .catch { e -> throw if (e.isBleAuthFailure()) BleNotPairedException(e) else e }

    override suspend fun write(characteristicUuid: String, data: ByteArray) {
        mapAuthFailure { peripheral.write(characteristic(characteristicUuid), data, WriteType.WithResponse) }
    }

    override suspend fun writeWithoutResponse(characteristicUuid: String, data: ByteArray) {
        mapAuthFailure { peripheral.write(characteristic(characteristicUuid), data, WriteType.WithoutResponse) }
    }

    override suspend fun maxWriteLength(): Int = peripheral.maximumWriteValueLengthForType(WriteType.WithoutResponse)

    override fun setFast(fast: Boolean) = peripheral.setFast(fast)

    override suspend fun disconnect() = peripheral.disconnect()

    @OptIn(ExperimentalKableApi::class) // reading the RSSI of a connected peripheral, on Android and Apple
    override suspend fun rssi(): Int = peripheral.rssi()

    override fun close() = peripheral.close()

    private fun characteristic(uuid: String) = characteristicOf(Uuid.parse(BleProtocol.SERVICE_UUID), Uuid.parse(uuid))

    private inline fun mapAuthFailure(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Bluetooth boundary: only an authentication failure is translated, the rest is rethrown as is
            throw if (e.isBleAuthFailure()) BleNotPairedException(e) else e
        }
    }
}
