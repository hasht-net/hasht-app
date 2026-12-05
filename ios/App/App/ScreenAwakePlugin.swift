import Capacitor
import UIKit

/// Whether the screen stays on while the app is in front.
///
/// The default leaves the idle timer to iOS, so the screen dims and locks
/// on the user's Auto-Lock setting and Attention Aware Features keep it on
/// while someone is looking at it. The one exception is a call's video on
/// screen, which stays on the way FaceTime does. `calls` keeps it on for voice calls
/// too, and `always` for as long as the app is open. The choice is per
/// device, shared by every saved server.
///
/// The page reports whether it is in a call; this only decides. A new
/// document starts with no call, so a reload or server switch can't leave
/// the screen held on, while a reload that fails leaves the old page's call
/// in place.
@objc(ScreenAwakePlugin)
public class ScreenAwakePlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "ScreenAwakePlugin"
    public let jsName = "ScreenAwake"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "getMode", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setMode", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "setActivity", returnType: CAPPluginReturnPromise)
    ]

    static let system = "system"
    static let calls = "calls"
    static let always = "always"

    private static let modeKey = "net.hasht.app.screenAwakeMode"

    static var mode: String {
        get {
            let stored = UserDefaults.standard.string(forKey: modeKey)
            return stored == calls || stored == always ? stored! : system
        }
        set { UserDefaults.standard.set(newValue, forKey: modeKey) }
    }

    // Main thread only.
    private var inCall = false
    private var videoInCall = false

    override public func load() {
        DispatchQueue.main.async { [weak self] in self?.apply() }
    }

    @objc func getMode(_ call: CAPPluginCall) {
        call.resolve(["mode": Self.mode])
    }

    @objc func setMode(_ call: CAPPluginCall) {
        guard let mode = call.getString("mode"), [Self.system, Self.calls, Self.always].contains(mode) else {
            call.reject("mode must be \"system\", \"calls\" or \"always\"")
            return
        }
        Self.mode = mode
        DispatchQueue.main.async { [weak self] in
            self?.apply()
            call.resolve()
        }
    }

    /// `call`: the page is in a call. `video`: that call's video is on screen.
    @objc func setActivity(_ call: CAPPluginCall) {
        let inCall = call.getBool("call") ?? false
        let video = inCall && (call.getBool("video") ?? false)
        DispatchQueue.main.async { [weak self] in
            self?.inCall = inCall
            self?.videoInCall = video
            self?.apply()
            call.resolve()
        }
    }

    /// A new document replaced the page. Main thread.
    func pageCommitted() {
        inCall = false
        videoInCall = false
        apply()
    }

    private func apply() {
        let awake: Bool
        switch Self.mode {
        case Self.always: awake = true
        case Self.calls: awake = inCall
        default: awake = videoInCall
        }
        // Only takes effect while the app is in front; iOS ignores it otherwise.
        if UIApplication.shared.isIdleTimerDisabled != awake {
            UIApplication.shared.isIdleTimerDisabled = awake
        }
    }
}
