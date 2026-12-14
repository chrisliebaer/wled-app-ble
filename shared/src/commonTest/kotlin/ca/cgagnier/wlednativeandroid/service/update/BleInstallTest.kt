package ca.cgagnier.wlednativeandroid.service.update

import ca.cgagnier.wlednativeandroid.model.Asset
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.Version
import ca.cgagnier.wlednativeandroid.model.VersionWithAssets
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.api.github.GithubApi
import ca.cgagnier.wlednativeandroid.service.api.github.KtorGithubApiEndpoints
import ca.cgagnier.wlednativeandroid.service.api.installDeviceHttpClientDefaults
import ca.cgagnier.wlednativeandroid.service.ble.BleFirmwareUpdate
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.ble.BleUpdateObserver
import ca.cgagnier.wlednativeandroid.service.ble.bleHttpClient
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.IOException
import okio.Path
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ca.cgagnier.wlednativeandroid.shared.fileSystem as defaultFileSystem

/** Which way [DeviceUpdateService] installs a firmware: over Wi-Fi or over BLE. */
class BleInstallTest {

    private val fs = defaultFileSystem
    private val cacheDir: Path = okio.FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "wled_ble_${Random.nextLong()}"
    private val asset = Asset(versionId = 1L, name = "WLED_17.0.0_ESP32.bin", size = 0L, downloadUrl = "", assetId = 1)
    private val version = VersionWithAssets(
        Version(
            tagName = "v17.0.0",
            name = "",
            description = "",
            isPrerelease = false,
            publishedDate = "",
            htmlUrl = "",
            repositoryId = 1L,
        ),
        listOf(asset),
    )

    private var macOnWifi: String? = MAC.lowercase()
    private var bleAnswer: BleMessage? = BleMessage(BleProtocol.STATUS_OK, "Success".encodeToByteArray())
    private val wifiUpdates = mutableListOf<String>()
    private val bleRequests = mutableListOf<String>()

    private val observer = object : BleUpdateObserver {
        override fun onStarted() = Unit
        override fun onFinished(device: Device, isOk: Boolean, answer: String) = Unit
    }

    private val wifiClient = HttpClient(
        MockEngine { request ->
            val mac = macOnWifi ?: throw IOException("No route to host")
            if (request.url.encodedPath == "/update") {
                wifiUpdates += request.url.host
                respond("Success")
            } else {
                respond(
                    """{"mac":"$mac","name":"WLED","leds":{},"wifi":{}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        },
    ) { installDeviceHttpClientDefaults() }

    private fun TestScope.service(
        bleId: String? = "11:22:33:44:55:66",
        isBleEnabled: Boolean = true,
        firmware: String = "firmware ${BleProtocol.SERVICE_UUID} more",
    ): DeviceUpdateService {
        val bleClient = bleHttpClient { _, data, onProgress ->
            bleRequests += data.decodeToString()
            onProgress(50)
            bleAnswer
        }
        val service = DeviceUpdateService(
            device = DeviceWithState(Device(macAddress = MAC, address = "192.168.1.5", bleId = bleId)),
            versionWithAssets = version,
            cacheDir = cacheDir,
            deviceApiFactory = DeviceApiFactory(wifiClient),
            githubApi = GithubApi(KtorGithubApiEndpoints(wifiClient)),
            selectedAsset = asset,
            bleSender = BleFirmwareSender(bleClient, BleFirmwareUpdate(backgroundScope, observer)) { isBleEnabled },
        )
        val path = service.getPathForAsset()
        fs.createDirectories(path.parent!!)
        fs.write(path) { writeUtf8(firmware) }
        return service
    }

    @AfterTest
    fun deleteFiles() = fs.deleteRecursively(cacheDir)

    @Test
    fun wifiIsUsedWhenTheBoardAnswersThere() = runTest {
        assertTrue(service().installUpdate().isSuccessful)

        assertEquals(1, wifiUpdates.size)
        assertEquals(emptyList(), bleRequests)
    }

    @Test
    fun bleIsUsedWhenTheBoardDoesNotAnswerOverWifi() = runTest {
        macOnWifi = null
        val progress = mutableListOf<Int>()

        val response = service(firmware = "new").installUpdate { progress += it }

        assertTrue(response.isSuccessful)
        assertEquals(listOf("POST /update?skipValidation=0\nnew"), bleRequests)
        assertEquals(listOf(50), progress)
    }

    @Test
    fun bleIsUsedWhenAnotherDeviceHasTheAddress() = runTest {
        macOnWifi = "ffffffffffff"

        service(firmware = "new").installUpdate(skipValidation = true)

        assertEquals(emptyList(), wifiUpdates)
        assertEquals(listOf("POST /update?skipValidation=1\nnew"), bleRequests)
    }

    @Test
    fun anUnpairedBoardOrDisabledBluetoothOnlyUsesWifi() = runTest {
        macOnWifi = "ffffffffffff" // Would mean BLE for a paired board

        service(bleId = null).installUpdate()
        service(isBleEnabled = false).installUpdate()

        assertEquals(2, wifiUpdates.size)
        assertEquals(emptyList(), bleRequests)
    }

    @Test
    fun aLostConnectionIsAnErrorWithAText() = runTest {
        macOnWifi = null
        bleAnswer = null

        val response = service().installUpdate()

        assertFalse(response.isSuccessful)
        assertTrue(response.errorBody.orEmpty().contains("lost"))
    }

    @Test
    fun theBoardsReasonIsKept() = runTest {
        macOnWifi = null
        val reason = "Enable 'Ignore firmware validation' to proceed anyway."
        bleAnswer = BleMessage(500, reason.encodeToByteArray())

        val response = service().installUpdate()

        assertEquals(reason, response.errorBody)
        assertTrue(DeviceUpdateService.isValidationFailure(response))
    }

    @Test
    fun aPairedBoardWouldLoseBleWithAFirmwareWithoutIt() = runTest {
        assertFalse(service().wouldLoseBle())
        assertTrue(service(firmware = "no support").wouldLoseBle())
        assertFalse(service(firmware = "no support", bleId = null).wouldLoseBle())
        assertFalse(service(firmware = "no support", isBleEnabled = false).wouldLoseBle())
    }

    private companion object {
        const val MAC = "AABBCCDDEEFF"
    }
}
