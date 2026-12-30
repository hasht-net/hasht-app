import Foundation

/// Which saved server a link opens in. Pure (Foundation only) so the rules are
/// testable with `scripts/test-deeplinks-ios.sh`; `ServerConfigPlugin` does the
/// loading and dialogs. The Java twin is `DeepLinks.java`; keep the two in step.
///
/// Every link is untrusted: it only ever becomes an https URL on an
/// allowlisted path, never anything the page would run.
enum DeepLinks {
    /// The hosted instance: a link to it may add it without asking.
    static let hostedOrigin = "https://chat.hasht.net"

    private static let pendingFriendsQuery = "friends=pending"
    private static let pendingFriendsPath = "/?" + pendingFriendsQuery

    struct Target: Equatable {
        let origin: String
        let url: URL
    }

    /// An https link (universal link, banner) or `hasht://open?url=…`, reduced
    /// to its origin plus an allowlisted destination. Otherwise opens the
    /// instance root. Nil for anything else.
    static func target(_ raw: URL) -> Target? {
        var link = raw
        if link.scheme?.lowercased() == "hasht" {
            guard link.host?.lowercased() == "open",
                  let inner = URLComponents(url: link, resolvingAgainstBaseURL: false)?
                    .queryItems?.first(where: { $0.name == "url" })?.value,
                  let url = URL(string: inner)
            else { return nil }
            link = url
        }
        guard link.scheme?.lowercased() == "https", let host = link.host, !host.isEmpty,
              link.user == nil, link.password == nil
        else { return nil }
        let origin = originKey(link)
        let components = URLComponents(url: link, resolvingAgainstBaseURL: false)
        let path = components?.percentEncodedPath ?? ""
        let destination: String
        if path == "/", components?.percentEncodedQuery == pendingFriendsQuery {
            destination = pendingFriendsPath
        } else {
            destination = isRoutedPath(path) ? path : "/"
        }
        guard let url = URL(string: origin + destination) else { return nil }
        return Target(origin: origin, url: url)
    }

    /// Whether a link tapped inside the webview should go through the router.
    static func isRoutedPath(_ path: String) -> Bool {
        matches(path, #"^/invite/[A-Za-z0-9]{1,32}/?$"#)
            || matches(path, #"^/servers/[0-9a-fA-F-]{1,64}$"#)
            || matches(path, #"^/channels/[0-9a-fA-F-]{1,64}/[0-9a-fA-F-]{1,64}$"#)
    }

    static func continuationPath(_ value: String?) -> String {
        guard let value else { return "/" }
        if value == "/" || value == pendingFriendsPath { return value }
        guard isRoutedPath(value) else { return "/" }
        return value.hasSuffix("/") ? String(value.dropLast()) : value
    }

    struct Entry {
        let id: String
        let url: String
    }

    enum Decision: Equatable {
        case addHosted
        case confirmAdd
        case open(String)
        case choose([String])
    }

    /// Only entries on the link's own origin count: no entry adds one (silently
    /// for the hosted instance, after a confirm for any other), one entry
    /// opens there, several use the default if it's among them and otherwise
    /// ask.
    static func decide(_ target: Target, entries: [Entry], defaultId: String?) -> Decision {
        let matching = entries.filter { URL(string: $0.url).map(originKey) == target.origin }.map(\.id)
        if matching.isEmpty { return target.origin == hostedOrigin ? .addHosted : .confirmAdd }
        if matching.count == 1 { return .open(matching[0]) }
        if let defaultId, matching.contains(defaultId) { return .open(defaultId) }
        return .choose(matching)
    }

    struct StepUpCallback: Equatable {
        /// Nil when the user cancelled in the browser.
        let code: String?
        /// The value the shell sent the page, echoed back; nil if absent.
        let state: String?
    }

    /// The security page's `hasht://step-up?code=…` or `?cancelled=1`, with
    /// its `state`. Nil for anything else, including a malformed code.
    static func stepUpCallback(_ url: URL) -> StepUpCallback? {
        guard url.scheme?.lowercased() == "hasht", url.host?.lowercased() == "step-up" else { return nil }
        let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        let value = { (name: String) in items.first(where: { $0.name == name })?.value }
        let state = value("state").flatMap { isHex64($0) ? $0 : nil }
        if let code = value("code"), isHex64(code) { return StepUpCallback(code: code, state: state) }
        return value("cancelled") == "1" ? StepUpCallback(code: nil, state: state) : nil
    }

    /// ASCII only. Not a regex (ICU's `$` also matches before a trailing
    /// newline) nor `isHexDigit` (which accepts fullwidth digits).
    static func isHex64(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy {
            (0x30...0x39).contains($0) || (0x41...0x46).contains($0) || (0x61...0x66).contains($0)
        }
    }

    /// Same shape as `ServerConfigPlugin.originKey`.
    static func originKey(_ url: URL) -> String {
        let port = url.port.map { ":\($0)" } ?? ""
        return "\(url.scheme ?? "")://\(url.host ?? "")\(port)".lowercased()
    }

    private static func matches(_ value: String, _ pattern: String) -> Bool {
        value.range(of: pattern, options: .regularExpression) != nil
    }
}

/// Selection after a successful browser handoff, within one origin only.
enum NativeSignInAccount {
    struct Entry {
        let id: String
        let username: String?
    }

    static func select(_ entries: [Entry], username: String, activeId: String?) -> String? {
        guard !username.isEmpty else { return nil }
        let matches = entries.filter { $0.username == username }
        if let active = matches.first(where: { $0.id == activeId }) { return active.id }
        if let first = matches.first { return first.id }
        // The initial picker entry has no account until its first sign-in.
        if entries.count == 1, let entry = entries.first,
           entry.username == nil, entry.id == activeId { return entry.id }
        return nil
    }
}
