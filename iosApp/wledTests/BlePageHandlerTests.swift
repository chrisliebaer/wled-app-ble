import Foundation
import Shared
import SwiftUI
import Testing
import WebKit
@testable import WLED

/// Loads pages of a simulated board into a real web view.
@MainActor
struct BlePageHandlerTests {
    private static let loadTimeout: Duration = .seconds(60)

    /// Loads a plain page once, before the tests: in a fresh simulator, WebKit's processes have taken more than 40 s
    /// to start.
    private static let webKitStart = Task { @MainActor in
        let start = ContinuousClock.now
        let webView = WKWebView()
        webView.loadHTMLString("<title>Plain</title>", baseURL: nil)
        try await waitUntil(timeout: .seconds(240)) { webView.title == "Plain" && !webView.isLoading }
        print("WebKit has loaded a plain page after \(ContinuousClock.now - start)")
    }

    private let board = SimulatedBoard()
    private let webView: WKWebView
    private let handler = BlePageHandler()
    private let pageUrl = BlePageKt.blePageUrl(macAddress: "AABBCCDDEEFF")

    init() async throws {
        try await Self.webKitStart.value
        let configuration = WKWebViewConfiguration()
        handler.add(to: configuration)
        handler.source = board
        webView = WKWebView(frame: .zero, configuration: configuration)
    }

    @Test func pageIsLoadedFromTheBoard() async throws {
        try await openPage()

        #expect(try await run("return document.title") as? String == "Board")
        #expect(board.requests.first == "GET /")
    }

    @Test func pageReadsJson() async throws {
        try await openPage()

        let result = try await run("return (await (await fetch('/json/eff?page=1')).json()).length")

        #expect(result as? Int == 2)
        #expect(board.requests.contains("GET /json/eff?page=1"))
    }

    @Test func pageReadsBytes() async throws {
        try await openPage()

        let result = try await run("return new Uint8Array(await (await fetch('/live')).arrayBuffer()).join()")

        #expect(result as? String == "76,1,255,0,128")
    }

    @Test func postGoesThroughTheBridgeWithItsBody() async throws {
        try await openPage()

        let result = try await run("""
            const response = await fetch('/json/si', {method: 'POST', body: '{"on":true}'});
            return response.status + " " + await response.text();
            """)

        #expect(result as? String == "200 done")
        let message = try #require(board.messages.first)
        #expect(message.contains("/json/si"))
        #expect(message.contains("on"))
    }

    @Test func updatesOfTheBoardReachThePagesWebSocket() async throws {
        try await openPage()

        let result = try await run("""
            const socket = new WebSocket("ws://" + location.hostname + "/ws");
            return await new Promise((resolve) => { socket.onmessage = (event) => resolve(event.data); });
            """)

        #expect(result as? String == "changed")
    }

    @Test func answerForAnEarlierPageIsIgnored() async throws {
        try await openPage()

        let result = try await run("""
            const own = window.wledBle.page;
            const answer = fetch('/json/si', {method: 'POST', body: '{}'}).then(() => "answered");
            window.wledBle.page = -1;
            const timeout = new Promise((resolve) => setTimeout(() => resolve("ignored"), 1000));
            const result = await Promise.race([answer, timeout]);
            window.wledBle.page = own;
            return result;
            """)

        #expect(result as? String == "ignored")
    }

    @Test func wifiPageHasNoBridge() async throws {
        webView.loadHTMLString("<title>Wi-Fi</title>", baseURL: URL(string: "http://192.168.1.50/"))
        try await waitUntil(timeout: Self.loadTimeout) { webView.title == "Wi-Fi" && !webView.isLoading }

        #expect(try await run("return typeof window.wledBle") as? String == "undefined")
    }

    @Test func pageWithoutAnAnswerShowsTheErrorScreen() async throws {
        board.isReachable = false
        var isError = false
        let coordinator = WLED.WebView.Coordinator(
            WLED.WebView(
                url: nil,
                reload: .constant(false),
                isError: Binding(get: { isError }, set: { isError = $0 }),
                isLoading: .constant(false),
                isDownloading: .constant(false),
                downloadCompleted: { _ in }
            )
        )
        webView.navigationDelegate = coordinator

        webView.load(URLRequest(url: try #require(URL(string: pageUrl))))

        try await waitUntil(timeout: Self.loadTimeout) { isError }
    }

    @Test func downloadedFileKeepsItsName() async throws {
        let url = try #require(URL(string: pageUrl + "edit?func=download&path=%2Fpresets.json"))

        let file = try #require(await handler.file(at: url))

        #expect(file.name == "presets.json")
        #expect(file.content == Data("{}".utf8))
        #expect(board.requests == ["GET /edit?func=download&path=%2Fpresets.json"])
    }

    // MARK: - Helpers

    private func openPage() async throws {
        webView.load(URLRequest(url: try #require(URL(string: pageUrl))))
        try await waitUntil(timeout: Self.loadTimeout) { webView.title == "Board" && !webView.isLoading }
    }

    private func run(_ script: String) async throws -> Any? {
        try await webView.callAsyncJavaScript(script, arguments: [:], in: nil, contentWorld: .page)
    }
}

@MainActor
private final class SimulatedBoard: BlePageSource {
    var isReachable = true
    private(set) var requests: [String] = []
    private(set) var messages: [String] = []

    func load(method: String, path: String) async throws -> BlePageResponse {
        requests.append("\(method) \(path)")
        guard isReachable else { return response(status: 503, "text/plain", Data()) }
        if path == "/" { return response("text/html", Data("<title>Board</title>".utf8)) }
        if path.hasPrefix("/json") { return response("application/json", Data("[1,2]".utf8)) }
        if path == "/live" { return response("application/octet-stream", Data([76, 1, 255, 0, 128])) }
        if path.hasPrefix("/edit") {
            return response("application/json", Data("{}".utf8), "attachment; filename=\"presets.json\"")
        }
        return response(status: 404, "text/plain", Data())
    }

    func messages(after message: String, receive: (String) async -> Void) async {
        if message == BlePageBridgeKt.BLE_UPDATES_REQUEST {
            await receive(#"{"update":"changed"}"#)
            return
        }
        messages.append(message)
        let request = try? JSONSerialization.jsonObject(with: Data(message.utf8)) as? [String: Any]
        let id = request?["id"] as? Int ?? 0
        await receive(#"{"id":\#(id),"status":200,"type":"text/plain","body":"done"}"#)
    }

    private func response(
        status: Int32 = 200,
        _ mimeType: String,
        _ content: Data,
        _ disposition: String? = nil
    ) -> BlePageResponse {
        let body = KotlinByteArray(size: Int32(content.count))
        for (index, byte) in content.enumerated() {
            body.set(index: Int32(index), value: Int8(bitPattern: byte))
        }
        return BlePageResponse(status: status, mimeType: mimeType, body: body, disposition: disposition)
    }
}
