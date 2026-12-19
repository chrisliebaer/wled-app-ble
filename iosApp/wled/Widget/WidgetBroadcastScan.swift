import CoreBluetooth
import OSLog
import Shared
import UIKit
import WidgetKit

/// Listens for the boards' broadcasts while the app is in the background, so a widget shows its board's state when the
/// phone comes into range. Mirrors Android's `WidgetBroadcastScan`.
///
/// iOS keeps scanning for the WLED service in the background (`bluetooth-central` mode), and relaunches the app for it
/// after iOS itself ended the app (state restoration), but not after the user closed it in the app switcher. In the
/// background iOS reports a board mostly once, when it comes into range. Runs while there are WLED widgets and the app
/// may use Bluetooth; it never asks for that itself (``BluetoothAuthorization`` does). While the app is active it
/// updates the widgets itself, so what is heard then is ignored.
@MainActor
final class WidgetBroadcastScan: NSObject {
    static let shared = WidgetBroadcastScan()

    private static let restoreIdentifier = "ca.cgagnier.wled-native.widget-broadcast-scan"
    private static let serviceUuid = CBUUID(string: BleProtocol.shared.SERVICE_UUID)
    nonisolated private static let logger = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "ca.cgagnier.wled-native",
        category: "WidgetBroadcastScan"
    )

    private let controller: WledWidgetController
    private var central: CBCentralManager?

    init(controller: WledWidgetController = .shared) {
        self.controller = controller
    }

    /// Starts listening, or stops when there are no widgets any more. Called at launch (also when iOS relaunches the
    /// app for Bluetooth) and whenever the app becomes active.
    func start() {
        guard CBManager.authorization == .allowedAlways else { return }
        Task {
            let widgets = (try? await WidgetCenter.shared.currentConfigurations()) ?? []
            update(hasWidgets: widgets.contains { $0.kind == WledWidgetSnapshotStore.widgetKind })
        }
    }

    private func update(hasWidgets: Bool) {
        if !hasWidgets {
            central?.stopScan()
            return
        }
        if let central {
            scanIfPoweredOn(central)
        } else {
            central = CBCentralManager(
                delegate: self,
                queue: nil,
                options: [
                    CBCentralManagerOptionRestoreIdentifierKey: Self.restoreIdentifier,
                    CBCentralManagerOptionShowPowerAlertKey: false
                ]
            )
        }
    }

    private func scanIfPoweredOn(_ central: CBCentralManager) {
        guard central.state == .poweredOn, !central.isScanning else { return }
        central.scanForPeripherals(withServices: [Self.serviceUuid])
    }

    /// The board's MAC address and state in `manufacturerData` as CoreBluetooth gives it: the company ID first.
    nonisolated static func broadcast(fromManufacturerData manufacturerData: Data, rssi: Int32) -> (mac: String, broadcast: BleBroadcast)? {
        let companyId = Int32(BleBroadcast.companion.COMPANY_ID)
        let bytes = [UInt8](manufacturerData)
        guard bytes.count > 2, Int32(bytes[0]) | Int32(bytes[1]) << 8 == companyId else { return nil }
        let payload = KotlinByteArray(size: Int32(bytes.count - 2))
        for (index, byte) in bytes.dropFirst(2).enumerated() {
            payload.set(index: Int32(index), value: Int8(bitPattern: byte))
        }
        guard let mac = BleBroadcast.companion.parseMacAddress(data: payload),
              let broadcast = BleBroadcast.companion.parse(data: payload, rssi: rssi) else { return nil }
        return (mac, broadcast)
    }
}

// CoreBluetooth calls these on the main queue (queue: nil above)
extension WidgetBroadcastScan: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated {
            // The stored manager (the same one): the parameter may not be passed into the main actor
            if let central = self.central { scanIfPoweredOn(central) }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        Self.logger.debug("Relaunched for the widgets' background scan")
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        guard let data = advertisementData[CBAdvertisementDataManufacturerDataKey] as? Data,
              let heard = Self.broadcast(fromManufacturerData: data, rssi: RSSI.int32Value) else { return }
        MainActor.assumeIsolated {
            guard UIApplication.shared.applicationState != .active else { return }
            let controller = controller
            Task {
                await controller.showBroadcast(macAddress: heard.mac, broadcast: heard.broadcast)
            }
        }
    }
}
