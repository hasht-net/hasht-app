import Capacitor
import UIKit
import WebKit

/// Capacitor only auto-discovers plugins from packages, so anything defined in
/// the app target has to be handed to the bridge explicitly.
class MainViewController: CAPBridgeViewController {

    /// Set by ServerConfig.setTheme: the page's own theme, which may be pinned
    /// and so disagree with the system's. Nil follows the system.
    private var theme: NativeTheme?

    override var preferredStatusBarStyle: UIStatusBarStyle {
        guard let theme else { return .default }
        return theme.dark ? .lightContent : .darkContent
    }

    /// Paints the chrome the webview does not cover, and the webview itself
    /// while it has nothing drawn.
    func applyTheme(_ theme: NativeTheme?) {
        let darkChanged = theme?.dark != self.theme?.dark
        self.theme = theme
        let color = theme?.color ?? NativeTheme.system
        view.backgroundColor = color
        webView?.backgroundColor = color
        webView?.scrollView.backgroundColor = color
        for overlay in [recoveryView, loadingView].compactMap({ $0 }) { style(overlay) }
        if darkChanged { setNeedsStatusBarAppearanceUpdate() }
    }

    private func style(_ overlay: UIView) {
        if overlay !== loadingView { overlay.backgroundColor = theme?.color ?? NativeTheme.system }
        // Text and controls follow a pinned theme, not the system's.
        overlay.overrideUserInterfaceStyle = theme.map { $0.dark ? .dark : .light } ?? .unspecified
    }

    private let serverConfig = ServerConfigPlugin()
    private let nativeAuth = NativeAuthPlugin()
    private let nativePush = NativePushPlugin()
    private let appShortcuts = AppShortcutsPlugin()
    private let callCapture = CallCapturePlugin()
    private let screenAwake = ScreenAwakePlugin()
    private let shareSessionSync = ShareSessionSync()
    // WKWebView holds its delegates weakly.
    private var linkDelegate: LinkUIDelegate?
    private var recoveryDelegate: RecoveryNavigationDelegate?
    private var recoveryView: UIView?
    private var loadingView: UIActivityIndicatorView?
    private var insetScript: WKUserScript?
    private var published = ""
    private var keyboardInset: CGFloat = 0

    /// Capacitor makes the webview transparent for its first load only (the
    /// picker); every later load would flash WebKit's white canvas.
    override open func webView(with frame: CGRect, configuration: WKWebViewConfiguration) -> WKWebView {
        let webView = super.webView(with: frame, configuration: configuration)
        webView.isOpaque = false
        return webView
    }

    override open func capacitorDidLoad() {
        KeyValueStore.standard["serverBasePath"] = nil as String?
        // Before the saved server starts loading. Capacitor painted its static
        // `backgroundColor`; this follows the system, or that server's theme.
        applyTheme(ServerConfigPlugin.savedTheme())
        // Install before registering ServerConfig: its load() starts the saved server.
        if let webView = webView, let original = webView.navigationDelegate {
            let recovery = RecoveryNavigationDelegate(wrapping: original)
            recovery.showRecovery = { [weak self] message in self?.showLoadRecovery(message) }
            recovery.hideRecovery = { [weak self] in self?.hideLoadRecovery() }
            recovery.showLoading = { [weak self] in self?.showLoading() }
            recovery.hideLoading = { [weak self] in self?.hideLoading() }
            recovery.pageStarted = { [weak self] navigation in self?.serverConfig.accountNavigationStarted(navigation) }
            recovery.pageCommitted = { [weak self] navigation, url in
                self?.serverConfig.accountNavigationCommitted(navigation, url: url)
                self?.screenAwake.pageCommitted()
            }
            recovery.activeOrigin = { [weak self] in
                self?.serverConfig.activeServer.flatMap { URL(string: $0.url) }.map(ServerConfigPlugin.originKey)
            }
            recovery.activeEntry = { [weak self] in self?.serverConfig.activeServer?.id }
            recovery.isPicker = { [weak self] url in self?.serverConfig.isPicker(url) ?? false }
            recovery.returnToPicker = { [weak self] in self?.returnToServers() }
            recoveryDelegate = recovery
            webView.navigationDelegate = recovery
            AppReadySignal.install(in: webView.configuration.userContentController, for: recovery)
        }
        if let webView = webView {
            serverConfig.installAccountSession(in: webView)
            shareSessionSync.install(in: webView, serverConfig: serverConfig)
        }
        bridge?.registerPluginInstance(serverConfig)
        bridge?.registerPluginInstance(nativeAuth)
        bridge?.registerPluginInstance(nativePush)
        // After ServerConfig: a cold launch's quick action may switch servers.
        bridge?.registerPluginInstance(appShortcuts)
        bridge?.registerPluginInstance(callCapture)
        bridge?.registerPluginInstance(screenAwake)
        if let webView = webView, let original = webView.uiDelegate {
            linkDelegate = LinkUIDelegate(wrapping: original, presenter: self)
            linkDelegate?.serverConfig = serverConfig
            webView.uiDelegate = linkDelegate
        }
    }

    /// The next load leaves the picker, whose splash is already up: no spinner
    /// over it. The timeout and error recovery still apply.
    func quietNextLoad() {
        recoveryDelegate?.quietNextLoad = true
    }

    private func hideLoadRecovery() {
        recoveryView?.removeFromSuperview()
        recoveryView = nil
    }

    private func showLoading() {
        guard loadingView == nil, recoveryView == nil else { return }
        let spinner = UIActivityIndicatorView(style: .medium)
        spinner.translatesAutoresizingMaskIntoConstraints = false
        style(spinner)
        view.addSubview(spinner)
        NSLayoutConstraint.activate([
            spinner.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: view.centerYAnchor),
        ])
        spinner.startAnimating()
        loadingView = spinner
    }

    private func hideLoading() {
        loadingView?.removeFromSuperview()
        loadingView = nil
    }

    private func showLoadRecovery(_ message: String) {
        hideLoadRecovery()
        hideLoading()
        let overlay = UIView()
        style(overlay)
        overlay.translatesAutoresizingMaskIntoConstraints = false
        let title = UILabel()
        title.text = "Couldn't open this server"
        title.font = .preferredFont(forTextStyle: .headline)
        title.numberOfLines = 0
        title.adjustsFontForContentSizeCategory = true
        let detail = UILabel()
        detail.text = message
        detail.font = .preferredFont(forTextStyle: .body)
        detail.numberOfLines = 0
        detail.adjustsFontForContentSizeCategory = true
        let retry = UIButton(type: .system)
        retry.setTitle("Retry", for: .normal)
        retry.addTarget(self, action: #selector(retryServerLoad), for: .touchUpInside)
        let servers = UIButton(type: .system)
        servers.setTitle("Servers", for: .normal)
        servers.addTarget(self, action: #selector(returnToServers), for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [title, detail, retry, servers])
        stack.axis = .vertical
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        let scroll = UIScrollView()
        scroll.translatesAutoresizingMaskIntoConstraints = false
        overlay.addSubview(scroll)
        scroll.addSubview(stack)
        view.addSubview(overlay)
        let safe = overlay.safeAreaLayoutGuide
        let centered = stack.centerYAnchor.constraint(equalTo: scroll.frameLayoutGuide.centerYAnchor)
        centered.priority = .defaultLow
        NSLayoutConstraint.activate([
            overlay.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            overlay.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            overlay.topAnchor.constraint(equalTo: view.topAnchor),
            overlay.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: safe.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: safe.trailingAnchor),
            scroll.topAnchor.constraint(equalTo: safe.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: safe.bottomAnchor),
            scroll.contentLayoutGuide.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor),
            stack.centerXAnchor.constraint(equalTo: scroll.frameLayoutGuide.centerXAnchor),
            centered,
            stack.topAnchor.constraint(greaterThanOrEqualTo: scroll.contentLayoutGuide.topAnchor, constant: 24),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -24),
            stack.widthAnchor.constraint(lessThanOrEqualTo: scroll.frameLayoutGuide.widthAnchor, constant: -48),
            stack.widthAnchor.constraint(lessThanOrEqualToConstant: 420),
            retry.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
            servers.heightAnchor.constraint(greaterThanOrEqualToConstant: 44),
        ])
        recoveryView = overlay
        UIAccessibility.post(notification: .screenChanged, argument: title)
    }

    @objc private func retryServerLoad() {
        guard let url = recoveryDelegate?.retryURL else { return }
        recoveryDelegate?.reset()
        hideLoadRecovery()
        webView?.stopLoading()
        webView?.load(URLRequest(url: url))
    }

    @objc private func returnToServers() {
        recoveryDelegate?.reset()
        hideLoadRecovery()
        webView?.stopLoading()
        // Keeps saved entries, per-account sessions and credentials intact.
        serverConfig.returnToWizard()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        // super just started the picker; a saved server replaces it at once.
        serverConfig.startLaunchLoad()
        observeKeyboard()
        // A left-edge swipe walks back through the server's own pages, and
        // from its first page to the picker (as `ServerConfig.reset` would;
        // see RecoveryNavigationDelegate). Switching servers proper belongs
        // to the frontend; this is just the platform gesture.
        webView?.allowsBackForwardNavigationGestures = true
    }

    override func viewSafeAreaInsetsDidChange() {
        super.viewSafeAreaInsetsDidChange()
        publishSafeAreaInsets()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        publishSafeAreaInsets()
    }

    /// Publishes the real safe-area insets as CSS custom properties.
    ///
    /// `env(safe-area-inset-*)` resolves to 0 in this webview — measured under
    /// both `contentInset: 'never'` (full-bleed, so content lands under the
    /// status bar) and `'automatic'` (letterboxed). Either way the page cannot
    /// see the insets, so a frontend that lays out against `env()` — as the
    /// PWA correctly does — has nothing to work with. The shell is the only
    /// thing that knows the real numbers, so it hands them over.
    ///
    /// Consume them with `env()` still as the fallback, so the same CSS keeps
    /// working in the browser and as an installed PWA:
    ///   `padding-top: var(--hasht-safe-area-top, env(safe-area-inset-top));`
    ///
    /// Delivered two ways on purpose. `evaluateJavaScript` only reaches the
    /// document that is loaded *now*, so on its own the instance page — a
    /// separate document from the wizard — would come up bare. The user script
    /// runs at document start for every navigation, which is what actually
    /// covers the instance.
    private func publishSafeAreaInsets() {
        guard let webView = webView else { return }
        let insets = view.safeAreaInsets
        // The safe area clears the status bar and sensor housing but not the
        // display's rounded corners, which a column pinned to an edge (the
        // server rail) runs into. These add the corner allowance per edge.
        var corners = insets
        if #available(iOS 26.0, *) {
            let vertical = view.edgeInsets(for: .safeArea(cornerAdaptation: .vertical))
            let horizontal = view.edgeInsets(for: .safeArea(cornerAdaptation: .horizontal))
            corners = UIEdgeInsets(
                top: vertical.top, left: horizontal.left, bottom: vertical.bottom, right: horizontal.right)
        }

        let source = """
        (function(){var s=document.documentElement.style;\
        s.setProperty('--hasht-safe-area-top','\(insets.top)px');\
        s.setProperty('--hasht-safe-area-right','\(insets.right)px');\
        s.setProperty('--hasht-safe-area-bottom','\(insets.bottom)px');\
        s.setProperty('--hasht-safe-area-left','\(insets.left)px');\
        s.setProperty('--hasht-safe-area-corner-top','\(corners.top)px');\
        s.setProperty('--hasht-safe-area-corner-right','\(corners.right)px');\
        s.setProperty('--hasht-safe-area-corner-bottom','\(corners.bottom)px');\
        s.setProperty('--hasht-safe-area-corner-left','\(corners.left)px');})();
        """
        guard source != published else { return }
        published = source

        webView.evaluateJavaScript(source)
        reinstallInsetScript(source, in: webView.configuration.userContentController)
    }

    /// `WKUserContentController` can only remove *all* user scripts, and
    /// Capacitor's bridge is installed as user scripts too — so keep everyone
    /// else's and swap only our own.
    private func reinstallInsetScript(_ source: String, in controller: WKUserContentController) {
        let others = controller.userScripts.filter { $0 !== insetScript }
        controller.removeAllUserScripts()
        others.forEach { controller.addUserScript($0) }

        let script = WKUserScript(
            source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        controller.addUserScript(script)
        insetScript = script
    }
}

// MARK: - Keyboard

/// Publishes the keyboard's height as `--hasht-keyboard-inset` and fires
/// `hasht:keyboard` so the page can react.
///
/// The page cannot work this out for itself here. Capacitor is configured
/// `resize: 'none'` — the frontend owns its own insets — so WKWebView never
/// shrinks `visualViewport`, and the frontend's "did the viewport get shorter"
/// heuristic never fires. Its fallback of "an editable has focus" is wrong in
/// the other direction: with a hardware keyboard nothing covers the screen,
/// but the composer still collapses its safe-area padding and drops.
///
/// UIKit knows the real answer, including the zero-height case, so it says so.
extension MainViewController {
    func observeKeyboard() {
        let center = NotificationCenter.default
        // Will-change-frame covers showing too; observing will-show as well
        // published every change twice.
        center.addObserver(
            self, selector: #selector(keyboardFrameChanged(_:)),
            name: UIResponder.keyboardWillChangeFrameNotification, object: nil)
        center.addObserver(
            self, selector: #selector(keyboardHidden(_:)), name: UIResponder.keyboardWillHideNotification,
            object: nil)
    }

    /// Another app's keyboard (iPad multitasking) covers nothing of ours.
    private func isLocal(_ note: Notification) -> Bool {
        note.userInfo?[UIResponder.keyboardIsLocalUserInfoKey] as? Bool != false
    }

    @objc private func keyboardFrameChanged(_ note: Notification) {
        guard isLocal(note),
              let frame = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect
        else { return }
        // Only the part that actually overlaps the web view counts: a hardware
        // keyboard parks the frame off-screen, which must read as zero.
        let overlap = view.bounds.intersection(view.convert(frame, from: nil)).height
        publishKeyboardInset(max(0, overlap.isFinite ? overlap : 0), notification: note)
    }

    @objc private func keyboardHidden(_ note: Notification) {
        // Usually already reported by the frame change that came with it.
        guard isLocal(note), keyboardInset != 0 else { return }
        publishKeyboardInset(0, notification: note)
    }

    private func publishKeyboardInset(_ inset: CGFloat, notification: Notification) {
        keyboardInset = inset
        let info = notification.userInfo
        let duration = (info?[UIResponder.keyboardAnimationDurationUserInfoKey] as? Double) ?? 0
        let curve = (info?[UIResponder.keyboardAnimationCurveUserInfoKey] as? Int) ?? 0
        let durationMs = duration.isFinite ? duration * 1000 : 0
        let js = """
        (function(){document.documentElement.style.setProperty(\
        '--hasht-keyboard-inset','\(inset)px');\
        window.dispatchEvent(new CustomEvent('hasht:keyboard',{detail:{inset:\(inset),durationMs:\(durationMs),curve:\(curve)}}));})();
        """
        webView?.evaluateJavaScript(js)
    }
}

// WKNavigationDelegate has many optional hooks (authentication, navigation
// policy, process recovery). Forward every unimplemented selector to Capacitor.
private final class RecoveryNavigationDelegate: NSObject, WKNavigationDelegate {
    private let original: WKNavigationDelegate
    private var current: WKNavigation?
    private var watchdog: DispatchWorkItem?
    private var slowLoad: DispatchWorkItem?
    private var generation = 0
    private var failed = false
    private var requestedURL: URL?
    private(set) var retryURL: URL?
    var activeOrigin: (() -> String?)?
    var activeEntry: (() -> String?)?
    var isPicker: ((URL) -> Bool)?
    var returnToPicker: (() -> Void)?
    /// Which saved entry each committed history item was loaded under.
    private let itemEntries = NSMapTable<WKBackForwardListItem, NSString>.weakToStrongObjects()
    var showRecovery: ((String) -> Void)?
    var hideRecovery: (() -> Void)?
    var showLoading: (() -> Void)?
    var hideLoading: (() -> Void)?
    /// Skips the slow-load spinner for the next navigation only.
    var quietNextLoad = false
    var pageStarted: ((WKNavigation?) -> Void)?
    /// A new main-frame document replaced the old one, including reloads and
    /// the picker. Not called for a load that fails or a same-page navigation.
    var pageCommitted: ((WKNavigation?, URL?) -> Void)?

    init(wrapping original: WKNavigationDelegate) { self.original = original }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || original.responds(to: selector)
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        original.responds(to: selector) ? original : super.forwardingTarget(for: selector)
    }

    func reset() {
        awaitingMount = false
        generation += 1
        watchdog?.cancel()
        watchdog = nil
        stopSlowLoad()
        current = nil
        failed = false
    }

    private func stopSlowLoad() {
        slowLoad?.cancel()
        slowLoad = nil
        hideLoading?()
    }

    /// History holds every server visited (picker → A → B), but the native
    /// side only knows the active one: going back into A would show A's page
    /// under B's account script, push origin and attachments. Back to the
    /// picker is allowed as a real return to it.
    private func crossesServers(_ action: WKNavigationAction, in webView: WKWebView) -> Bool {
        guard action.navigationType == .backForward, action.targetFrame?.isMainFrame ?? true,
              let url = action.request.url
        else { return false }
        let active = activeOrigin?()
        if isPicker?(url) == true {
            guard active != nil else { return false }
            DispatchQueue.main.async { [weak self] in self?.returnToPicker?() }
            return true
        }
        // By entry, not origin: two accounts can share an instance.
        if let owner = owner(of: url, in: webView.backForwardList) {
            return owner != (activeEntry?() ?? "")
        }
        let origin = ServerConfigPlugin.originKey(url)
        // The page's own origin too: an instance that redirects to another
        // host keeps its back button.
        return origin != active && origin != webView.url.map(ServerConfigPlugin.originKey)
    }

    /// The entry that was active when the target's document committed.
    /// pushState entries never commit, so they belong to the document before them.
    private func owner(of url: URL, in list: WKBackForwardList) -> String? {
        let all = list.backList + [list.currentItem].compactMap { $0 } + list.forwardList
        let nearestFirst = [list.backItem, list.forwardItem].compactMap { $0 } + list.backList.reversed() + list.forwardList
        guard let target = nearestFirst.first(where: { $0.url == url }),
              let index = all.firstIndex(where: { $0 === target })
        else { return nil }
        return all[...index].reversed().lazy.compactMap { self.itemEntries.object(forKey: $0) as String? }.first
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if crossesServers(action, in: webView) {
            decisionHandler(.cancel)
            return
        }
        let forwardDecision: (WKNavigationActionPolicy) -> Void = { [weak self] policy in
            // A rejected link must not replace the retry target of the current load.
            if policy == .allow, action.targetFrame?.isMainFrame == true {
                self?.requestedURL = action.request.url
            }
            decisionHandler(policy)
        }
        if original.responds(to: NSSelectorFromString("webView:decidePolicyForNavigationAction:decisionHandler:")) {
            original.webView?(webView, decidePolicyFor: action, decisionHandler: forwardDecision)
        } else {
            forwardDecision(.allow)
        }
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        pageStarted?(navigation)
        original.webView?(webView, didStartProvisionalNavigation: navigation)
        reset()
        hideRecovery?()
        current = navigation
        // WKWebView.url can still name the bundled picker at this point.
        retryURL = requestedURL ?? webView.url
        requestedURL = nil
        let quiet = quietNextLoad
        quietNextLoad = false
        guard let scheme = retryURL?.scheme, ["http", "https"].contains(scheme) else { return }
        let expected = generation
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.generation == expected else { return }
            self.showRecovery?("The server is taking too long to load. You can retry or choose another server.")
        }
        watchdog = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 12, execute: work)
        if quiet { return }
        let slow = DispatchWorkItem { [weak self] in
            guard let self = self, self.generation == expected, !self.failed else { return }
            self.showLoading?()
        }
        slowLoad = slow
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5, execute: slow)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        original.webView?(webView, didCommit: navigation)
        if let item = webView.backForwardList.currentItem {
            itemEntries.setObject((activeEntry?() ?? "") as NSString, forKey: item)
        }
        pageCommitted?(navigation, webView.url)
    }

    func webView(_ webView: WKWebView, didReceiveServerRedirectForProvisionalNavigation navigation: WKNavigation!) {
        original.webView?(webView, didReceiveServerRedirectForProvisionalNavigation: navigation)
        guard let navigation = navigation, navigation === current else { return }
        retryURL = webView.url ?? retryURL
    }

    private func completed() {
        awaitingMount = false
        generation += 1
        watchdog?.cancel()
        stopSlowLoad()
        hideRecovery?()
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        original.webView?(webView, didFinish: navigation)
        guard let navigation = navigation, navigation === current, !failed else { return }
        guard let url = webView.url, ServerConfigPlugin.originKey(url) == activeOrigin?() else {
            // External SSO pages and the bundled picker need no Hasht root.
            completed()
            return
        }
        awaitingMount = true
        checkAppReady(webView, expected: generation)
    }

    /// didFinish ran for the current load and is waiting for the app.
    private var awaitingMount = false

    func appReadySignal(frame: WKFrameInfo, in webView: WKWebView) {
        guard frame.isMainFrame, let active = activeOrigin?(),
              PluginCallGate.originKey(frame.securityOrigin) == active,
              webView.url.map(ServerConfigPlugin.originKey) == active
        else { return }
        // A replaced same-origin document can signal after the new commit.
        // Treat it as a hint; only the current root can settle this load.
        if awaitingMount, !failed {
            checkAppReady(webView, expected: generation, attemptsLeft: 0)
        }
    }

    private func checkAppReady(_ webView: WKWebView, expected: Int, attemptsLeft: Int = 24) {
        webView.evaluateJavaScript("!!document.querySelector('#app')?.childElementCount") { [weak self, weak webView] value, _ in
            guard let self = self, let webView = webView,
                  self.generation == expected, !self.failed else { return }
            if value as? Bool == true {
                self.completed()
            } else if attemptsLeft > 0 {
                // Keep the original 12-second deadline even for a blank HTTP 200.
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self, weak webView] in
                    guard let self = self, let webView = webView, self.generation == expected else { return }
                    self.checkAppReady(webView, expected: expected, attemptsLeft: attemptsLeft - 1)
                }
            }
        }
    }

    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        // A response belonging to a load abandoned for the picker (or a new
        // document) must not put recovery back over the user's new screen.
        let currentResponse = response.isForMainFrame && current != nil
            && (response.response.url == retryURL || response.response.url == webView.url)
            && activeOrigin?() != nil
        if currentResponse { retryURL = response.response.url ?? retryURL }
        if currentResponse, let http = response.response as? HTTPURLResponse, http.statusCode >= 400 {
            retryURL = http.url
            failed = true
            watchdog?.cancel()
            slowLoad?.cancel()
            showRecovery?("The server returned HTTP \(http.statusCode). Try again or choose another server.")
            decisionHandler(.cancel)
            return
        }
        if original.responds(to: NSSelectorFromString("webView:decidePolicyForNavigationResponse:decisionHandler:")) {
            original.webView?(webView, decidePolicyFor: response, decisionHandler: decisionHandler)
        } else {
            decisionHandler(.allow)
        }
    }

    private func handleFailure(_ webView: WKWebView, navigation: WKNavigation?, error: Error) {
        // Cancelling an HTTP error response can itself produce a WebKit failure.
        // Keep the specific HTTP explanation already shown to the user.
        guard !failed, let navigation = navigation, navigation === current else { return }
        // Nothing is coming to paint over, whatever happens next.
        stopSlowLoad()
        let error = error as NSError
        guard !(error.domain == NSURLErrorDomain && error.code == NSURLErrorCancelled) else { return }
        guard retryURL?.scheme == "https" || retryURL?.scheme == "http" else { return }
        failed = true
        watchdog?.cancel()
        showRecovery?("Couldn't connect to this server. Check your connection, then retry or choose another server.")
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        original.webView?(webView, didFail: navigation, withError: error)
        handleFailure(webView, navigation: navigation, error: error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        original.webView?(webView, didFailProvisionalNavigation: navigation, withError: error)
        handleFailure(webView, navigation: navigation, error: error)
    }
}

/// Tells RecoveryNavigationDelegate the moment Hasht's `#app` mounts, instead
/// of leaving it to the half-second poll (still the fallback, e.g. where a
/// page's CSP or an old WebKit stops this). It only prompts a current-root
/// check; the delegate also checks the frame's origin against the active server.
private final class AppReadySignal: NSObject, WKScriptMessageHandler {
    private static let name = "hashtAppReady"
    // The content controller retains this; the delegate lives with the view controller.
    private weak var delegate: RecoveryNavigationDelegate?

    static func install(in controller: WKUserContentController, for delegate: RecoveryNavigationDelegate) {
        let handler = AppReadySignal()
        handler.delegate = delegate
        controller.add(handler, name: name)
        controller.addUserScript(WKUserScript(source: """
        (() => {
          if (!/^https?:$/.test(location.protocol)) return;
          const mounted = () => !!document.getElementById('app')?.childElementCount;
          const post = () => { try { window.webkit.messageHandlers.\(name).postMessage(true); } catch (_) {} };
          if (mounted()) return post();
          const observer = new MutationObserver(() => {
            if (!mounted()) return;
            observer.disconnect();
            post();
          });
          observer.observe(document, {childList: true, subtree: true});
        })();
        """, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let webView = message.webView else { return }
        delegate?.appReadySignal(frame: message.frameInfo, in: webView)
    }
}
