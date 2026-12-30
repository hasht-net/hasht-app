import AuthenticationServices
import SafariServices
import Capacitor
import Foundation
import UIKit
import UserNotifications
import WebKit

private struct ServerEntry: Codable {
    let id: String
    let url: String
    var name: String
    var legacySession: Bool? = nil
    /// Who the page last reported signed in here (`setAccount`). Names only.
    var username: String? = nil
    var displayName: String? = nil
}

extension Notification.Name {
    /// A link tapped inside the webview that belongs to a saved server.
    static let hashtRouteLink = Notification.Name("net.hasht.app.routeLink")
}

/// The servers the user has added, and which one the webview is pointed at.
///
/// Capacitor's `server.url` is static config, so the instance a self-hoster
/// types in can only be applied natively. On launch we reload straight into the
/// active server; with none set the bundled wizard is what the user sees.
///
/// Mirrors `hasht-desktop`'s `serverStore.ts`. Holds only which servers the
/// user added. Sign-in storage and push registrations are scoped to each entry.
@objc(ServerConfigPlugin)
public class ServerConfigPlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "ServerConfigPlugin"
    public let jsName = "ServerConfig"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "openAttachment", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "saveAttachment", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "probe", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "signOut", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "list", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "add", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "connect", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "remove", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "rename", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "reset", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setTheme", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "getLinkMode", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setLinkMode", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setAccount", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setDefault", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "openSecurityManagement", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "openSecuritySettings", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "runSecurityStepUp", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "cancelSecurityStepUp", returnType: CAPPluginReturnPromise)
    ]

    private static let serversKey = "net.hasht.app.servers"
    private static let activeKey = "net.hasht.app.activeServerId"
    private static let themeKey = "net.hasht.app.theme"
    private var cleanups: [UUID: AccountRemoval] = [:]
    let themeCallers = ThemeCallers()

    // Read per navigation response, from the bridge queue and main alike, so
    // both are cached and every write goes through `store`. Recursive: a
    // read-modify-write holds it across the getter and the setter.
    private let store = NSRecursiveLock()
    private var cachedRemoved: [[String: String]]?
    private var cachedServers: [ServerEntry]?

    /// Nil (and not cached) while the Keychain is locked.
    private var removedAccounts: [[String: String]]? {
        store.lock(); defer { store.unlock() }
        if cachedRemoved == nil { cachedRemoved = ShareSession.removedAccounts() }
        return cachedRemoved
    }

    private static let defaultKey = "net.hasht.app.defaultServerId"

    private var servers: [ServerEntry] {
        get {
            store.lock(); defer { store.unlock() }
            if let cachedServers { return cachedServers }
            // Do not hydrate saved auth while the Keychain is unavailable.
            guard let removedAccounts else { return [] }
            guard let data = UserDefaults.standard.data(forKey: Self.serversKey),
                  let decoded = try? JSONDecoder().decode([ServerEntry].self, from: data)
            else {
                cachedServers = []
                return []
            }
            var migrated = decoded
            var claimed = Set<String>()
            for index in migrated.indices {
                let origin = URL(string: migrated[index].url).map(Self.originKey) ?? migrated[index].url
                if migrated[index].legacySession == nil {
                    migrated[index].legacySession = claimed.insert(origin).inserted
                } else if migrated[index].legacySession == true {
                    claimed.insert(origin)
                }
            }
            if decoded.contains(where: { $0.legacySession == nil }) {
                UserDefaults.standard.set(try? JSONEncoder().encode(migrated), forKey: Self.serversKey)
            }
            let visible = migrated.filter { entry in !removedAccounts.contains { $0["id"] == entry.id } }
            cachedServers = visible
            return visible
        }
        set {
            store.lock(); defer { store.unlock() }
            guard let removedAccounts else { return }
            let visible = newValue.filter { entry in !removedAccounts.contains { $0["id"] == entry.id } }
            UserDefaults.standard.set(try? JSONEncoder().encode(visible), forKey: Self.serversKey)
            cachedServers = visible
        }
    }

    private func updateServers(_ transform: ([ServerEntry]) -> [ServerEntry]) {
        store.lock(); defer { store.unlock() }
        servers = transform(servers)
    }

    private func rememberRemovedAccount(_ entry: [String: String]) -> Bool {
        store.lock(); defer { store.unlock() }
        let saved = ShareSession.rememberRemovedAccount(entry)
        cachedRemoved = nil
        cachedServers = nil
        return saved
    }

    /// Set once `load()` has put `PluginCallGate` in front of the bridge.
    private var pickerGated = false

    /// Fails closed if the gate could not be installed.
    private func requirePicker(_ call: CAPPluginCall) -> Bool {
        guard pickerGated else {
            call.reject("Only the server picker can do that.", "FORBIDDEN")
            return false
        }
        return true
    }

    private var appShortcuts: AppShortcutsPlugin? {
        bridge?.plugin(withName: "AppShortcuts") as? AppShortcutsPlugin
    }

    private var accountScript: WKUserScript?
    private var accountScriptServerId: String?
    private var awaitingSavedServer = false
    private var pendingLink: DeepLinks.Target?

    private var activeId: String? {
        get { UserDefaults.standard.string(forKey: Self.activeKey) }
        set { UserDefaults.standard.set(newValue, forKey: Self.activeKey) }
    }

    /// Where a link goes when several entries share its origin. Links only;
    /// launching still reopens the last active entry.
    private var defaultId: String? {
        get { UserDefaults.standard.string(forKey: Self.defaultKey) }
        set { UserDefaults.standard.set(newValue, forKey: Self.defaultKey) }
    }

    override public func load() {
        // Only the instance MainViewController registers. Capacitor loads a
        // plugin by class name before registering it, so another instance
        // finds this one in place and must not install observers or navigate.
        if let registered = bridge?.plugin(withName: jsName), registered !== self { return }
        // Before anything can load a server page.
        if let capacitor = bridge as? CapacitorBridge {
            PluginCallGate.install(in: capacitor, pickerOrigins: pickerOrigins) { [weak self] in
                self?.activeServer.flatMap { URL(string: $0.url) }.map(Self.originKey)
            }
            pickerGated = true
        }
        // The shared Keychain can survive uninstall; never expose an old share session.
        ShareSession.save(nil)
        // Universal links, the Smart App Banner (an https URL through
        // openURLContexts), `hasht://open`, and links tapped in the webview.
        // Capacitor replays a cold start's links once plugins have loaded.
        for name in [Notification.Name.capacitorOpenURL, .capacitorOpenUniversalLink, .hashtRouteLink] {
            NotificationCenter.default.addObserver(self, selector: #selector(linkOpened(_:)), name: name, object: nil)
        }
        for name in [UIApplication.protectedDataDidBecomeAvailableNotification, UIApplication.didBecomeActiveNotification] {
            NotificationCenter.default.addObserver(self, selector: #selector(restoreSavedServer), name: name, object: nil)
        }
        awaitingSavedServer = true
        restoreSavedServer()
    }

    @objc private func restoreSavedServer() {
        guard removedAccounts != nil else { return }
        if awaitingSavedServer {
            awaitingSavedServer = false
            if let active = servers.first(where: { $0.id == activeId }) { load(active.url) }
        }
        if let target = pendingLink {
            pendingLink = nil
            route(target)
        }
    }

    /// Confirms an origin is a Hasht instance and reports its name.
    ///
    /// Native rather than a `fetch` from the wizard: that page is served from
    /// `capacitor://localhost`, and no instance will have that scheme in its
    /// `CORS_ALLOWED_ORIGINS`.
    @objc func probe(_ call: CAPPluginCall) {
        guard requirePicker(call) else { return }
        guard let raw = call.getString("url"),
              let base = URL(string: raw),
              let health = URL(string: "/api/health", relativeTo: base)
        else {
            call.reject("That doesn't look like a valid address.")
            return
        }

        var request = URLRequest(url: health)
        request.timeoutInterval = 8

        // Alongside the health check, not after it: one after the other cost a
        // second connection's latency, and a stalled name its full timeout.
        let name = ProbeName(wanted: call.getBool("wantName") ?? true)
        if name.wanted { fetchName(base: base, timeout: ProbeName.budget) { name.finish($0) } }

        Self.probeSession.dataTask(with: request) { data, response, error in
            if let error = error {
                call.reject("Couldn't reach that server: \(error.localizedDescription)")
                return
            }
            let http = response as? HTTPURLResponse
            let status = http?.statusCode ?? 0
            if (300..<400).contains(status) {
                call.reject(ProbeRedirect.message(status: status, location: http?.value(forHTTPHeaderField: "Location"), from: health))
                return
            }
            guard status == 200 else {
                call.reject("That server returned \(status).")
                return
            }
            guard let data = data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  json["status"] as? String == "ok"
            else {
                call.reject("That address doesn't look like a Hasht server.")
                return
            }
            // Off the session's delegate queue, which the wait would block.
            DispatchQueue.global(qos: .userInitiated).async {
                call.resolve(["name": name.wait() ?? base.host ?? "Hasht"])
            }
        }.resume()
    }

    /// Redirects are reported, never followed: an origin that only redirects
    /// would pass, be saved, and then load another host that the bridge gate
    /// (rightly) refuses.
    private static let probeSession = URLSession(
        configuration: .default, delegate: ProbeRedirectRefusal(), delegateQueue: nil)

    /// Best-effort: a reachable instance with an unreadable name is still fine
    /// to connect to, so this never fails the probe.
    func fetchName(base: URL, timeout: TimeInterval = 8, completion: @escaping (String?) -> Void) {
        guard let settings = URL(string: "/api/instance-settings", relativeTo: base) else {
            completion(nil)
            return
        }
        var request = URLRequest(url: settings)
        request.timeoutInterval = timeout
        URLSession.shared.dataTask(with: request) { data, _, _ in
            guard let data = data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let name = json["app_name"] as? String, !name.isEmpty
            else {
                completion(nil)
                return
            }
            completion(name)
        }.resume()
    }

    /// The frontend signed the user out. Drops session-scoped native state and
    /// deliberately does *not* navigate — signing out leaves you on the same
    /// instance's login screen, as it does on the web.
    ///
    /// Ends this instance's push registration too, so a page that forgets to
    /// call `NativePush.unregister` doesn't leave the next user's phone
    /// receiving the last one's messages.
    @objc func signOut(_ call: CAPPluginCall) {
        attachmentGeneration.invalidate()
        ShareSession.save(nil)
        if let id = activeId {
            setAccount(id: id, username: nil, displayName: nil)
            appShortcuts?.forget(entry: id)
        }
        if let push = bridge?.plugin(withName: "NativePush") as? NativePushPlugin,
           let key = activePushKey {
            Task { @MainActor in await push.unregister(origin: key) }
        }
        DispatchQueue.main.async {
            if #available(iOS 16.0, *) {
                UNUserNotificationCenter.current().setBadgeCount(0)
            } else {
                UIApplication.shared.applicationIconBadgeNumber = 0
            }
        }
        call.resolve()
    }

    private var attachmentSaving = false
    private let attachmentGeneration = AttachmentActionGeneration()

    private func attachmentURL(_ call: CAPPluginCall) -> (URL, String)? {
        guard let active = activeServer, let base = URL(string: active.url),
              let page = webView?.url, Self.originKey(page) == Self.originKey(base),
              let raw = call.getString("url"), let url = AttachmentFileURL.parse(raw, secure: base.scheme == "https") else {
            call.reject("Connect to a server and use a valid HTTP(S) attachment URL.")
            return nil
        }
        return (url, active.id)
    }

    @objc func openAttachment(_ call: CAPPluginCall) {
        DispatchQueue.main.async {
            guard let (url, _) = self.attachmentURL(call) else { return }
            guard let presenter = self.bridge?.viewController else { call.reject("Could not open the attachment browser."); return }
            var top = presenter
            while let next = top.presentedViewController { top = next }
            // A Safari sheet cannot route an instance URL back over the chat WebView.
            top.present(SFSafariViewController(url: url), animated: true) { call.resolve() }
        }
    }

    @objc func saveAttachment(_ call: CAPPluginCall) {
        DispatchQueue.main.async {
            guard let (url, account) = self.attachmentURL(call) else { return }
            guard !self.attachmentSaving else { call.reject("Finish the current attachment save first."); return }
            self.attachmentSaving = true
            let generation = self.attachmentGeneration.snapshot()
            let transfer = AttachmentFileDownload()
            transfer.start(url: url, filename: call.getString("filename")) { result in
                DispatchQueue.main.async {
                    switch result {
                    case .failure(let error):
                        self.attachmentSaving = false
                        call.reject("Could not download the attachment. \(error.localizedDescription)")
                    case .success(let file):
                        guard self.attachmentGeneration.matches(generation), self.activeServer?.id == account, let presenter = self.bridge?.viewController else {
                            try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
                            self.attachmentSaving = false
                            call.reject("The active account changed. Save the attachment again.")
                            return
                        }
                        var top = presenter
                        while let next = top.presentedViewController { top = next }
                        let sheet = UIActivityViewController(activityItems: [file], applicationActivities: nil)
                        sheet.popoverPresentationController?.sourceView = top.view
                        sheet.popoverPresentationController?.sourceRect = CGRect(x: top.view.bounds.midX, y: top.view.bounds.midY, width: 1, height: 1)
                        sheet.completionWithItemsHandler = { _, completed, _, error in
                            try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
                            self.attachmentSaving = false
                            if let error { call.reject("Could not save the attachment. \(error.localizedDescription)") }
                            else { call.resolve(["cancelled": !completed]) }
                        }
                        top.present(sheet, animated: true)
                    }
                }
            }
        }
    }

    /// A fixed same-instance destination; credentials never go in the URL.
    /// Rejects the call and returns nil when there is none.
    private func securityManagementURL(_ call: CAPPluginCall, state: String? = nil) -> URL? {
        guard let ticket = call.getString("ticket"), DeepLinks.isHex64(ticket),
              let active = activeServer, let base = URL(string: active.url),
              base.scheme == "https",
              var target = URLComponents(string: Self.originKey(base)) else {
            call.reject("A secure server and valid management ticket are required.")
            return nil
        }
        target.path = "/"
        target.queryItems = [URLQueryItem(name: "security_management", value: "1")]
        target.fragment = "ticket=\(ticket)" + (state.map { "&state=\($0)" } ?? "")
        guard let url = target.url else { call.reject("Invalid server."); return nil }
        return url
    }

    @objc func openSecurityManagement(_ call: CAPPluginCall) {
        guard let url = securityManagementURL(call) else { return }
        DispatchQueue.main.async {
            guard let presenter = self.bridge?.viewController else {
                call.reject("Could not open passkey management.")
                return
            }
            var top = presenter
            while let next = top.presentedViewController { top = next }
            top.present(SFSafariViewController(url: url), animated: true) { call.resolve() }
        }
    }

    /// The open passkey step-up and the page waiting for it. Main queue only.
    private var stepUp: (id: UUID, state: String, session: ASWebAuthenticationSession, call: CAPPluginCall)?

    /// A passkey step-up for the page: the security page checks the passkey
    /// and returns over `hasht://step-up`. `ASWebAuthenticationSession`
    /// delivers that callback to this session alone, so no other app that
    /// claims the scheme sees it and the user never copies a code. The code is
    /// useless anyway without the page's own session, and the page must echo
    /// this request's `state`. Resolves `{ code }`, with null when the user
    /// cancels; a newer step-up replaces an open one.
    @objc func runSecurityStepUp(_ call: CAPPluginCall) {
        var bytes = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else {
            call.reject("Could not open the passkey check.")
            return
        }
        let state = bytes.map { String(format: "%02x", $0) }.joined()
        guard let url = securityManagementURL(call, state: state) else { return }
        DispatchQueue.main.async {
            self.finishStepUp(nil)
            let id = UUID()
            let handler: (URL?, Error?) -> Void = { [weak self] callback, error in
                // Only the user dismissing the sheet is a cancel; anything
                // else (no window to present on) is reported as a failure.
                let failed = callback == nil && error != nil
                    && (error as? ASWebAuthenticationSessionError)?.code != .canceledLogin
                DispatchQueue.main.async {
                    self?.finishStepUp(id, code: callback.flatMap(DeepLinks.stepUpCallback), failed: failed)
                }
            }
            let session: ASWebAuthenticationSession
            if #available(iOS 17.4, *) {
                session = ASWebAuthenticationSession(url: url, callback: .customScheme("hasht"), completionHandler: handler)
            } else {
                session = ASWebAuthenticationSession(url: url, callbackURLScheme: "hasht", completionHandler: handler)
            }
            session.presentationContextProvider = self
            // The page works from the ticket alone and needs no Safari data.
            // Ephemeral also skips the system's "wants to use … to Sign In"
            // alert; passkeys come from the keychain, not browsing data.
            session.prefersEphemeralWebBrowserSession = true
            self.stepUp = (id, state, session, call)
            if !session.start() {
                self.stepUp = nil
                call.reject("Could not open the passkey check.")
            }
        }
    }

    /// The page stopped waiting: closes the browser and settles its call.
    @objc func cancelSecurityStepUp(_ call: CAPPluginCall) {
        DispatchQueue.main.async {
            self.finishStepUp(nil)
            call.resolve()
        }
    }

    /// Settles the open step-up with the callback's code. `id` nil means
    /// whichever is open, closing its browser; otherwise only that one, so a
    /// replaced session's late completion is ignored. The session has ended
    /// either way, so a callback without this request's state is a cancel.
    private func finishStepUp(_ id: UUID?, code callback: DeepLinks.StepUpCallback? = nil, failed: Bool = false) {
        guard let current = stepUp, id == nil || current.id == id else { return }
        stepUp = nil
        if id == nil { current.session.cancel() }
        if failed {
            current.call.reject("Could not open the passkey check.")
        } else if let callback, callback.state == current.state, let value = callback.code {
            current.call.resolve(["code": value])
        } else {
            current.call.resolve(["code": NSNull()])
        }
    }

    @objc func openSecuritySettings(_ call: CAPPluginCall) {
        guard let userId = call.getString("userId"), UUID(uuidString: userId) != nil,
              let active = activeServer, let base = URL(string: active.url),
              base.scheme == "https",
              var target = URLComponents(string: Self.originKey(base)) else {
            call.reject("A secure server and account are required.")
            return
        }
        target.path = "/"
        target.queryItems = [URLQueryItem(name: "manage_security", value: userId)]
        guard let url = target.url else { call.reject("Invalid server."); return }
        DispatchQueue.main.async {
            UIApplication.shared.open(url, options: [:]) { opened in
                if opened { call.resolve() } else { call.reject("Could not open your browser.") }
            }
        }
    }

    @objc func list(_ call: CAPPluginCall) {
        guard requirePicker(call) else { return }
        guard removedAccounts != nil else {
            call.reject("Unlock your device to access saved servers.")
            return
        }
        call.resolve([
            "servers": servers.map {
                ["id": $0.id, "url": $0.url, "name": $0.name,
                 "username": $0.username as Any, "displayName": $0.displayName as Any]
            },
            "activeId": activeId as Any,
            "defaultId": defaultId as Any
        ])
    }

    /// The page reports who is signed in on the active entry; null names clear it.
    @objc func setAccount(_ call: CAPPluginCall) {
        let username = call.getString("username").flatMap { $0.isEmpty ? nil : $0 }
        let displayName = call.getString("displayName").flatMap { $0.isEmpty ? nil : $0 }
        if let id = activeId { setAccount(id: id, username: username, displayName: displayName) }
        call.resolve()
    }

    private func setAccount(id: String, username: String?, displayName: String?) {
        updateServers { $0.map {
            guard $0.id == id else { return $0 }
            var entry = $0
            if entry.username != username { attachmentGeneration.invalidate() }
            entry.username = username
            entry.displayName = username == nil ? nil : displayName
            return entry
        } }
    }

    @objc func setDefault(_ call: CAPPluginCall) {
        guard requirePicker(call) else { return }
        let id = call.getString("id")
        if let id, !servers.contains(where: { $0.id == id }) {
            call.reject("unknown server")
            return
        }
        defaultId = id
        call.resolve()
    }

    @objc func add(_ call: CAPPluginCall) {
        guard requirePicker(call) else { return }
        guard removedAccounts != nil else {
            call.reject("Unlock your device to access saved servers.")
            return
        }
        attachmentGeneration.invalidate()
        guard let raw = call.getString("url"),
              let url = URL(string: raw),
              let host = url.host, url.scheme != nil
        else {
            call.reject("a valid absolute URL is required")
            return
        }

        let name = call.getString("name")?.trimmingCharacters(in: .whitespaces)
        let entry = append(url: raw, name: name?.isEmpty == false ? name! : host)
        activate(entry.id, fromPicker: true)
        call.resolve(["server": ["id": entry.id, "url": entry.url, "name": entry.name]])
    }

    // MARK: - For NativeAuth

    func hasServer(_ id: String) -> Bool { servers.contains { $0.id == id } }

    var activeServer: (id: String, url: String)? {
        guard let entry = servers.first(where: { $0.id == activeId }) else { return nil }
        return (entry.id, entry.url)
    }

    private(set) var navigationGeneration: UInt64 = 0
    private(set) var loadedServerId: String?
    private var provisionalAccount: (navigation: WKNavigation, serverId: String?, generation: UInt64)?

    private func invalidateLoadedServer() {
        loadedServerId = nil
        navigationGeneration &+= 1
    }

    func accountNavigationStarted(_ navigation: WKNavigation?) {
        provisionalAccount = navigation.map { ($0, accountScriptServerId, navigationGeneration) }
    }

    func accountNavigationCommitted(_ navigation: WKNavigation?, url: URL?) {
        let account = provisionalAccount
        if let account = account, account.navigation === navigation { provisionalAccount = nil }
        let generation = navigationGeneration
        invalidateLoadedServer()
        guard let account = account, account.navigation === navigation, account.generation == generation,
              let active = activeServer, let base = URL(string: active.url),
              NativeAuthContext.matchesLoadedServer(serverId: active.id, loadedServerId: account.serverId,
                                                    origin: base, documentURL: url) else { return }
        loadedServerId = active.id
    }

    var activePushKey: String? {
        guard let entry = servers.first(where: { $0.id == activeId }), let url = URL(string: entry.url) else { return nil }
        return entry.legacySession == true ? Self.originKey(url) : entry.id
    }

    func serverId(forPushKey key: String) -> String? {
        servers.first { entry in
            let origin = URL(string: entry.url).map(Self.originKey)
            return (entry.legacySession == true ? origin : entry.id) == key
        }?.id
    }

    /// Read once: it's in the signed bundle, and every server load reinstalls it.
    private static let accountSessionScript: String? = Bundle.main
        .url(forResource: "account-session", withExtension: "js", subdirectory: "public/native")
        .flatMap { try? String(contentsOf: $0, encoding: .utf8) }

    func installAccountSession(in webView: WKWebView) {
        accountScriptServerId = nil
        guard let removedAccounts else { return }
        guard let entry = servers.first(where: { $0.id == activeId }), let url = URL(string: entry.url),
              let script = Self.accountSessionScript,
              let config = try? JSONSerialization.data(withJSONObject: [
                "origin": Self.originKey(url), "id": entry.id,
                "key": entry.legacySession == true ? "chat_auth" : "hasht.account.\(entry.id).auth",
                "removed": removedAccounts.filter { $0["origin"] == Self.originKey(url) }.compactMap { $0["key"] }
              ]), let json = String(data: config, encoding: .utf8) else { return }
        let source = """
        (() => {
          const config = \(json);
          if (window !== window.top || location.origin !== config.origin) return;
          Object.defineProperty(window, 'HashtAccount', {value: Object.freeze({
            getOrigin: () => config.origin, getAccountID: () => config.id, getStorageKey: () => config.key, getRemovedStorageKeys: () => JSON.stringify(config.removed)
          })});
          \(script)
        })();
        """
        let controller = webView.configuration.userContentController
        let others = controller.userScripts.filter { $0 !== accountScript }
        controller.removeAllUserScripts()
        let installed = WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        controller.addUserScript(installed)
        others.forEach { controller.addUserScript($0) }
        accountScript = installed
        accountScriptServerId = entry.id
    }

    /// Adds without loading, so a sign-in can finish before the webview moves.
    func addServer(url: String, name: String) -> String {
        append(url: url, name: name).id
    }

    /// Repeated browser sign-ins must return to the saved account, not add a row.
    func accountForSignIn(origin: URL, username: String?) -> String? {
        guard let username, !username.isEmpty else { return nil }
        let candidates = servers.filter {
            URL(string: $0.url).map(Self.originKey) == Self.originKey(origin)
        }
        return NativeSignInAccount.select(
            candidates.map { .init(id: $0.id, username: $0.username) },
            username: username, activeId: activeId)
    }

    /// Makes `id` active and loads it — at `url` if given, e.g. the message a
    /// tapped notification is about.
    func activate(_ id: String, loading url: String? = nil, fromPicker: Bool = false) {
        guard Thread.isMainThread else {
            DispatchQueue.main.async { self.activate(id, loading: url, fromPicker: fromPicker) }
            return
        }
        attachmentGeneration.invalidate()
        guard let entry = servers.first(where: { $0.id == id }) else { return }
        invalidateLoadedServer()
        activeId = id
        load(url ?? entry.url, fromPicker: fromPicker)
    }

    static func originKey(_ url: URL) -> String {
        let scheme = url.scheme?.lowercased() ?? ""
        let port = url.port.flatMap { value in
            (scheme == "https" && value == 443) || (scheme == "http" && value == 80) ? nil : ":\(value)"
        } ?? ""
        return "\(url.scheme ?? "")://\(url.host ?? "")\(port)".lowercased()
    }

    private func append(url: String, name: String) -> ServerEntry {
        let entry = ServerEntry(id: UUID().uuidString, url: url, name: name, legacySession: false)
        updateServers { $0 + [entry] }
        return entry
    }

    @objc func connect(_ call: CAPPluginCall) {
        guard requirePicker(call) else { return }
        DispatchQueue.main.async {
            guard let id = call.getString("id"), self.hasServer(id) else {
                call.reject("unknown server")
                return
            }
            self.activate(id, fromPicker: true)
            call.resolve()
        }
    }

    @objc func remove(_ call: CAPPluginCall) {
        guard requirePicker(call) else { return }
        attachmentGeneration.invalidate()
        guard let id = call.getString("id") else {
            call.reject("id is required")
            return
        }
        guard let entry = servers.first(where: { $0.id == id }), let url = URL(string: entry.url) else {
            call.resolve(); return
        }
        (bridge?.plugin(withName: "NativeAuth") as? NativeAuthPlugin)?.forgetAccount(id)
        let key = entry.legacySession == true ? "chat_auth" : "hasht.account.\(id).auth"
        let origin = Self.originKey(url)
        // Write the tombstone first: stale account reports cannot resurrect it.
        guard rememberRemovedAccount(["id": id, "origin": origin, "key": key]) else {
            call.reject("Could not save server removal. Unlock your device and try again.")
            return
        }
        updateServers { $0.filter { $0.id != id } }
        appShortcuts?.forget(entry: id)
        let pushKey = entry.legacySession == true ? origin : id
        if let push = bridge?.plugin(withName: "NativePush") as? NativePushPlugin {
            Task { @MainActor in await push.unregister(origin: pushKey) }
        }
        DispatchQueue.main.async {
            if self.activeId == id {
                ShareSession.save(nil)
                self.invalidateLoadedServer()
                self.activeId = nil
            }
            let cleanupId = UUID()
            let cleanup = AccountRemoval(origin: origin, key: key) { self.cleanups.removeValue(forKey: cleanupId) }
            self.cleanups[cleanupId] = cleanup
            cleanup.start()
        }
        if ShareSession.load()?.origin == origin && ShareSession.load()?.username == entry.username { ShareSession.save(nil) }
        if defaultId == id { defaultId = nil }
        call.resolve()
    }

    @objc func rename(_ call: CAPPluginCall) {
        guard requirePicker(call) else { return }
        guard let id = call.getString("id"),
              let name = call.getString("name")?.trimmingCharacters(in: .whitespaces),
              !name.isEmpty
        else {
            call.reject("id and a non-empty name are required")
            return
        }
        updateServers { $0.map {
            guard $0.id == id else { return $0 }
            var entry = $0
            entry.name = name
            return entry
        } }
        call.resolve()
    }

    /// Paints the chrome the webview does not cover to match the page.
    ///
    /// The page passes its own resolved color, so the shade is defined in
    /// exactly one place — and a pinned theme, which the system knows nothing
    /// about, still reaches the status bar.
    @objc func setTheme(_ call: CAPPluginCall) {
        let dark = call.getString("theme") == "dark"
        let hex = call.getString("color").flatMap { UIColor(hex: $0) != nil ? $0 : nil }
        // From the calling frame, not webView.url: the picker's splash colour
        // is sent as connect starts loading the server, when the URL may
        // already name it. Unknown callers count as the picker.
        let fromPicker = themeCallers.take(call.callbackId) ?? true
        DispatchQueue.main.async { [weak self] in
            guard let self, let controller = self.bridge?.viewController as? MainViewController else { return }
            controller.applyTheme(Self.theme(dark: dark, hex: hex))
            // Replayed at launch so a cold start into this server doesn't
            // open in the wrong colors. The picker reports its own every time.
            if !fromPicker, let id = self.activeId {
                var saved: [String: Any] = ["id": id, "dark": dark]
                if let hex { saved["color"] = hex }
                UserDefaults.standard.set(saved, forKey: Self.themeKey)
            }
        }
        call.resolve()
    }

    private var pickerOrigins: Set<String> {
        guard let config = bridge?.config else { return [] }
        return [Self.originKey(config.localURL), Self.originKey(config.serverURL)]
    }

    func isPicker(_ url: URL) -> Bool { pickerOrigins.contains(Self.originKey(url)) }

    private static func theme(dark: Bool, hex: String?) -> NativeTheme {
        NativeTheme(dark: dark, color: hex.flatMap { UIColor(hex: $0) } ?? (dark ? NativeTheme.darkColor : NativeTheme.lightColor))
    }

    /// The last theme the active server's page reported, if any.
    static func savedTheme() -> NativeTheme? {
        guard let saved = UserDefaults.standard.dictionary(forKey: themeKey),
              let id = saved["id"] as? String, id == UserDefaults.standard.string(forKey: activeKey),
              let dark = saved["dark"] as? Bool
        else { return nil }
        return theme(dark: dark, hex: saved["color"] as? String)
    }

    /// Links the user taps that leave the instance open per `LinkOpener`
    /// instead of replacing the chat in the webview. Only user-activated links:
    /// a server redirect through the instance's own SSO must still load.
    override public func shouldOverrideLoad(_ navigationAction: WKNavigationAction) -> NSNumber? {
        guard navigationAction.navigationType == .linkActivated,
              navigationAction.targetFrame?.isMainFrame ?? true,
              let url = navigationAction.request.url,
              let app = webView?.url,
              LinkOpener.leavesApp(url, app: app)
        else { return nil }
        DispatchQueue.main.async { [weak self] in
            if self?.ownsLink(url) == true {
                NotificationCenter.default.post(name: .hashtRouteLink, object: ["url": url])
            } else {
                LinkOpener.open(url, from: self?.bridge?.viewController)
            }
        }
        return true
    }

    @objc func getLinkMode(_ call: CAPPluginCall) {
        call.resolve(["mode": LinkOpener.mode])
    }

    @objc func setLinkMode(_ call: CAPPluginCall) {
        guard let mode = call.getString("mode"), [LinkOpener.inApp, LinkOpener.system].contains(mode) else {
            call.reject("mode must be \"in-app\" or \"system\"")
            return
        }
        LinkOpener.mode = mode
        call.resolve()
    }

    // MARK: - Links

    @objc private func linkOpened(_ notification: Notification) {
        guard let url = (notification.object as? [String: Any])?["url"] as? URL,
              let target = DeepLinks.target(url)
        else { return }
        DispatchQueue.main.async { self.route(target) }
    }

    /// A routed link inside the webview: one that belongs to a saved server,
    /// or to the hosted instance, which a link may always add.
    func ownsLink(_ url: URL) -> Bool {
        guard DeepLinks.isRoutedPath(URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedPath ?? ""),
              let target = DeepLinks.target(url)
        else { return false }
        return target.origin == DeepLinks.hostedOrigin
            || servers.contains { URL(string: $0.url).map(Self.originKey) == target.origin }
    }

    private func route(_ target: DeepLinks.Target) {
        guard removedAccounts != nil else {
            pendingLink = target
            return
        }
        let entries = servers.map { DeepLinks.Entry(id: $0.id, url: $0.url) }
        switch DeepLinks.decide(target, entries: entries, defaultId: defaultId) {
        case .open(let id):
            open(target, in: id)
        case .addHosted:
            addAndOpen(target)
        case .confirmAdd:
            let host = target.url.host ?? target.origin
            let alert = UIAlertController(
                title: "Open \(host)?",
                message: "Add \(host) to your servers and open this link?",
                preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
            alert.addAction(UIAlertAction(title: "Add and open", style: .default) { _ in self.addAndOpen(target) })
            present(alert)
        case .choose(let ids):
            choose(target, among: ids, remember: false)
        }
    }

    /// Picking an entry opens there; "Always use…" asks again and saves the
    /// pick as the default.
    private func choose(_ target: DeepLinks.Target, among ids: [String], remember: Bool) {
        let sheet = UIAlertController(
            title: remember ? "Always open links in" : "Open in which account?",
            message: target.url.host,
            preferredStyle: .actionSheet)
        for entry in servers where ids.contains(entry.id) {
            let account = entry.username.map { "@\($0)" } ?? "Not signed in"
            sheet.addAction(UIAlertAction(title: "\(entry.name) · \(account)", style: .default) { _ in
                if remember { self.defaultId = entry.id }
                self.open(target, in: entry.id)
            })
        }
        if !remember {
            sheet.addAction(UIAlertAction(title: "Always use…", style: .default) { _ in
                self.choose(target, among: ids, remember: true)
            })
        }
        sheet.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        present(sheet)
    }

    private func open(_ target: DeepLinks.Target, in id: String) {
        if id == activeId {
            load(target.url.absoluteString)
        } else {
            activate(id, loading: target.url.absoluteString)
        }
    }

    private func addAndOpen(_ target: DeepLinks.Target) {
        guard let base = URL(string: target.origin) else { return }
        fetchName(base: base) { name in
            DispatchQueue.main.async {
                guard self.removedAccounts != nil else {
                    self.pendingLink = target
                    return
                }
                // A second link can finish its name lookup after the first
                // already added the origin. Resolve again before appending.
                let entries = self.servers.map { DeepLinks.Entry(id: $0.id, url: $0.url) }
                switch DeepLinks.decide(target, entries: entries, defaultId: self.defaultId) {
                case .open, .choose:
                    self.route(target)
                    return
                case .addHosted, .confirmAdd:
                    break
                }
                let id = self.addServer(url: target.origin, name: name ?? base.host ?? "Hasht")
                self.activate(id, loading: target.url.absoluteString)
            }
        }
    }

    private func present(_ controller: UIAlertController) {
        guard var top = bridge?.viewController else { return }
        while let next = top.presentedViewController { top = next }
        if let popover = controller.popoverPresentationController {
            popover.sourceView = top.view
            popover.sourceRect = CGRect(x: top.view.bounds.midX, y: top.view.bounds.midY, width: 0, height: 0)
            popover.permittedArrowDirections = []
        }
        top.present(controller, animated: true)
    }

    /// Back to the wizard without forgetting anything — sign-out, or an
    /// instance that no longer answers and would otherwise leave the app
    /// pinned to a dead origin.
    @objc func reset(_ call: CAPPluginCall) {
        attachmentGeneration.invalidate()
        returnToWizard()
        call.resolve()
    }

    /// The frontend drives this from its own UI — the shell deliberately shows
    /// no server-switching control of its own.
    func returnToWizard() {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            ShareSession.save(nil)
            self.invalidateLoadedServer()
            self.activeId = nil
            guard let local = self.bridge?.config.serverURL else { return }
            self.start(local, fromPicker: false)
        }
    }

    /// `fromPicker`: the picker shows its copy of the instance's splash until
    /// the page replaces it, so the native slow-load spinner would only cover it.
    private func load(_ raw: String, fromPicker: Bool = false) {
        ShareSession.save(nil)
        guard let url = URL(string: raw) else { return }
        if Thread.isMainThread && launching {
            launchLoad = (url, fromPicker)
            return
        }
        let serverId = activeId
        DispatchQueue.main.async { [weak self] in
            guard let self, self.activeId == serverId else { return }
            self.start(url, fromPicker: fromPicker)
        }
    }

    /// Loads asked for while the bridge is being built (the saved server, a
    /// launch shortcut or notification; the last one wins, as it did when each
    /// was queued). Capacitor's own first load, the picker, comes after that.
    private var launching = true
    private var launchLoad: (url: URL, fromPicker: Bool)?
    private var loadGeneration = 0

    /// From MainViewController.viewDidLoad, straight after Capacitor starts
    /// the picker: replacing it in the same turn, rather than a main-queue hop
    /// later, gets the server's request out before the first layout pass.
    func startLaunchLoad() {
        launching = false
        guard let pending = launchLoad else { return }
        launchLoad = nil
        start(pending.url, fromPicker: pending.fromPicker)
    }

    private func start(_ url: URL, fromPicker: Bool) {
        guard let webView = bridge?.webView else { return }
        loadGeneration += 1
        let generation = loadGeneration
        let serverId = activeId
        let load = { [weak self, weak webView] in
            guard let self, let webView, self.loadGeneration == generation, self.activeId == serverId else { return }
            self.installAccountSession(in: webView)
            if fromPicker { (self.bridge?.viewController as? MainViewController)?.quietNextLoad() }
            webView.load(URLRequest(url: url))
        }
        if let capture = bridge?.plugin(withName: "CallCapture") as? CallCapturePlugin {
            capture.stopCapture(then: load)
        } else {
            load()
        }
    }
}

extension ServerConfigPlugin: ASWebAuthenticationPresentationContextProviding {
    /// The bridge's window, or the foreground scene's key window while a
    /// full-screen modal covers it; a detached window would present nowhere.
    public func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        if let window = bridge?.viewController?.view.window { return window }
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let scene = scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
        return scene?.keyWindow ?? scene?.windows.first ?? ASPresentationAnchor()
    }
}

/// What the page last reported for the chrome around it.
struct NativeTheme {
    /// The frontend's own `bg-primary`. Until a page reports its theme the
    /// app follows the system with these, as the launch screen does (the
    /// `AppBackground` color asset; keep the two in step).
    static let lightColor = UIColor.white
    static let darkColor = UIColor(hex: "#131417")!
    static let system = UIColor { $0.userInterfaceStyle == .dark ? darkColor : lightColor }

    let dark: Bool
    let color: UIColor
}

extension UIColor {
    /// `#rrggbb` only — the one form the frontend's token table emits.
    convenience init?(hex: String) {
        let digits = hex.hasPrefix("#") ? hex.dropFirst() : Substring(hex)
        guard digits.count == 6, digits.allSatisfy(\.isHexDigit), let value = UInt32(digits, radix: 16) else { return nil }
        self.init(
            red: CGFloat((value >> 16) & 0xFF) / 255,
            green: CGFloat((value >> 8) & 0xFF) / 255,
            blue: CGFloat(value & 0xFF) / 255,
            alpha: 1
        )
    }
}

/// Every message to Capacitor's bridge passes through here first.
///
/// `allowNavigation` is `*` and Capacitor injects its bridge into whatever
/// page is on top, so without this any SSO hop, or a third-party iframe
/// posting to `webkit.messageHandlers.bridge` directly, could drive native
/// code. A message is let through only when:
/// - it comes from the main frame of the bundled picker or the active
///   server (Capacitor's own JS is main-frame-only, so nothing legitimate
///   is lost);
/// - it names a plugin already registered. Capacitor otherwise instantiates
///   any `@objc` class named by `pluginId` and lets it replace the registered
///   instance, e.g. a fresh, unguarded `ServerConfigPlugin`;
/// - for the picker-only `ServerConfig` methods, it comes from the picker.
///
/// Checked against the sending frame, which a page can't forge, rather than
/// `webView.url`, which already names the next page while the last one's
/// calls are still queued.
final class PluginCallGate: NSObject, WKScriptMessageHandler, WKScriptMessageHandlerWithReply {
    private static let name = "bridge"
    private static let authName = "hashtNativeAuth"

    private let capacitor: WebViewDelegationHandler
    // The bridge owns the content controller that retains this gate.
    private weak var bridge: CapacitorBridge?
    private let pickerOrigins: Set<String>
    private let activeOrigin: () -> String?

    private init(bridge: CapacitorBridge, pickerOrigins: Set<String>, activeOrigin: @escaping () -> String?) {
        self.capacitor = bridge.webViewDelegationHandler
        self.bridge = bridge
        self.pickerOrigins = pickerOrigins
        self.activeOrigin = activeOrigin
    }

    /// Replaces Capacitor's message handler with this one in front of it.
    static func install(in bridge: CapacitorBridge, pickerOrigins: Set<String>, activeOrigin: @escaping () -> String?) {
        let controller = bridge.webViewDelegationHandler.contentController
        controller.removeScriptMessageHandler(forName: name)
        let gate = PluginCallGate(bridge: bridge, pickerOrigins: pickerOrigins, activeOrigin: activeOrigin)
        controller.add(gate, name: name)
        controller.addScriptMessageHandler(gate, contentWorld: .page, name: authName)
        if let url = Bundle.main.url(forResource: "native-auth", withExtension: "js", subdirectory: "public/native"),
           let script = try? String(contentsOf: url, encoding: .utf8) {
            controller.addUserScript(WKUserScript(source: script, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        }
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage,
                               replyHandler: @escaping (Any?, String?) -> Void) {
        let frame = message.frameInfo
        guard message.name == Self.authName, let body = message.body as? [String: Any],
              let method = body["method"] as? String,
              NativeAuthContext.acceptsReply(method: method, mainFrame: frame.isMainFrame,
                                             origin: Self.originKey(frame.securityOrigin), activeOrigin: activeOrigin()),
              let plugin = bridge?.plugin(withName: "NativeAuth") as? NativeAuthPlugin else {
            replyHandler(["error": ["message": "Native sign-in is not available here.", "code": "FORBIDDEN"]], nil)
            return
        }
        plugin.handleDocumentCall(method: method, options: body["options"] as? [String: Any] ?? [:], reply: replyHandler)
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        // Capacitor ignores anything else.
        guard let body = message.body as? [String: Any] else { return }
        let type = body["type"] as? String
        let pluginId = body["pluginId"] as? String
        let method = body["methodName"] as? String
        let frame = message.frameInfo
        let verdict = PluginCallPolicy.verdict(
            type: type, pluginId: pluginId, method: method,
            isRegistered: { [bridge] in bridge?.plugin(withName: $0) != nil },
            mainFrame: frame.isMainFrame, origin: Self.originKey(frame.securityOrigin),
            pickerOrigins: pickerOrigins, activeOrigin: activeOrigin())
        guard verdict == .allow else {
            if type == "message", let pluginId, let method, let callbackId = body["callbackId"] as? String {
                let (reason, code) = switch verdict {
                case .unknownPlugin: ("\(pluginId) is not available.", "UNIMPLEMENTED")
                case .pickerOnly: ("Only the server picker can do that.", "FORBIDDEN")
                case .restricted: ("This native capability is not available here.", "FORBIDDEN")
                default: ("Only the active server's page can use the app.", "FORBIDDEN")
                }
                reject(message, pluginId: pluginId, method: method, callbackId: callbackId, reason: reason, code: code)
            }
            return
        }
        if type == "message", pluginId == "ServerConfig", method == "setTheme",
           let callbackId = body["callbackId"] as? String {
            let fromPicker = frame.isMainFrame && pickerOrigins.contains(Self.originKey(frame.securityOrigin))
            (bridge?.plugin(withName: "ServerConfig") as? ServerConfigPlugin)?.themeCallers.note(callbackId, fromPicker: fromPicker)
        }
        capacitor.userContentController(controller, didReceive: message)
    }

    static func originKey(_ origin: WKSecurityOrigin) -> String {
        let scheme = origin.protocol.lowercased()
        let port = origin.port == 0 || (scheme == "https" && origin.port == 443)
            || (scheme == "http" && origin.port == 80) ? "" : ":\(origin.port)"
        return "\(origin.protocol)://\(origin.host)\(port)".lowercased()
    }

    /// Settles the caller's promise the way the bridge would, in its own frame.
    private func reject(_ message: WKScriptMessage, pluginId: String, method: String, callbackId: String,
                        reason: String, code: String) {
        let result: [String: Any] = [
            "callbackId": callbackId, "pluginId": pluginId, "methodName": method, "success": false,
            "error": ["message": reason, "code": code]
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: result),
              let json = String(data: data, encoding: .utf8) else { return }
        message.webView?.evaluateJavaScript("window.Capacitor?.fromNative?.(\(json))", in: message.frameInfo, in: .page)
    }
}

/// The gate's decision, kept free of WebKit for a host-side test.
enum PluginCallPolicy {
    static let pickerOnly: Set<String> = ["list", "add", "remove", "rename", "setDefault", "connect", "probe"]
    private static let blocked: Set<String> = ["WebView", "CapacitorHttp", "CapacitorCookies", "Preferences", "Browser"]
    private static let instancePlugins: Set<String> = [
        "ServerConfig", "NativePush", "AppShortcuts", "CallCapture", "ScreenAwake"
    ]

    enum Verdict: Equatable { case allow, unknownPlugin, wrongFrame, pickerOnly, restricted }

    static func isPrivilegedPrompt(_ prompt: String) -> Bool {
        guard let body = try? JSONSerialization.jsonObject(with: Data(prompt.utf8), options: .fragmentsAllowed),
              let type = (body as? [String: Any])?["type"] as? String else { return false }
        return type == "CapacitorCookies.get" || type == "CapacitorCookies.set"
    }

    static func verdict(type: String?, pluginId: String?, method: String?, isRegistered: (String) -> Bool,
                        mainFrame: Bool, origin: String, pickerOrigins: Set<String>, activeOrigin: String?) -> Verdict {
        let fromPicker = mainFrame && pickerOrigins.contains(origin)
        // Every frame: an unregistered name would be instantiated by class name.
        if type == "message" {
            guard let pluginId else { return .unknownPlugin }
            if blocked.contains(pluginId) || (pluginId == "App" && method != "getInfo") { return .restricted }
            guard isRegistered(pluginId) else { return .unknownPlugin }
        }
        guard fromPicker || (mainFrame && activeOrigin != nil && origin == activeOrigin) else { return .wrongFrame }
        if type == "message", pluginId == "NativeAuth" { return .restricted }
        if type == "message", pluginId == "ServerConfig", let method, pickerOnly.contains(method), !fromPicker {
            return .pickerOnly
        }
        if type == "message", let pluginId, pluginId != "App", !fromPicker, !instancePlugins.contains(pluginId) {
            return .restricted
        }
        return .allow
    }
}

/// The probe's error for a 3xx, kept free of URLSession for a host-side test.
/// Copy matches Android's `ServerConfigPlugin.probeRedirectMessage`.
enum ProbeRedirect {
    static func message(status: Int, location: String?, from request: URL) -> String {
        guard let location = location?.trimmingCharacters(in: .whitespaces), !location.isEmpty,
              let target = URL(string: location, relativeTo: request)?.absoluteURL,
              let origin = displayOrigin(target)
        else { return "That server returned \(status)." }
        // Same origin: something other than the health endpoint answered.
        guard origin != displayOrigin(request) else { return "That address doesn't look like a Hasht server." }
        return "That address redirects to \(origin) — use that address instead."
    }

    /// scheme://host[:port] the way the picker would save it.
    static func displayOrigin(_ url: URL) -> String? {
        guard let scheme = url.scheme?.lowercased(), scheme == "https" || scheme == "http",
              var host = url.host?.lowercased(), !host.isEmpty else { return nil }
        if host.hasSuffix(".") { host.removeLast() }
        if host.contains(":") && !host.hasPrefix("[") { host = "[\(host)]" }
        guard !host.isEmpty else { return nil }
        let port = url.port.flatMap { (scheme == "https" && $0 == 443) || (scheme == "http" && $0 == 80) ? nil : $0 }
        return "\(scheme)://\(host)\(port.map { ":\($0)" } ?? "")"
    }
}

/// The probe's best-effort name, fetched alongside the health check. Kept
/// free of URLSession for a host-side test; Android's `ProbeName` matches.
final class ProbeName {
    /// From the probe's start: a slow name never holds up a healthy server longer.
    static let budget: TimeInterval = 3

    let wanted: Bool
    private let deadline: DispatchTime
    private let group = DispatchGroup()
    private let lock = NSLock()
    private var value: String?
    private var done = false

    init(wanted: Bool, start: DispatchTime = .now()) {
        self.wanted = wanted
        deadline = start + Self.budget
        if wanted { group.enter() }
    }

    func finish(_ name: String?) {
        lock.lock(); defer { lock.unlock() }
        guard wanted, !done else { return }
        done = true
        value = name
        group.leave()
    }

    /// Blocks until the name arrives or the budget runs out.
    func wait() -> String? {
        _ = group.wait(timeout: deadline)
        lock.lock(); defer { lock.unlock() }
        return value
    }
}

/// A bridge-free view of the exact origin, used only to remove one saved auth key.
private final class AccountRemoval: NSObject, WKScriptMessageHandler, WKNavigationDelegate, URLSessionTaskDelegate {
    private let origin: String
    private let key: String
    private let done: () -> Void
    private var view: WKWebView?
    init(origin: String, key: String, done: @escaping () -> Void) {
        self.origin = origin; self.key = key; self.done = done
    }
    func start() {
        guard let configData = try? JSONSerialization.data(withJSONObject: ["origin": origin, "key": key]),
              let config = String(data: configData, encoding: .utf8),
              let url = URL(string: origin + "/api/health") else { done(); return }
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        configuration.userContentController.add(self, name: "removedAccount")
        configuration.userContentController.addUserScript(WKUserScript(source: """
        (() => {
          const config = \(config);
          if (location.origin !== config.origin || window !== window.top) return;
          const raw = localStorage.getItem(config.key);
          localStorage.removeItem(config.key);
          let token = '';
          try { token = JSON.parse(raw || 'null')?.token || ''; } catch (_) {}
          window.webkit.messageHandlers.removedAccount.postMessage(token);
        })();
        """, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        view = WKWebView(frame: .zero, configuration: configuration)
        view?.navigationDelegate = self
        view?.load(URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10))
        DispatchQueue.main.asyncAfter(deadline: .now() + 12) { [weak self] in self?.finish() }
    }
    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.frameInfo.isMainFrame,
              message.frameInfo.request.url.map(ServerConfigPlugin.originKey) == origin,
              let token = message.body as? String else { return }
        if !token.isEmpty, let url = URL(string: origin + "/api/auth/logout") {
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.timeoutInterval = 10
            request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
            let session = URLSession(configuration: .ephemeral, delegate: self, delegateQueue: nil)
            session.dataTask(with: request) { _, _, _ in session.finishTasksAndInvalidate() }.resume()
        }
        finish()
    }
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        decisionHandler(action.request.url.map(ServerConfigPlugin.originKey) == origin ? .allow : .cancel)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) { completionHandler(nil) }
    private func finish() {
        guard let view else { return }
        view.stopLoading()
        view.configuration.userContentController.removeScriptMessageHandler(forName: "removedAccount")
        self.view = nil
        done()
    }
}

/// Hands the 3xx itself to the probe's completion handler.
private final class ProbeRedirectRefusal: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

/// Which `setTheme` calls the bridge gate saw come from the picker, by
/// callback id. Written on main by the gate, read on the plugin queue.
final class ThemeCallers {
    private let lock = NSLock()
    private var callers: [String: Bool] = [:]

    func note(_ callbackId: String, fromPicker: Bool) {
        lock.lock(); defer { lock.unlock() }
        // Bounded: an id the plugin never takes must not pile up.
        if callers.count > 32 { callers.removeAll() }
        callers[callbackId] = fromPicker
    }

    func take(_ callbackId: String) -> Bool? {
        lock.lock(); defer { lock.unlock() }
        return callers.removeValue(forKey: callbackId)
    }
}

/// Signing out invalidates an action even when the saved server entry does not change.
final class AttachmentActionGeneration {
    private let lock = NSLock()
    private var value = UUID()
    func snapshot() -> UUID { lock.lock(); defer { lock.unlock() }; return value }
    func invalidate() { lock.lock(); defer { lock.unlock() }; value = UUID() }
    func matches(_ token: UUID) -> Bool { snapshot() == token }
}

/// Shared validation for the initial URL and every download redirect.
enum AttachmentFileURL {
    static func parse(_ raw: String, secure: Bool) -> URL? {
        guard raw.utf8.count <= 16384, let parts = URLComponents(string: raw),
              let scheme = parts.scheme?.lowercased(), scheme == "https" || (!secure && scheme == "http"),
              let host = parts.host, !host.isEmpty, parts.user == nil, parts.password == nil else { return nil }
        return parts.url
    }

    static func filename(_ raw: String?) -> String {
        let invalid = CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "/\\:"))
        let name = (raw ?? "attachment").components(separatedBy: invalid).joined(separator: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return name.isEmpty || name == "." || name == ".." ? "attachment" : String(name.prefix(180))
    }
}

/// URLSession writes directly to disk, so a large file never crosses the JS bridge.
private final class AttachmentFileDownload: NSObject, URLSessionTaskDelegate {
    private var secure = false
    private var redirects = 0

    func start(url: URL, filename: String?, completion: @escaping (Result<URL, Error>) -> Void) {
        secure = url.scheme?.lowercased() == "https"
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForRequest = 60
        config.timeoutIntervalForResource = 3600
        let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        session.downloadTask(with: url) { file, response, error in
            defer { session.finishTasksAndInvalidate() }
            do {
                if let error { throw error }
                guard let response = response as? HTTPURLResponse, response.statusCode == 200, let file else {
                    throw NSError(domain: "Attachment", code: 1, userInfo: [NSLocalizedDescriptionKey: "The attachment server refused the download."])
                }
                let folder = FileManager.default.temporaryDirectory.appendingPathComponent("attachment-" + UUID().uuidString, isDirectory: true)
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let destination = folder.appendingPathComponent(AttachmentFileURL.filename(filename ?? response.suggestedFilename))
                do { try FileManager.default.moveItem(at: file, to: destination) }
                catch { try? FileManager.default.removeItem(at: folder); throw error }
                completion(.success(destination))
            } catch { completion(.failure(error)) }
        }.resume()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        redirects += 1
        guard redirects <= 10, let raw = request.url?.absoluteString,
              let url = AttachmentFileURL.parse(raw, secure: secure) else {
            completionHandler(nil)
            return
        }
        secure = secure || url.scheme?.lowercased() == "https"
        // Construct a fresh request: no cookie or authorization header follows a redirect.
        completionHandler(URLRequest(url: url))
    }
}
