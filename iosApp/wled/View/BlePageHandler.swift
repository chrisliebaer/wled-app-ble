import Foundation
import Shared
@preconcurrency import WebKit

/// What answers a device page loaded over BLE: the board (`BleDevicePage`), or a simulated one in tests.
@MainActor
protocol BlePageSource {
    /// Answers the web view's own requests (pages, scripts, `fetch()` without a body).
    func load(method: String, path: String) async throws -> BlePageResponse

    /// Passes everything to `receive` that the page's bridge script gets after `message`.
    func messages(after message: String, receive: (String) async -> Void) async
}

extension BleDevicePage: BlePageSource {
    func messages(after message: String, receive: (String) async -> Void) async {
        for await answer in messages(message: message) {
            await receive(answer)
        }
    }
}

/// Connects a web view to `:shared`'s page code for pages loaded over BLE: answers their requests, and passes
/// messages between `BLE_BRIDGE_SCRIPT` and the app. Pages loaded over Wi-Fi aren't affected.
@MainActor
final class BlePageHandler: NSObject, WKURLSchemeHandler, WKScriptMessageHandler {
    var source: (any BlePageSource)?

    /// Requests the web view still waits for: it may not get an answer to one it has stopped.
    private var waiting: Set<ObjectIdentifier> = []
    private var updates: Task<Void, Never>?

    /// Gives the bridge script the channel it expects (`window.wledBle`). Answers go to the page that sent the
    /// message only (`page`): each page counts its messages from 1.
    private static let script = """
        if (location.protocol === "\(BlePage_iosKt.BLE_PAGE_SCHEME):") {
          const page = Math.random();
          const handler = window.webkit.messageHandlers.\(BlePageBridgeKt.BLE_BRIDGE_NAME);
          window.\(BlePageBridgeKt.BLE_BRIDGE_NAME) = {page, postMessage: (text) => handler.postMessage({page, text})};
        }

        """ + BlePageBridgeKt.BLE_BRIDGE_SCRIPT

    private static let replyScript = """
        const bridge = window.\(BlePageBridgeKt.BLE_BRIDGE_NAME);
        if (bridge && bridge.page === page) bridge.onmessage({data: text});
        """

    func add(to configuration: WKWebViewConfiguration) {
        configuration.setURLSchemeHandler(self, forURLScheme: BlePage_iosKt.BLE_PAGE_SCHEME)
        let controller = configuration.userContentController
        controller.add(self, name: BlePageBridgeKt.BLE_BRIDGE_NAME)
        controller.addUserScript(
            WKUserScript(source: Self.script, injectionTime: .atDocumentStart, forMainFrameOnly: false)
        )
    }

    /// Stops passing on the board's updates.
    func close() {
        updates?.cancel()
        updates = nil
    }

    /// Loads a file for a download.
    func file(at url: URL) async -> (name: String, content: Data)? {
        guard let response = try? await source?.load(method: "GET", path: url.pathAndQuery),
              response.status == BleProtocol.shared.STATUS_OK else {
            return nil
        }
        return (response.httpResponse(for: url)?.suggestedFilename ?? url.lastPathComponent, response.data)
    }

    // MARK: - WKURLSchemeHandler

    func webView(_ webView: WKWebView, start urlSchemeTask: any WKURLSchemeTask) {
        let request = urlSchemeTask.request
        let id = ObjectIdentifier(urlSchemeTask)
        waiting.insert(id)
        Task {
            var response: BlePageResponse?
            if let path = request.url?.pathAndQuery {
                response = try? await source?.load(method: request.httpMethod ?? "GET", path: path)
            }
            guard waiting.remove(id) != nil else { return }

            // Without an answer, the page itself fails, so that the app's error screen is shown
            let isPage = request.url == request.mainDocumentURL
            guard let response, let url = request.url, let httpResponse = response.httpResponse(for: url),
                  !isPage || response.status != BleProtocol.shared.STATUS_BUSY else {
                urlSchemeTask.didFailWithError(URLError(.cannotConnectToHost))
                return
            }
            urlSchemeTask.didReceive(httpResponse)
            urlSchemeTask.didReceive(response.data)
            urlSchemeTask.didFinish()
        }
    }

    func webView(_ webView: WKWebView, stop urlSchemeTask: any WKURLSchemeTask) {
        waiting.remove(ObjectIdentifier(urlSchemeTask))
    }

    // MARK: - WKScriptMessageHandler

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.frameInfo.securityOrigin.protocol == BlePage_iosKt.BLE_PAGE_SCHEME,
              let body = message.body as? [String: Any],
              let page = body["page"] as? Double,
              let text = body["text"] as? String,
              let source else {
            return
        }
        let frame = message.frameInfo
        let task = Task { [weak webView = message.webView] in
            await source.messages(after: text) { answer in
                guard !Task.isCancelled else { return }
                _ = try? await webView?.callAsyncJavaScript(
                    Self.replyScript,
                    arguments: ["page": page, "text": answer],
                    in: frame,
                    contentWorld: .page
                )
            }
        }
        if text == BlePageBridgeKt.BLE_UPDATES_REQUEST {
            updates?.cancel() // Of the page shown before
            updates = task
        }
    }
}

extension URL {
    /// Whether this is an address of a page loaded over BLE.
    var isBlePage: Bool {
        scheme == BlePage_iosKt.BLE_PAGE_SCHEME
    }

    fileprivate var pathAndQuery: String {
        path(percentEncoded: true) + (query(percentEncoded: true).map { "?\($0)" } ?? "")
    }
}

extension URLResponse {
    /// Whether the content is meant to be saved instead of shown.
    var isAttachment: Bool {
        let disposition = (self as? HTTPURLResponse)?.value(forHTTPHeaderField: "Content-Disposition")
        return disposition?.lowercased().hasPrefix("attachment") == true
    }
}

private extension BlePageResponse {
    func httpResponse(for url: URL) -> HTTPURLResponse? {
        var headers = ["Content-Type": charset.map { "\(mimeType); charset=\($0)" } ?? mimeType]
        headers["Content-Length"] = String(data.count)
        headers["Content-Disposition"] = disposition
        return HTTPURLResponse(
            url: url,
            statusCode: Int(status),
            httpVersion: "HTTP/1.1",
            headerFields: headers
        )
    }
}
