//
//  Settings.swift
//  WLED
//
//  Created by Christophe Gagnier on 2025-12-28.
//

import SwiftUI
import Shared

struct Settings: View {
    @Binding var showHiddenDevices: Bool
    @Binding var showOfflineDevicesLast: Bool
    @Binding var theme: ThemeSettings
    @Binding var autoDiscovery: Bool
    @Binding var holidayThemesEnabled: Bool
    @Binding var holidayThemeOverride: HolidayTheme?
    @Binding var soundSyncBetaEnabled: Bool
    @Binding var bluetoothEnabled: Bool
    @Binding var connectionPreference: ConnectionPreference
    /// Bluetooth access was refused; only the Settings app can change it.
    var isBluetoothDenied: Bool = false
    var onOpenAppSettings: (() -> Void)?
    var onShowChangelog: (() -> Void)?
    /// Injectable so snapshot tests don't change with every release.
    var appVersion: String = Bundle.main.appVersionName
    var buildNumber: String = Bundle.main.appBuildNumber
    #if DEBUG
    var isDebugBuild: Bool = true
    #else
    var isDebugBuild: Bool = false
    #endif

    // Environment to dismiss the sheet
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Section("View Options") {
                    Toggle(isOn: $showHiddenDevices) {
                        Label("Show Hidden Devices", systemImage: "eye")
                    }

                    Toggle(isOn: $showOfflineDevicesLast) {
                        Label("Show Offline Devices Last", systemImage: "wifi.slash")
                    }
                }

                Section {
                    Toggle(isOn: $autoDiscovery) {
                        Label("Automatically Discover New Devices", systemImage: "antenna.radiowaves.left.and.right")
                    }
                } footer: {
                    Text("When disabled, pull down on the device list to scan manually.")
                }

                Section("Theme") {
                    Picker("Theme", selection: $theme) {
                        ForEach(ThemeSettings.allCases) { option in
                            Text(LocalizedStringKey(option.nameKey))
                                .tag(option)
                        }
                    }
                    .pickerStyle(.inline)
                    .labelsHidden()
                }

                Section {
                    Toggle(isOn: $holidayThemesEnabled) {
                        Label("Enable Holiday Themes", systemImage: "party.popper")
                    }

                    if holidayThemesEnabled {
                        Picker("Holiday Theme Override", selection: $holidayThemeOverride) {
                            Text("Automatic").tag(HolidayTheme?.none)
                            ForEach(HolidayTheme.allCases) { option in
                                Text(option.localizedName).tag(Optional(option))
                            }
                        }
                    }
                } header: {
                    Text("Holiday Themes")
                } footer: {
                    Text("Show seasonal animations and festive accents during holidays.")
                }

                Section {
                    Toggle(isOn: $soundSyncBetaEnabled) {
                        Label("Sound Sync (Beta)", systemImage: "waveform")
                    }

                    Toggle(isOn: $bluetoothEnabled) {
                        Label("Enable Bluetooth (BLE)", systemImage: "dot.radiowaves.left.and.right")
                    }

                    if bluetoothEnabled {
                        Picker("Connection", selection: $connectionPreference) {
                            Text("Prefer Wi-Fi").tag(ConnectionPreference.preferWifi)
                            Text("Prefer Bluetooth").tag(ConnectionPreference.preferBluetooth)
                            Text("Bluetooth Only").tag(ConnectionPreference.bluetoothOnly)
                        }
                    }

                    if isBluetoothDenied, let onOpenAppSettings {
                        Button {
                            onOpenAppSettings()
                        } label: {
                            Label("Open Settings", systemImage: "gear")
                        }
                    }
                } header: {
                    Text("Beta Features")
                } footer: {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Activate the sound sync beta to try this feature early.")
                        if isBluetoothDenied {
                            Text("Bluetooth access denied. Allow it in the Settings app to use this feature.")
                        } else if bluetoothEnabled && connectionPreference == .bluetoothOnly {
                            Text("Devices paired over Bluetooth never use Wi-Fi.")
                        } else if bluetoothEnabled && connectionPreference == .preferBluetooth {
                            Text("Use Wi-Fi only when a paired device can't be reached over Bluetooth.")
                        } else {
                            Text("Control devices over Bluetooth when they can't be reached over Wi-Fi.")
                        }
                    }
                }

                Section {
                    if let onShowChangelog {
                        Button {
                            onShowChangelog()
                        } label: {
                            Label("Show Changelog", systemImage: "sparkles")
                        }
                    }

                    if let url = URL(string: "https://kno.wled.ge/") {
                        Link(destination: url) {
                            Label("WLED Documentation", systemImage: "questionmark.circle")
                        }
                    }
                } header: {
                    Text("About")
                } footer: {
                    VStack(alignment: .center) {
                        Text("Made by Moustachauve")
                        HStack(spacing: 6) {
                            let versionText = String(localized: "Version \(appVersion) (\(buildNumber))")
                            Text(isDebugBuild ? "\(versionText) - debug" : versionText)
                            if Bundle.isBetaVersion(appVersion) {
                                BetaBadgeView(style: .inline)
                            }
                        }
                    }
                    .frame(maxWidth: .infinity)
                }

            }
            .animation(.default, value: holidayThemesEnabled)
            .animation(.default, value: bluetoothEnabled)
            .holidayFormSurface()
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") {
                        dismiss()
                    }
                }
            }
        }
        .presentationDragIndicator(.visible)
    }
}

#Preview {
    Settings(
        showHiddenDevices: .constant(true),
        showOfflineDevicesLast: .constant(true),
        theme: .constant(.auto),
        autoDiscovery: .constant(true),
        holidayThemesEnabled: .constant(true),
        holidayThemeOverride: .constant(nil),
        soundSyncBetaEnabled: .constant(false),
        bluetoothEnabled: .constant(false),
        connectionPreference: .constant(.preferWifi)
    )
}
