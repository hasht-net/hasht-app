
// Host test for PluginCallPolicy, the decision PluginCallGate makes per bridge message.
var failures = 0
func expect(_ got: PluginCallPolicy.Verdict, _ want: PluginCallPolicy.Verdict, _ what: String) {
    if got != want { failures += 1; print("FAIL \(what): got \(got), want \(want)") }
}
let registered: Set<String> = ["ServerConfig", "NativeAuth", "NativePush", "AppShortcuts", "Console", "App", "Keyboard"]
let picker: Set<String> = ["capacitor://localhost"]
let active = "https://chat.example.com"
func v(_ plugin: String?, _ method: String? = "list", type: String? = "message", main: Bool = true,
       origin: String, active: String? = active) -> PluginCallPolicy.Verdict {
    PluginCallPolicy.verdict(type: type, pluginId: plugin, method: method, isRegistered: registered.contains,
                             mainFrame: main, origin: origin, pickerOrigins: picker, activeOrigin: active)
}
// Lazy class-name loading is blocked from every frame, the picker included.
for origin in ["capacitor://localhost", active, "https://evil.example"] {
    for main in [true, false] {
        expect(v("ServerConfigPlugin", main: main, origin: origin), .unknownPlugin, "ServerConfigPlugin from \(origin) main=\(main)")
        expect(v("NativeAuthPlugin", "signIn", main: main, origin: origin), .unknownPlugin, "NativeAuthPlugin from \(origin)")
        expect(v("NSObject", "description", main: main, origin: origin), .unknownPlugin, "NSObject from \(origin)")
    }
}
expect(v(nil, "list", origin: active), .unknownPlugin, "message without pluginId")
// Picker-only methods: picker main frame only.
for method in PluginCallPolicy.pickerOnly {
    expect(v("ServerConfig", method, origin: "capacitor://localhost"), .allow, "picker \(method)")
    expect(v("ServerConfig", method, origin: active), .pickerOnly, "instance \(method)")
    expect(v("ServerConfig", method, main: false, origin: "capacitor://localhost"), .wrongFrame, "picker iframe \(method)")
}
// Ordinary calls: picker or active instance, main frame only.
expect(v("ServerConfig", "setTheme", origin: active), .allow, "instance setTheme")
expect(v("NativePush", "register", origin: active), .allow, "instance push")
expect(v("App", "getInfo", origin: active), .allow, "instance app version")
for method in ["addListener", "getLaunchUrl", "exitApp"] {
    expect(v("App", method, origin: active), .restricted, "instance App.\(method)")
}
for plugin in ["WebView", "CapacitorHttp", "CapacitorCookies", "Preferences", "Browser", "Keyboard"] {
    expect(v(plugin, "get", origin: active), .restricted, "instance \(plugin)")
}
expect(v("Console", "log", origin: "capacitor://localhost"), .allow, "picker console")
expect(v("NativeAuth", "signIn", origin: active), .restricted, "auth cannot use generic reply delivery")
expect(v("NativeAuth", "takePendingAuth", origin: active), .restricted, "pending auth cannot use generic reply delivery")
expect(v("NativeAuth", "signIn", origin: "capacitor://localhost"), .restricted, "picker cannot use generic auth")
expect(v("NativeAuth", "signIn", main: false, origin: active), .wrongFrame, "same-origin iframe")
expect(v("NativeAuth", "signIn", origin: "https://idp.example"), .wrongFrame, "SSO page")
expect(v("NativePush", "register", origin: active, active: nil), .wrongFrame, "no active server")
expect(v("NativePush", "register", origin: "https://other.example"), .wrongFrame, "previous server's page")
// Non-call messages (js.error logging, interceptors) still need an allowed frame.
expect(v(nil, nil, type: "js.error", origin: active), .allow, "instance js.error")
expect(v(nil, nil, type: "js.error", main: false, origin: "https://ads.example"), .wrongFrame, "iframe js.error")
expect(v(nil, nil, type: "cordova", origin: "https://evil.example"), .wrongFrame, "foreign cordova")
for (prompt, blocked) in [
    (#"{"type":"CapacitorCookies.get"}"#, true), (#"{"type":"CapacitorCookies.set"}"#, true),
    ("Enter a name", false), (#"{"type":"ordinary"}"#, false)
] {
    if PluginCallPolicy.isPrivilegedPrompt(prompt) != blocked {
        failures += 1
        print("FAIL privileged prompt classification")
    }
}
func expectAuth(_ activeId: String?, _ origin: String, _ document: String?, _ want: Bool, _ what: String,
                loadedId: String? = "account-a", generation: UInt64 = 10) {
    let got = NativeAuthContext.matches(serverId: "account-a", activeServerId: activeId, loadedServerId: loadedId,
                                       initiatingGeneration: 10, navigationGeneration: generation,
                                       origin: URL(string: origin)!, documentURL: document.flatMap { URL(string: $0) })
    if got != want { failures += 1; print("FAIL auth context \(what): got \(got), want \(want)") }
}
expectAuth("account-a", active, "https://CHAT.EXAMPLE.COM:443/chat?view=1", true, "same origin")
expectAuth("account-a", active + ":8443", active + ":8443/chat", true, "matching non-default port")
expectAuth("account-a", active, active + ":8443/chat", false, "different port")
expectAuth("account-a", active, "http://chat.example.com:443/chat", false, "different scheme")
expectAuth("account-a", active, "https://chat.example.com.example.org", false, "different host")
expectAuth("account-b", active, active, false, "different account, same origin")
expectAuth(nil, active, active, false, "no active account")
expectAuth("account-a", active, nil, false, "no document")
expectAuth("account-a", "about:blank", "about:blank", false, "no origin")
expectAuth("account-a", active, active, false, "same-origin reload", generation: 11)
expectAuth("account-a", active, active, false, "same account reactivated, no commit", loadedId: nil, generation: 11)
expectAuth("account-a", active, active, false, "old same-origin account still loaded", loadedId: "account-b")
let replyCases: [(String, Bool, String, String?, Bool)] = [
    ("signIn", true, active, active, true),
    ("takePendingAuth", true, active, active, true),
    ("signIn", false, active, active, false),
    ("takePendingAuth", true, "https://sso.example", active, false),
    ("takePendingAuth", true, active + ":8443", active, false),
    ("takePendingAuth", true, active, nil, false),
    ("other", true, active, active, false)
]
for (method, main, origin, activeOrigin, want) in replyCases {
    if NativeAuthContext.acceptsReply(method: method, mainFrame: main, origin: origin, activeOrigin: activeOrigin) != want {
        failures += 1
        print("FAIL auth reply channel: \(method), main=\(main), origin=\(origin)")
    }
}
let pendingCases: [(String?, String?, Bool, String)] = [
    ("account-a", active, true, "target account committed"),
    (nil, active, false, "before the target commits"),
    ("account-b", active, false, "previous same-origin account"),
    ("account-a", "https://other.example", false, "foreign document"),
    ("account-a", nil, false, "unknown document")
]
for (loadedId, document, want, what) in pendingCases {
    let got = NativeAuthContext.matchesLoadedServer(serverId: "account-a", loadedServerId: loadedId,
        origin: URL(string: active)!, documentURL: document.flatMap { URL(string: $0) })
    if got != want { failures += 1; print("FAIL pending auth context \(what): got \(got), want \(want)") }
}
if failures > 0 { print("\(failures) failed"); exit(1) }
print("plugin gate: all passed")
