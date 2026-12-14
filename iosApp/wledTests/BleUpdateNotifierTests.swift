import Foundation
import Shared
import Testing
import UserNotifications
@testable import WLED

struct BleUpdateNotifierTests {
    private let device = Device(
        macAddress: "AABBCCDDEEFF",
        address: "192.168.1.50",
        originalName: "WLED",
        customName: "Car"
    )

    @Test func successNamesTheDeviceAndOpensIt() throws {
        let content = BleUpdateNotifier.content(device: device, isOk: true, answer: "Update successful!")

        #expect(content.title.contains("Car"))
        #expect(content.body.isEmpty)
        let url = try #require((content.userInfo["url"] as? String).flatMap(URL.init(string:)))
        #expect(WledWidgetData.parseDeepLinkMacAddress(url) == "AABBCCDDEEFF")
    }

    @Test func refusalShowsTheBoardsAnswer() {
        let content = BleUpdateNotifier.content(device: device, isOk: false, answer: "Wrong release")

        #expect(content.body == "Wrong release")
    }

    @Test func lostConnectionIsExplained() {
        #expect(!BleUpdateNotifier.content(device: device, isOk: false, answer: "").body.isEmpty)
    }
}
