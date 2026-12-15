import Foundation
import Shared
import SnapshotTesting
import SwiftUI
import Testing
import UIKit
@testable import WLED

@MainActor
struct SettingsSnapshotTests {

    @Test func testSettingsLightSnapshot() {
        assertSettingsSnapshot(style: .light)
    }

    @Test func testSettingsDarkSnapshot() {
        assertSettingsSnapshot(style: .dark)
    }

    @Test func testSettingsWinterHolidaysDarkSnapshot() {
        assertSettingsSnapshot(
            style: .dark,
            holidayTheme: .winterHolidays,
            holidayThemeOverride: .winterHolidays
        )
    }

    @Test func testSettingsBluetoothOnlySnapshot() {
        // Tall enough to show the Beta section, where the Bluetooth settings are
        assertSettingsSnapshot(style: .light, bluetoothEnabled: true, height: 1400)
    }

    // MARK: - Helpers

    private func assertSettingsSnapshot(
        style: UIUserInterfaceStyle,
        holidayTheme: HolidayTheme? = nil,
        holidayThemeOverride: HolidayTheme? = nil,
        bluetoothEnabled: Bool = false,
        height: CGFloat? = nil,
        fileID: StaticString = #fileID,
        file: StaticString = #filePath,
        testName: String = #function,
        line: UInt = #line,
        column: UInt = #column
    ) {
        let view = Settings(
            showHiddenDevices: .constant(false),
            showOfflineDevicesLast: .constant(true),
            theme: .constant(.auto),
            autoDiscovery: .constant(true),
            holidayThemesEnabled: .constant(true),
            holidayThemeOverride: .constant(holidayThemeOverride),
            soundSyncBetaEnabled: .constant(false),
            bluetoothEnabled: .constant(bluetoothEnabled),
            connectionPreference: .constant(.bluetoothOnly),
            onShowChangelog: {},
            appVersion: "7.2.0",
            buildNumber: "100",
            isDebugBuild: false
        )
        .environment(\.activeHolidayTheme, holidayTheme)
        .environment(\.holidayAnimationStaticTime, 2.4)
        .tint(holidayTheme?.accentColor)
        var config = ViewImageConfig.iPhone13Pro
        if let height { config.size = CGSize(width: config.size?.width ?? 390, height: height) }

        assertSnapshot(
            of: view,
            as: .image(
                drawHierarchyInKeyWindow: true,
                precision: 0.99,
                layout: .device(config: config),
                traits: UITraitCollection(userInterfaceStyle: style)
            ),
            named: "1",
            fileID: fileID,
            file: file,
            testName: testName,
            line: line,
            column: column
        )
    }
}
