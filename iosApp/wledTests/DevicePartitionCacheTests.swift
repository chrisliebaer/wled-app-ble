import Shared
import Testing
@testable import WLED

@MainActor
struct DevicePartitionCacheTests {

    private let device = Device(
        macAddress: "AA:BB:CC:DD:EE:01",
        address: "192.168.1.10",
        isHidden: false,
        originalName: "WLED"
    )
    private let bleLink = ConnectionLink(transport: .ble, bleRssi: KotlinInt(int: -66), needsRePairing: false)

    private func shared(link: ConnectionLink) -> Shared.DeviceWithState {
        Shared.DeviceWithState(
            device: device,
            stateInfo: nil,
            websocketStatus: .connected,
            updateVersionTag: nil,
            link: link,
            broadcast: nil,
            connectionPreference: .preferWifi
        )
    }

    @Test func newDevicesGetTheirLink() {
        let cache = DevicePartitionCache()

        let wrappers = cache.sync([shared(link: bleLink)])

        #expect(wrappers.first?.link == bleLink)
    }

    @Test func knownDevicesGetTheirNewLink() {
        let cache = DevicePartitionCache()
        cache.sync([shared(link: ConnectionLink(transport: .wifi, bleRssi: nil, needsRePairing: false))])

        let wrappers = cache.sync([shared(link: bleLink)])

        #expect(wrappers.first?.link == bleLink)
    }
}
