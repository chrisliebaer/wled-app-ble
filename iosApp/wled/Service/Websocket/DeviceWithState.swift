import Foundation
import SwiftUI
import Observation
import Shared

typealias WebsocketStatus = Shared.WebsocketStatus

extension WebsocketStatus {
    func toString() -> String {
        switch self {
        case .connected: return "Connected"
        case .connecting: return "Connecting"
        case .disconnected: return "Disconnected"
        }
    }
}

@MainActor
@Observable
final class DeviceWithState: Identifiable {

    var device: Device
    var stateInfo: DeviceStateInfo?
    var websocketStatus: WebsocketStatus = .disconnected
    var availableUpdateVersion: String?
    /// How the device is reached: Wi-Fi or BLE (with its signal), and whether it needs re-pairing.
    var link = ConnectionLink(transport: .wifi, bleRssi: nil, needsRePairing: false)

    /// What the board sends to all phones nearby, while it isn't connected but in range.
    var broadcast: BleBroadcast?

    /// Whether the device is reached over Wi-Fi or Bluetooth first, or over Bluetooth only.
    var connectionPreference: ConnectionPreference = .preferWifi

    nonisolated let id: String

    init(initialDevice: Device) {
        self.device = initialDevice
        self.id = initialDevice.macAddress
    }

    // MARK: - Calculated properties

    var isOnline: Bool {
        return websocketStatus == .connected
    }

    /// Not connected, but in range: `state` is current.
    var isNearby: Bool {
        return !isOnline && broadcast != nil
    }

    /// In range, but another phone is connected to it over BLE, so this one can't.
    var isInUseElsewhere: Bool {
        return !isOnline && broadcast?.isBusy == true
    }

    /// The device's state as far as known: what it broadcasts while nearby, otherwise the last one received.
    var state: Shared.State? {
        return (isNearby ? broadcast?.state : nil) ?? stateInfo?.state
    }

    var isAPMode: Bool {
        return device.macAddress == DeviceKt.AP_MODE_MAC_ADDRESS
    }

    var hasUpdateAvailable: Bool {
        return !(availableUpdateVersion ?? "").isEmpty
    }

    /// The shared representation, for `:shared`'s functions.
    var shared: Shared.DeviceWithState {
        Shared.DeviceWithState(
            device: device,
            stateInfo: stateInfo,
            websocketStatus: websocketStatus,
            updateVersionTag: availableUpdateVersion,
            link: link,
            broadcast: broadcast,
            connectionPreference: connectionPreference
        )
    }

    // MARK: - Helper Functions

    /**
     * Get a DeviceWithState that can be used to represent a temporary WLED device in AP mode.
     */
    static func getApModeDeviceWithState() -> DeviceWithState {
        let device = Device(
            macAddress: DeviceKt.AP_MODE_MAC_ADDRESS,
            address: DeviceKt.DEFAULT_WLED_AP_IP
        )
        let deviceWithState = DeviceWithState(initialDevice: device)
        deviceWithState.websocketStatus = .connected

        return deviceWithState
    }

    // MARK: Color handling

    var currentColor: Color {
        let uiColor = UIColor(rgb: Int(device.getColor(state: state)))

        if isOnline || isNearby {
            return Color(uiColor)
        }

        let hsba = uiColor.hsbaComponents ?? HSBA(h: 0, s: 0, b: 0, a: 1)

        // Return a new Color with 0 saturation (Gray), preserving brightness
        return Color(hue: hsba.h, saturation: 0, brightness: hsba.b, opacity: Double(hsba.a))
    }
}

// MARK: - Hashable & Equatable Conformance
extension DeviceWithState: Hashable {
    // Two instances are equal if they represent the same device (same MAC address)
    nonisolated static func == (lhs: DeviceWithState, rhs: DeviceWithState) -> Bool {
        return lhs.id == rhs.id
    }

    // Hash based on the device's MAC address
    nonisolated func hash(into hasher: inout Hasher) {
        hasher.combine(id)
    }
}
