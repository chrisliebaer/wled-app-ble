import Shared
import SwiftUI

extension NearbyBleBoard {
    var displayName: String {
        name ?? String(localized: "WLED (Bluetooth)")
    }
}

extension BlePairingResult {
    /// What to tell the user after a pairing attempt.
    var message: String {
        if let paired = self as? BlePairingResult.Paired {
            return String(localized: "\(paired.device.displayName) paired")
        }
        if self is BlePairingResult.NotPaired {
            return String(
                localized: "The board refused to pair. Double-click its button to open the pairing window, then try again."
            )
        }
        if self is BlePairingResult.ConnectionFailed {
            return String(localized: "Couldn't connect to the board over Bluetooth.")
        }
        return String(localized: "The board didn't send its details. Try again.")
    }
}

/// Bluetooth signal strength icon, used in place of the Wi-Fi icon for boards reached over BLE.
struct BleSignalIcon: View {
    let level: BleSignalLevel
    let rssi: Int

    var body: some View {
        Image(level.imageName)
            .renderingMode(.template)
            .resizable()
            .scaledToFit()
            .frame(width: 22, height: 22)
            .accessibilityLabel(Text("Bluetooth signal: \(rssi) dBm"))
    }
}

/// A board found over Bluetooth that isn't paired yet.
struct NearbyBoardRow: View {
    let board: NearbyBleBoard

    private var status: LocalizedStringKey {
        if board.isPairing { return "Pairing…" }
        return board.isInList ? "Already in the list, tap to add Bluetooth functionality" : "Found, not paired"
    }

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(board.displayName)
                    .font(.headline)
                Text(status)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            if board.isPairing {
                ProgressView()
            } else {
                BleSignalIcon(level: board.signalLevel, rssi: Int(board.rssi))
            }
        }
        .padding()
        .background(RoundedRectangle(cornerRadius: 20).fill(Color(.secondarySystemBackground)))
        .contentShape(Rectangle())
    }
}

/// The device list's "Found Nearby (Bluetooth)" section; tapping a board pairs it.
struct NearbyBoardsSection: View {
    let boards: [NearbyBleBoard]
    let onPair: (NearbyBleBoard) -> Void

    var body: some View {
        if !boards.isEmpty {
            Section(header: Text("Found Nearby (Bluetooth)")) {
                ForEach(boards, id: \.bleId) { board in
                    Button {
                        onPair(board)
                    } label: {
                        NearbyBoardRow(board: board)
                    }
                    .buttonStyle(.plain)
                    .disabled(board.isPairing)
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets(top: 4, leading: 8, bottom: 4, trailing: 8))
                    .listRowSeparator(.hidden)
                }
            }
        }
    }
}

/// Add-device screen: a Bluetooth scan button next to a menu of the boards found; Add pairs the picked one.
struct NearbyBoardPicker: View {
    @Bindable var viewModel: DeviceAddViewModel

    var body: some View {
        HStack {
            Button {
                viewModel.startBleScan()
            } label: {
                if viewModel.isBleScanning {
                    ProgressView()
                } else {
                    Image(systemName: "antenna.radiowaves.left.and.right")
                }
            }
            .buttonStyle(.borderless)
            .disabled(viewModel.isBleScanning)
            .accessibilityLabel(Text("Scan for Bluetooth boards"))

            Picker("Bluetooth Devices", selection: selection) {
                Text(viewModel.nearbyBoards.isEmpty ? "No boards found yet" : "Choose a board")
                    .tag(String?.none)
                ForEach(viewModel.nearbyBoards, id: \.bleId) { board in
                    Label {
                        Text(board.displayName)
                    } icon: {
                        Image(board.signalLevel.imageName)
                    }
                    .tag(String?.some(board.bleId))
                }
            }
            .pickerStyle(.menu)
        }
    }

    private var selection: Binding<String?> {
        Binding(
            get: { viewModel.selectedBoard?.bleId },
            set: { bleId in
                if let board = viewModel.nearbyBoards.first(where: { $0.bleId == bleId }) {
                    viewModel.selectBoard(board)
                }
            }
        )
    }
}
