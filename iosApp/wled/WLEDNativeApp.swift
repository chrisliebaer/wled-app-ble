import Shared
import SwiftUI

@main
struct WLEDNativeApp: App {
    /// Set by xcodebuild when the app is launched as a unit test host. In that case the real UI is skipped so
    /// tests don't open live device connections, run discovery, or fetch releases from GitHub.
    private static let isRunningUnitTests = ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil

    init() {
        // At every launch: iOS also relaunches the app in the background for the widgets' Bluetooth scan
        if !Self.isRunningUnitTests { WidgetBroadcastScan.shared.start() }
    }

    var body: some Scene {
        WindowGroup {
            if Self.isRunningUnitTests {
                EmptyView()
            } else {
                DeviceListView(database: .shared)
                    .task {
                        await SoundSyncManager.shared.endStaleLiveActivitiesIfNeeded()
                        await AppDatabase.shared.refreshVersionsIfNeeded()
                    }
            }
        }
    }
}
