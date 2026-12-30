import Foundation

var failures = 0
func check(_ condition: Bool, _ message: String) {
    if !condition {
        failures += 1
        print("FAIL: \(message)")
    }
}

let hosted = "https://chat.hasht.net"
let message = "/channels/0b6f3c1e-8a2d-4c7e-9f10-2a3b4c5d6e7f/9f102a3b-4c5d-6e7f-0b6f-3c1e8a2d4c7e"
func target(_ raw: String) -> DeepLinks.Target? { URL(string: raw).flatMap(DeepLinks.target) }

// Allowlisted destinations only.
check(target(hosted + "/invite/abc123")?.url.absoluteString == hosted + "/invite/abc123", "invite kept")
check(target(hosted + message + "?x=1#y")?.url.absoluteString == hosted + message, "message kept, query dropped")
check(target(hosted + "/invite/abc?native_auth=1")?.url.absoluteString == hosted + "/invite/abc", "native_auth dropped")
for path in ["/", "/settings", "/invite/a-b", "/invite/abc/extra", "/channels/abc", "/?native_auth=x"] {
    check(target(hosted + path)?.url.absoluteString == hosted + "/", "\(path) opens the root")
}

// hasht://open
let open = target("hasht://open?url=https%3A%2F%2Fchat.example.com%3A8443%2Finvite%2FABC")
check(open?.origin == "https://chat.example.com:8443", "open origin with port")
check(open?.url.absoluteString == "https://chat.example.com:8443/invite/ABC", "open url")
check(target("HTTPS://Chat.Hasht.NET/invite/abc")?.origin == hosted, "origin lowercased")

let pending = "/?friends=pending"
check(target(hosted + pending)?.url.absoluteString == hosted + pending, "Pending destination kept")
let openPending = target("hasht://open?url=https%3A%2F%2Fchat.example.com%3A8443%2F%3Ffriends%3Dpending")
check(openPending?.origin == "https://chat.example.com:8443", "Pending origin with port")
check(openPending?.url.absoluteString == "https://chat.example.com:8443" + pending, "open Pending url")
check(DeepLinks.continuationPath(pending) == pending, "Pending continuation kept")
for path in ["/?friends=", "/?friends=all", "/?friends=pending&token=x", "/?friends=pending&friends=all",
             "//?friends=pending", "/settings?friends=pending"] {
    check(target(hosted + path)?.url.absoluteString == hosted + "/", "\(path) opens the root")
    check(DeepLinks.continuationPath(path) == "/", "\(path) continuation discarded")
}
check(target(hosted + pending + "#token=x")?.url.absoluteString == hosted + pending, "Pending fragment dropped")
check(DeepLinks.continuationPath(pending + "#token=x") == "/", "Pending continuation with fragment discarded")
check(DeepLinks.continuationPath(nil) == "/", "missing continuation opens the root")

// Rejected
for raw in [
    "http://chat.hasht.net/invite/abc",
    "javascript:alert(1)",
    "hasht://open?url=http%3A%2F%2Fchat.hasht.net%2Finvite%2Fabc",
    "hasht://open?url=javascript%3Aalert(1)",
    "hasht://open",
    "hasht://auth?request_id=1&code=2",
    "hasht://signin?server=https%3A%2F%2Fchat.hasht.net",
    "https://user:pass@chat.hasht.net/invite/abc",
] {
    check(target(raw) == nil, "rejects \(raw)")
}

check(DeepLinks.continuationPath("/invite/ABC/") == "/invite/ABC", "continuation normalizes invite slash")
check(DeepLinks.continuationPath("/servers/123-abc") == "/servers/123-abc", "server destination kept")
for path in ["https://evil.test", "//evil.test", "/invite/ABC?token=x", "/invite/ABC#ticket=x", "/?native_auth=x"] {
    check(DeepLinks.continuationPath(path) == "/", "unsafe continuation discarded")
}

// Rules
let invite = target(hosted + "/invite/a")!
let selfHosted = target("https://chat.example.com/invite/a")!
check(DeepLinks.decide(invite, entries: [], defaultId: nil) == .addHosted, "no entry: hosted added silently")
check(DeepLinks.decide(selfHosted, entries: [], defaultId: nil) == .confirmAdd, "no entry: self-hosted confirms")
check(DeepLinks.decide(invite, entries: [.init(id: "s", url: "https://chat.example.com")], defaultId: "s") == .addHosted,
      "self-hosted entry doesn't count for a hosted link")
check(DeepLinks.decide(invite, entries: [.init(id: "s", url: "https://chat.example.com"), .init(id: "h", url: hosted + "/")],
                       defaultId: nil) == .open("h"), "one match opens there")
let several: [DeepLinks.Entry] = [.init(id: "a", url: hosted), .init(id: "s", url: "https://chat.example.com"), .init(id: "b", url: hosted + "/")]
check(DeepLinks.decide(invite, entries: several, defaultId: nil) == .choose(["a", "b"]), "several: ask")
check(DeepLinks.decide(invite, entries: several, defaultId: "b") == .open("b"), "several: default")
check(DeepLinks.decide(invite, entries: several, defaultId: "s") == .choose(["a", "b"]), "default elsewhere: ask")

check(DeepLinks.isRoutedPath("/invite/abc") && DeepLinks.isRoutedPath(message) && !DeepLinks.isRoutedPath("/"), "routed paths")

// hasht://step-up
let stepUpCode = String(repeating: "ab", count: 32)
func stepUp(_ raw: String) -> DeepLinks.StepUpCallback? { URL(string: raw).flatMap(DeepLinks.stepUpCallback) }
let stepUpState = String(repeating: "cd", count: 32)
check(stepUp("hasht://step-up?code=\(stepUpCode)") == .init(code: stepUpCode, state: nil), "step-up code")
check(stepUp("HASHT://STEP-UP?code=\(stepUpCode)") == .init(code: stepUpCode, state: nil), "step-up scheme and host are case-insensitive")
check(stepUp("hasht://step-up?cancelled=1") == .init(code: nil, state: nil), "step-up cancelled")
check(stepUp("hasht://step-up?code=\(stepUpCode)&state=\(stepUpState)") == .init(code: stepUpCode, state: stepUpState), "step-up code with state")
check(stepUp("hasht://step-up?cancelled=1&state=\(stepUpState)") == .init(code: nil, state: stepUpState), "step-up cancel with state")
check(stepUp("hasht://step-up?code=\(stepUpCode)&state=\(stepUpState)%0A")?.state == nil, "malformed state is dropped")
check(!DeepLinks.isHex64(String(repeating: "\u{FF10}", count: 64)), "fullwidth digits are not hex")
check(!DeepLinks.isHex64(stepUpCode + "\n") && DeepLinks.isHex64(stepUpCode.uppercased()), "hex check is exact and case-insensitive")
for raw in [
    "hasht://step-up?code=123456",
    "hasht://step-up?code=\(stepUpCode)0",
    "hasht://step-up?code=\(stepUpCode)%0A",
    "hasht://step-up",
    "hasht://step-up?cancelled=0",
    "hasht://auth?code=\(stepUpCode)",
    "https://chat.hasht.net/step-up?code=\(stepUpCode)",
] {
    check(stepUp(raw) == nil, "ignores \(raw)")
}
check(target("hasht://step-up?code=\(stepUpCode)") == nil, "step-up callback is never routed")

let accounts: [NativeSignInAccount.Entry] = [.init(id: "a", username: "alice"), .init(id: "b", username: "bob")]
check(NativeSignInAccount.select(accounts, username: "alice", activeId: "b") == "a", "handoff reuses same account")
check(NativeSignInAccount.select(accounts, username: "carol", activeId: "a") == nil, "different account stays separate")
check(NativeSignInAccount.select([.init(id: "a", username: nil)], username: "alice", activeId: "a") == "a", "first sign-in reuses picker entry")
check(NativeSignInAccount.select([.init(id: "a", username: nil)], username: "alice", activeId: nil) == nil, "unselected unknown entry is preserved")
check(NativeSignInAccount.select([.init(id: "a", username: "alice"), .init(id: "b", username: "alice")], username: "alice", activeId: "b") == "b", "existing duplicates prefer active account")

if failures > 0 {
    print("\(failures) failed")
    exit(1)
}
print("deeplinks: all passed")
