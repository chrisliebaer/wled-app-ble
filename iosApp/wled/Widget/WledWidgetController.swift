import Foundation
import OSLog
import Shared

/// Controller responsible for fetching and mutating WLED device state for iOS widgets and App Intents.
///
/// Mirrors Android's `WledWidgetManager` and `WledControlsService` using `:shared`'s `DeviceRepository`,
/// `DeviceStateRequest`, `WidgetSnapshot`, and `BrightnessUtils`.
struct WledWidgetController: Sendable {
    static let shared = WledWidgetController()

    private static let logger = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "ca.cgagnier.wled-native",
        category: "WledWidgetController"
    )

    /// An unchanged broadcast updates the widget only after this time, for its "updated" time.
    static let unchangedBroadcastMilliseconds: Int64 = 30_000

    private let database: AppDatabase
    private let snapshotStore: WledWidgetSnapshotStore

    init(
        database: AppDatabase = .shared,
        snapshotStore: WledWidgetSnapshotStore = .shared
    ) {
        self.database = database
        self.snapshotStore = snapshotStore
    }

    /// Refreshes the state of a device over Wi-Fi or BLE and returns an updated `WidgetSnapshot`.
    func refreshDevice(
        macAddress: String,
        fallbackAddress: String? = nil,
        reloadTimelines: Bool = true
    ) async -> WidgetSnapshot? {
        await sendRequest(
            macAddress: macAddress,
            fallbackAddress: fallbackAddress,
            reloadTimelines: reloadTimelines
        )
    }

    /// Shows `broadcast`, heard in the background (`WidgetBroadcastScan`), on the widgets of the device with
    /// `macAddress`. Skipped when the widget shows the same and was updated within ``unchangedBroadcastMilliseconds``.
    /// Mirrors Android's `WledWidgetManager.showBroadcast`.
    /// - Returns: Whether the widgets were updated.
    @discardableResult
    func showBroadcast(
        macAddress: String,
        broadcast: BleBroadcast,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) async -> Bool {
        await database.waitUntilReady()
        guard let device = try? await database.deviceRepository.findDeviceByMacAddress(address: macAddress) else {
            return false
        }
        let cached = snapshotStore.load(macAddress: macAddress)
        let snapshot = WidgetSnapshotKt.createWidgetSnapshotFromState(
            device: device,
            targetAddress: device.address,
            defaultName: Device.defaultDisplayName,
            state: broadcast.state,
            isOnline: true,
            macAddress: macAddress,
            fallbackIsOn: false,
            fallbackColor: cached?.color ?? -1,
            fallbackSignalLevel: cached?.signalLevel ?? .good,
            now: nowMs,
            bleRssi: KotlinInt(int: broadcast.rssi)
        )
        let next = WledWidgetData(snapshot: snapshot)
        if let cached, cached.hasSameVisibleState(as: next),
           nowMs - cached.lastUpdated < Self.unchangedBroadcastMilliseconds {
            return false
        }
        snapshotStore.save(next)
        return true
    }

    /// Explicitly turns a device on or off and returns the updated `WidgetSnapshot`.
    func setPower(
        macAddress: String,
        isOn: Bool,
        fallbackAddress: String? = nil,
        fallbackIsOn: Bool? = nil
    ) async -> WidgetSnapshot? {
        await sendRequest(
            macAddress: macAddress,
            fallbackAddress: fallbackAddress,
            desiredIsOn: isOn,
            fallbackIsOn: fallbackIsOn
        )
    }

    /// Fetches the current device state and toggles its power on or off.
    func togglePower(macAddress: String, fallbackAddress: String? = nil) async -> WidgetSnapshot? {
        let current = await refreshDevice(
            macAddress: macAddress,
            fallbackAddress: fallbackAddress,
            reloadTimelines: false
        )
        guard let current, current.isOnline else {
            if current != nil {
                snapshotStore.reloadTimelines()
            }
            return current
        }
        return await setPower(
            macAddress: macAddress,
            isOn: !current.isOn,
            fallbackAddress: current.address,
            fallbackIsOn: current.isOn
        )
    }

    /// Sets a device's brightness from a percentage (`0...100`), converting to WLED's `0...255` range
    /// via `:shared`'s `BrightnessUtilsKt.percentToBrightness`.
    func setBrightness(
        macAddress: String,
        percent: Int,
        fallbackAddress: String? = nil
    ) async -> WidgetSnapshot? {
        let wledBrightness = BrightnessUtilsKt.percentToBrightness(percent: Float(percent))
        return await sendRequest(
            macAddress: macAddress,
            fallbackAddress: fallbackAddress,
            desiredIsOn: wledBrightness > 0,
            desiredBrightness: wledBrightness
        )
    }

    /// - Returns: `nil` when the device has no address, or is in range but couldn't be changed.
    private func sendRequest(
        macAddress: String,
        fallbackAddress: String?,
        desiredIsOn: Bool? = nil,
        desiredBrightness: Int32? = nil,
        fallbackIsOn: Bool? = nil,
        reloadTimelines: Bool = true
    ) async -> WidgetSnapshot? {
        await database.waitUntilReady()
        let device = try? await database.deviceRepository.findDeviceByMacAddress(address: macAddress)
        let cached = snapshotStore.load(macAddress: macAddress)

        guard let targetAddress = device?.address ?? fallbackAddress ?? cached?.address,
              !targetAddress.isEmpty || device?.bleId?.isEmpty == false else {
            Self.logger.warning("No address found for device MAC \(macAddress)")
            return nil
        }

        let reached = try? await database.deviceStateRequest.send(
            device: device,
            address: targetAddress,
            patch: JsonPost(
                isOn: desiredIsOn.map(KotlinBoolean.init(bool:)),
                brightness: desiredBrightness.map(KotlinInt.init(int:)),
                presetId: nil,
                segments: nil,
                nightlight: nil,
                verbose: true
            )
        )
        let state = reached?.state
        let isOnline = state != nil
        let effectiveFallbackIsOn = fallbackIsOn ?? cached?.isOn ?? false

        let snapshot = WidgetSnapshotKt.createWidgetSnapshotFromState(
            device: device,
            targetAddress: targetAddress,
            defaultName: Device.defaultDisplayName,
            state: state,
            isOnline: isOnline,
            macAddress: macAddress,
            fallbackIsOn: isOnline ? (desiredIsOn ?? effectiveFallbackIsOn) : effectiveFallbackIsOn,
            fallbackColor: cached?.color ?? -1,
            fallbackSignalLevel: cached?.signalLevel ?? .good,
            now: Int64(Date().timeIntervalSince1970 * 1000),
            bleRssi: reached?.bleRssi
        )
        snapshotStore.save(snapshot, reloadTimelines: reloadTimelines)
        return reached?.isApplied == false ? nil : snapshot
    }
}
