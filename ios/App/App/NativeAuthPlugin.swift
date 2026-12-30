import AuthenticationServices
import Capacitor
import CryptoKit
import UIKit

/// Passkey sign-in handed off to `ASWebAuthenticationSession`.
///
/// WKWebView only runs WebAuthn for relying parties in the app's Associated
/// Domains entitlement, which is fixed at build time — so no self-hosted
/// instance can be one. The auth session is Safari's own engine, where
/// passkeys work at any origin; the instance's approve page sends a one-time
/// code back over `hasht://auth`, and the code is redeemed here for a session.
///
/// The server side is `auth::native` in the chat repo. Mirrors
/// `hasht-desktop`'s `nativeAuth.ts`: the verifier never leaves this process,
/// so a code intercepted on its way back is useless on its own.
///
/// Two ways in:
/// - `signIn()`, from the instance's own login screen.
/// - `hasht://signin?server=<origin>`, from the web app's settings on this
///   device. That link can come from any page naming any host, so it never
///   adds or switches a server until the user confirms and the sign-in
///   succeeds. The page collects the result through `takePendingAuth()` once
///   the webview has moved to that server.
@objc(NativeAuthPlugin)
public class NativeAuthPlugin: CAPPlugin, CAPBridgedPlugin, ASWebAuthenticationPresentationContextProviding {
    public let identifier = "NativeAuthPlugin"
    public let jsName = "NativeAuth"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "signIn", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "takePendingAuth", returnType: CAPPluginReturnPromise)
    ]

    private enum Failure: Error {
        case cancelled
        case message(String)
    }

    private struct Handoff {
        let requestId: String
        let verifier: String
    }

    private final class NoRedirects: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static let authSession = URLSession(configuration: .ephemeral, delegate: NoRedirects(), delegateQueue: nil)

    /// Auth for a server the webview is about to load, keyed by server id.
    private var pendingAuth: [String: [String: Any]] = [:]
    private var session: ASWebAuthenticationSession?
    private var busy = false

    private var serverConfig: ServerConfigPlugin? {
        bridge?.plugin(withName: "ServerConfig") as? ServerConfigPlugin
    }

    override public func load() {
        NotificationCenter.default.addObserver(
            self, selector: #selector(urlOpened(_:)), name: .capacitorOpenURL, object: nil)
    }

    // MARK: - From the page

    func handleDocumentCall(method: String, options: [String: Any], reply: @escaping (Any?, String?) -> Void) {
        // WebKit owns the reply promise in the sending document.
        guard let call = CAPPluginCall(callbackId: "", methodName: method, options: options, success: { result, _ in
            reply(["data": result?.data ?? [:]], nil)
        }, error: { error in
            reply(["error": ["message": error?.message ?? "Native sign-in failed.", "code": error?.code ?? "FAILED"]], nil)
        }) else {
            reply(nil, "Could not start native sign-in.")
            return
        }
        switch method {
        case "signIn": beginSignIn(call)
        case "takePendingAuth": takePendingAuth(call)
        default: call.unimplemented()
        }
    }

    private func beginSignIn(_ call: CAPPluginCall) {
        guard let servers = serverConfig, let active = servers.activeServer, let base = URL(string: active.url) else {
            call.reject("No server is selected.")
            return
        }
        let initiatingServerId = active.id
        let initiatingGeneration = servers.navigationGeneration
        guard NativeAuthContext.matchesLoadedServer(serverId: initiatingServerId, loadedServerId: servers.loadedServerId,
                                                    origin: base, documentURL: bridge?.webView?.url) else {
            call.reject("Sign-in context changed.", "FORBIDDEN")
            return
        }
        // The page's Register tab and invite: they only pick the browser's tab
        // and fill its invite field, so a code that isn't one is dropped.
        var query: [URLQueryItem] = []
        if let invite = call.getString("invite"),
           invite.range(of: "^[A-Za-z0-9]{1,32}$", options: .regularExpression) != nil {
            query.append(URLQueryItem(name: "invite", value: invite))
        }
        if call.getBool("register") == true { query.append(URLQueryItem(name: "register", value: "1")) }
        // What the Register form already had, so the browser's is filled in.
        for (option, param) in [("username", "username"), ("displayName", "display_name")] {
            if let value = call.getString(option).map({ $0.trimmingCharacters(in: .whitespaces) }),
               (1...255).contains(value.count), value.rangeOfCharacter(from: .controlCharacters) == nil {
                query.append(URLQueryItem(name: param, value: value))
            }
        }
        let fragment = call.getBool("register") == true
            ? SignupPrefill.fragment(
                email: SignupPrefill.email(call.getString("email")),
                birthday: SignupPrefill.birthday(call.getString("birthday")),
                visibility: SignupPrefill.visibility(call.getString("birthdayVisibility")))
            : nil
        // The user just tapped Sign in on this server's own page: nothing to confirm.
        run(base: base, confirmHost: false, query: query, fragment: fragment) { [weak self] result in
            switch result {
            case .success(let auth):
                DispatchQueue.main.async {
                    guard let servers = self?.serverConfig,
                          NativeAuthContext.matches(serverId: initiatingServerId, activeServerId: servers.activeServer?.id,
                                                    loadedServerId: servers.loadedServerId,
                                                    initiatingGeneration: initiatingGeneration,
                                                    navigationGeneration: servers.navigationGeneration,
                                                    origin: base, documentURL: self?.bridge?.webView?.url) else {
                        call.reject("Sign-in context changed.", "FORBIDDEN")
                        return
                    }
                    call.resolve(["auth": auth])
                }
            case .failure(.cancelled):
                call.reject("Sign-in cancelled.", "cancelled")
            case .failure(.message(let message)):
                call.reject(message)
            }
        }
    }

    // `pendingAuth` is only touched on main; these arrive on the bridge queue.
    func forgetAccount(_ id: String) {
        DispatchQueue.main.async { self.pendingAuth.removeValue(forKey: id) }
    }

    private func takePendingAuth(_ call: CAPPluginCall) {
        guard let servers = serverConfig, let active = servers.activeServer, let base = URL(string: active.url),
              NativeAuthContext.matchesLoadedServer(serverId: active.id, loadedServerId: servers.loadedServerId,
                                                    origin: base, documentURL: bridge?.webView?.url) else {
            call.reject("Sign-in context changed.", "FORBIDDEN")
            return
        }
        let auth = pendingAuth.removeValue(forKey: active.id)
        call.resolve(["auth": auth ?? NSNull()])
    }

    // MARK: - From hasht://signin

    @objc private func urlOpened(_ notification: Notification) {
        guard let url = (notification.object as? [String: Any])?["url"] as? URL,
              url.scheme == "hasht", url.host == "signin",
              let raw = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                .queryItems?.first(where: { $0.name == "server" })?.value,
              let origin = Self.httpsOrigin(raw)
        else { return }

        let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems
        let path = DeepLinks.continuationPath(items?.first(where: { $0.name == "path" })?.value)
        let invite = path.hasPrefix("/invite/") ? String(path.dropFirst(8)) : nil
        let query = invite.map { [URLQueryItem(name: "invite", value: $0)] } ?? []
        run(base: origin, confirmHost: true, query: query) { [weak self] result in
            switch result {
            case .success(let auth):
                var continued = auth
                continued["continuation_path"] = path
                self?.adopt(continued, for: origin)
            case .failure(.cancelled):
                break
            case .failure(.message(let message)):
                self?.alert(title: "Couldn't sign in", message: message)
            }
        }
    }

    /// Reuse the authenticated account while keeping other accounts separate.
    private func adopt(_ auth: [String: Any], for origin: URL) {
        guard let servers = serverConfig else { return }
        let finish = { (id: String) in
            DispatchQueue.main.async {
                self.pendingAuth[id] = auth
                servers.activate(id)
            }
        }
        if let id = servers.accountForSignIn(origin: origin, username: auth["username"] as? String) {
            finish(id)
            return
        }
        servers.fetchName(base: origin) { name in
            DispatchQueue.main.async {
                // Recheck after the asynchronous request in case the saved list changed.
                if let id = servers.accountForSignIn(origin: origin, username: auth["username"] as? String) {
                    finish(id)
                    return
                }
                finish(servers.addServer(url: origin.absoluteString, name: name ?? origin.host ?? "Hasht"))
            }
        }
    }

    /// `https` only, reduced to its origin. The link's source is untrusted.
    private static func httpsOrigin(_ raw: String) -> URL? {
        guard let url = URL(string: raw), url.scheme?.lowercased() == "https",
              let host = url.host, !host.isEmpty
        else { return nil }
        var parts = URLComponents()
        parts.scheme = "https"
        parts.host = host
        parts.port = url.port
        return parts.url
    }

    // MARK: - The handoff

    private func run(
        base: URL, confirmHost: Bool, query: [URLQueryItem] = [], fragment: String? = nil,
        completion: @escaping (Result<[String: Any], Failure>) -> Void
    ) {
        DispatchQueue.main.async {
            guard !self.busy else {
                completion(.failure(.message("A sign-in is already in progress.")))
                return
            }
            self.busy = true
            let done: (Result<[String: Any], Failure>) -> Void = { result in
                DispatchQueue.main.async {
                    self.busy = false
                    self.session = nil
                    completion(result)
                }
            }
            let proceed = {
                self.start(base: base) { started in DispatchQueue.main.async {
                    switch started {
                    case .failure(let failure):
                        done(.failure(failure))
                    case .success(let handoff):
                        self.openBrowser(base: base, handoff: handoff, query: query, fragment: fragment) { code in
                            switch code {
                            case .failure(let failure):
                                done(.failure(failure))
                            case .success(let code):
                                self.exchange(base: base, handoff: handoff, code: code, completion: done)
                            }
                        }
                    }
                } }
            }
            guard confirmHost else { return proceed() }
            self.confirm(host: base.host ?? base.absoluteString) { go in
                go ? proceed() : done(.failure(.cancelled))
            }
        }
    }

    private func start(base: URL, completion: @escaping (Result<Handoff, Failure>) -> Void) {
        var bytes = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else {
            completion(.failure(.message("Couldn't start sign-in.")))
            return
        }
        let verifier = Self.hex(bytes)
        let challenge = Self.hex(Array(SHA256.hash(data: Data(verifier.utf8))))

        post(base, "/api/auth/native/start", [
            "challenge": challenge,
            "device_label": "Hasht on \(UIDevice.current.model)"
        ]) { status, json in
            if status == 404 {
                completion(.failure(.message(
                    "This server hasn't enabled app sign-in. Ask the admin to turn it on, or sign in with a password.")))
                return
            }
            // `match_code` is deprecated and ignored: Authorize now asks for a step-up.
            guard status == 200, let requestId = json?["request_id"] as? String else {
                completion(.failure(.message("Couldn't start sign-in (\(status)).")))
                return
            }
            completion(.success(Handoff(requestId: requestId, verifier: verifier)))
        }
    }

    /// The confirm a `hasht://signin` link must never skip: any page can send
    /// one naming any host.
    private func confirm(host: String, completion: @escaping (Bool) -> Void) {
        let alert = UIAlertController(
            title: "Sign in to \(host)?",
            message: "Your browser will open so you can sign in and approve.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in completion(false) })
        alert.addAction(UIAlertAction(title: "Continue", style: .default) { _ in completion(true) })
        present(alert)
    }

    private func openBrowser(
        base: URL, handoff: Handoff, query: [URLQueryItem], fragment: String?,
        completion: @escaping (Result<String, Failure>) -> Void
    ) {
        var target = URLComponents(url: base, resolvingAgainstBaseURL: false)
        target?.path = "/"
        target?.queryItems = [URLQueryItem(name: "native_auth", value: handoff.requestId)] + query
        // Already percent-encoded; never in the query, which servers log.
        target?.percentEncodedFragment = fragment
        guard let url = target?.url else {
            completion(.failure(.message("Couldn't open sign-in.")))
            return
        }

        let handler: (URL?, Error?) -> Void = { callback, error in
            if let error = error as? ASWebAuthenticationSessionError, error.code == .canceledLogin {
                completion(.failure(.cancelled))
                return
            }
            if let callback, callback.host == "auth",
               let items = URLComponents(url: callback, resolvingAgainstBaseURL: false)?.queryItems,
               items.first(where: { $0.name == "request_id" })?.value == handoff.requestId,
               items.first(where: { $0.name == "cancelled" })?.value == "1" {
                completion(.failure(.cancelled))
                return
            }
            // Only the request this session opened; anything else is a stray link.
            guard let callback = callback, callback.host == "auth",
                  let items = URLComponents(url: callback, resolvingAgainstBaseURL: false)?.queryItems,
                  items.first(where: { $0.name == "request_id" })?.value == handoff.requestId,
                  let code = items.first(where: { $0.name == "code" })?.value
            else {
                completion(.failure(.message("That sign-in didn't complete. Try again.")))
                return
            }
            completion(.success(code))
        }

        let session: ASWebAuthenticationSession
        if #available(iOS 17.4, *) {
            session = ASWebAuthenticationSession(
                url: url, callback: .customScheme("hasht"), completionHandler: handler)
        } else {
            session = ASWebAuthenticationSession(
                url: url, callbackURLScheme: "hasht", completionHandler: handler)
        }
        session.presentationContextProvider = self
        // Not ephemeral: sharing Safari's data is what lets a user already
        // signed in there just tap Authorize.
        session.prefersEphemeralWebBrowserSession = false
        self.session = session
        if !session.start() {
            completion(.failure(.message("Couldn't open sign-in.")))
        }
    }

    private func exchange(
        base: URL, handoff: Handoff, code: String,
        completion: @escaping (Result<[String: Any], Failure>) -> Void
    ) {
        post(base, "/api/auth/native/exchange", [
            "request_id": handoff.requestId,
            "code": code,
            "verifier": handoff.verifier
        ]) { status, json in
            guard status == 200, let json = json else {
                completion(.failure(.message("That sign-in didn't work. Try again from the app.")))
                return
            }
            completion(.success(json))
        }
    }

    // MARK: - Plumbing

    public func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        bridge?.viewController?.view.window ?? ASPresentationAnchor()
    }

    private func present(_ controller: UIViewController) {
        DispatchQueue.main.async {
            var top = self.bridge?.viewController
            while let next = top?.presentedViewController { top = next }
            top?.present(controller, animated: true)
        }
    }

    private func alert(title: String, message: String) {
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        present(alert)
    }

    private func post(
        _ base: URL, _ path: String, _ body: [String: String],
        completion: @escaping (Int, [String: Any]?) -> Void
    ) {
        guard let url = URL(string: path, relativeTo: base) else {
            completion(0, nil)
            return
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 15
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try? JSONSerialization.data(withJSONObject: body)
        Self.authSession.dataTask(with: request) { data, response, _ in
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            let json = data.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            completion(status, json)
        }.resume()
    }

    private static func hex(_ bytes: [UInt8]) -> String {
        bytes.map { String(format: "%02x", $0) }.joined()
    }
}

enum NativeAuthContext {
    static func acceptsReply(method: String, mainFrame: Bool, origin: String, activeOrigin: String?) -> Bool {
        mainFrame && activeOrigin == origin && (method == "signIn" || method == "takePendingAuth")
    }

    static func matches(serverId: String, activeServerId: String?, loadedServerId: String?,
                        initiatingGeneration: UInt64, navigationGeneration: UInt64, origin: URL, documentURL: URL?) -> Bool {
        serverId == activeServerId && initiatingGeneration == navigationGeneration
            && matchesLoadedServer(serverId: serverId, loadedServerId: loadedServerId, origin: origin, documentURL: documentURL)
    }

    static func matchesLoadedServer(serverId: String, loadedServerId: String?, origin: URL, documentURL: URL?) -> Bool {
        serverId == loadedServerId && matchesOrigin(origin, documentURL: documentURL)
    }

    static func matchesOrigin(_ origin: URL, documentURL: URL?) -> Bool {
        guard let scheme = origin.scheme?.lowercased(), let host = origin.host?.lowercased(), !host.isEmpty,
              let documentURL = documentURL, documentURL.scheme?.lowercased() == scheme,
              documentURL.host?.lowercased() == host else { return false }
        let defaultPort = scheme == "https" ? 443 : (scheme == "http" ? 80 : -1)
        return (origin.port ?? defaultPort) == (documentURL.port ?? defaultPort)
    }
}
