import Foundation
import Shared
import UIKit
import UserNotifications

/// Tells the user the result of a firmware update over BLE, which goes on when they leave the app. iOS keeps the app
/// running meanwhile because of the `bluetooth-central` background mode.
final class BleUpdateNotifier: NSObject, BleUpdateObserver, UNUserNotificationCenterDelegate {
    private static let urlKey = "url"

    override init() {
        super.init()
        UNUserNotificationCenter.current().delegate = self
    }

    func onStarted() {
        // Asks once; without permission, nothing is shown
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    func onFinished(device: Device, isOk: Bool, answer: String) {
        let request = UNNotificationRequest(
            identifier: "bleUpdate",
            content: Self.content(device: device, isOk: isOk, answer: answer),
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request)
    }

    static func content(device: Device, isOk: Bool, answer: String) -> UNMutableNotificationContent {
        let name = device.displayName
        let content = UNMutableNotificationContent()
        content.sound = .default
        if isOk {
            content.title = String(localized: "\(name) was updated")
        } else {
            content.title = String(localized: "Updating \(name) failed")
            content.body = answer.isEmpty ? String(localized: "The connection to the board was lost.") : answer
        }
        content.userInfo[urlKey] = "wled://device/\(device.macAddress)"
        return content
    }

    // MARK: - UNUserNotificationCenterDelegate

    /// Also while the app is open: the user may have left the device's page.
    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .list, .sound])
    }

    /// Opens the device.
    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let text = response.notification.request.content.userInfo[Self.urlKey] as? String
        if let url = text.flatMap(URL.init(string:)) {
            Task { @MainActor in
                await UIApplication.shared.open(url)
            }
        }
        completionHandler()
    }
}
