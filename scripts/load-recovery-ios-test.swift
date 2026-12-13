
// Introspection stays in this extracted host test, not in the app's API.
extension RecoveryNavigationDelegate {
    var testAwaitingMount: Bool { awaitingMount }
    var testWatchdogCancelled: Bool { watchdog?.isCancelled == true }
    var testGeneration: Int { generation }

    func testAbandonedCheck(_ webView: WKWebView) -> Int {
        checkAppReady(webView, expected: generation, attemptsLeft: 0)
        reset()
        return generation
    }
}

@MainActor
private final class RecoveryTest: NSObject, WKNavigationDelegate, WKScriptMessageHandler {
    private var recovery: RecoveryNavigationDelegate!
    private var webView: WKWebView!
    private var finished: CheckedContinuation<Void, Error>?
    private var oldFrame: WKFrameInfo?
    private var replayBeforeFinish = false
    private var timeouts = 0
    private let base: String

    init(base: String) {
        self.base = base
        super.init()
        recovery = RecoveryNavigationDelegate(wrapping: self)
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.userContentController.add(self, name: "recoveryTest")
        AppReadySignal.install(in: config.userContentController, for: recovery)
        webView = WKWebView(frame: NSRect(x: 0, y: 0, width: 400, height: 700), configuration: config)
        webView.navigationDelegate = recovery
        recovery.activeOrigin = { [base] in base }
        recovery.activeEntry = { "account-a" }
        recovery.showRecovery = { [weak self] _ in self?.timeouts += 1 }
    }

    private func check(_ condition: Bool, _ message: String) {
        guard condition else {
            print("FAIL: \(message)")
            exit(1)
        }
        print("PASS: \(message)")
    }

    private func load(_ path: String) async throws {
        try await withCheckedThrowingContinuation { continuation in
            finished = continuation
            webView.load(URLRequest(url: URL(string: base + path)!))
        }
        // Queued after didFinish's own DOM check, so inspect its settled result.
        _ = try await webView.evaluateJavaScript("true")
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        oldFrame = message.frameInfo
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if replayBeforeFinish, let oldFrame {
            // COOP process swaps can deliver this order: new commit, old signal,
            // new didFinish. Replay a real old frame to make it deterministic on CI.
            recovery.appReadySignal(frame: oldFrame, in: webView)
        }
        let continuation = finished
        finished = nil
        DispatchQueue.main.async { continuation?.resume() }
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        finished?.resume(throwing: error)
        finished = nil
    }

    func run() async throws {
        try await load("/mounted")
        check(oldFrame != nil, "captured the mounted document's real frame")
        check(!recovery.testAwaitingMount && recovery.testWatchdogCancelled,
              "a root mounted before didFinish completes immediately")

        replayBeforeFinish = true
        try await load("/blank")
        check(recovery.testAwaitingMount && !recovery.testWatchdogCancelled,
              "old same-origin signal after commit cannot latch readiness before didFinish")

        recovery.appReadySignal(frame: oldFrame!, in: webView)
        _ = try await webView.evaluateJavaScript("true")
        check(recovery.testAwaitingMount && !recovery.testWatchdogCancelled,
              "old signal after didFinish checks the current empty root")
        try await Task.sleep(nanoseconds: 13_000_000_000)
        check(timeouts == 1, "the blank replacement retains its recovery timeout")

        replayBeforeFinish = false
        try await load("/late-mount")
        check(recovery.testAwaitingMount, "an empty root waits after didFinish")
        _ = try await webView.evaluateJavaScript("document.getElementById('app').innerHTML = '<p>Ready</p>'; true")
        // Flush the observer's real message and the DOM check it requests.
        _ = try await webView.evaluateJavaScript("true")
        _ = try await webView.evaluateJavaScript("true")
        check(!recovery.testAwaitingMount && recovery.testWatchdogCancelled,
              "the real mount signal settles a mounted current page")

        webView.configuration.userContentController.removeAllUserScripts()
        try await load("/poll-only")
        _ = try await webView.evaluateJavaScript("document.getElementById('app').innerHTML = '<p>Ready</p>'; true")
        for _ in 0..<100 {
            if !recovery.testAwaitingMount { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        check(!recovery.testAwaitingMount && recovery.testWatchdogCancelled,
              "fallback polling settles a mount without the injected signal")
        let generation = recovery.testAbandonedCheck(webView)
        _ = try await webView.evaluateJavaScript("true")
        check(recovery.testGeneration == generation,
              "a ready DOM result from an abandoned generation is ignored")
        print("load recovery: all passed")
    }
}

let app = NSApplication.shared
app.setActivationPolicy(.prohibited)
Task { @MainActor in
    do {
        let test = RecoveryTest(base: CommandLine.arguments[1])
        try await test.run()
        exit(0)
    } catch {
        print("FAIL: \(error)")
        exit(1)
    }
}
app.run()
