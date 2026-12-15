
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
if failures > 0 { print("\(failures) failed"); exit(1) }
print("plugin gate: all passed")
