import AVFoundation
import Capacitor
import UIKit
import WebKit

/// Brings a call's microphone and camera back after iOS takes them away.
///
/// A phone call, Siri or an alarm interrupts the audio session, and WebKit
/// mutes the page's capture rather than stopping it. Nothing unmutes it
/// afterwards, so the call carries on with the user silent and the page none
/// the wiser. WebKit only ever reports `.muted` for capture it paused itself,
/// since the page can't set that state, so restoring it never overrides the
/// user's own mute.
///
/// Works without the page: it acts only on capture that is already muted.
/// The events are so the page can resync its controls when it does listen.
@objc(CallCapturePlugin)
public class CallCapturePlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "CallCapturePlugin"
    public let jsName = "CallCapture"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "state", returnType: CAPPluginReturnPromise)
    ]

    /// Coming back to the app mid phone call must not try to take the mic.
    /// Not every interruption reaches this process (WebKit's capture runs in
    /// its own), which is why foregrounding also restores.
    private var interrupted = false
    private var pendingRestore: DispatchWorkItem?

    override public func load() {
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(interruption(_:)),
                           name: AVAudioSession.interruptionNotification, object: nil)
        center.addObserver(self, selector: #selector(becameActive),
                           name: UIApplication.didBecomeActiveNotification, object: nil)
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
    }

    @objc func state(_ call: CAPPluginCall) {
        DispatchQueue.main.async { [weak self] in
            call.resolve(self?.captureState() ?? [:])
        }
    }

    @objc private func interruption(_ note: Notification) {
        guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            switch type {
            case .began:
                self.interrupted = true
                self.pendingRestore?.cancel()
                self.notifyListeners("captureInterrupted", data: self.captureState())
            case .ended:
                // `shouldResume` is advice for playback; a call resumes regardless.
                self.interrupted = false
                self.scheduleRestore()
            @unknown default:
                break
            }
        }
    }

    @objc private func becameActive() {
        // A foregrounding during a phone call is followed by `.ended` later.
        guard !interrupted else { return }
        scheduleRestore()
    }

    /// WebKit settles its own capture state just after these notifications;
    /// checking at once would race it.
    private func scheduleRestore() {
        pendingRestore?.cancel()
        let work = DispatchWorkItem { [weak self] in self?.restore() }
        pendingRestore = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5, execute: work)
    }

    private func restore() {
        guard let webView = bridge?.webView else { return }
        let mic = webView.microphoneCaptureState == .muted
        // The camera is muted in the background as a rule, and WebKit usually
        // resumes it itself; after an interruption it may not.
        let camera = webView.cameraCaptureState == .muted
        guard mic || camera else { return }
        let group = DispatchGroup()
        if mic {
            group.enter()
            webView.setMicrophoneCaptureState(.active) { group.leave() }
        }
        if camera {
            group.enter()
            webView.setCameraCaptureState(.active) { group.leave() }
        }
        group.notify(queue: .main) { [weak self] in
            guard let self = self else { return }
            // Still muted means the system refused, e.g. another app holds the mic.
            self.notifyListeners("captureResumed", data: self.captureState())
        }
    }

    func stopCapture(then load: @escaping () -> Void) {
        pendingRestore?.cancel()
        guard let webView = bridge?.webView else { load(); return }
        let group = DispatchGroup()
        if webView.microphoneCaptureState != .none {
            group.enter()
            webView.setMicrophoneCaptureState(.none) { group.leave() }
        }
        if webView.cameraCaptureState != .none {
            group.enter()
            webView.setCameraCaptureState(.none) { group.leave() }
        }
        if group.wait(timeout: .now()) == .success { load() }
        else { group.notify(queue: .main, execute: load) }
    }

    private func captureState() -> [String: Any] {
        guard let webView = bridge?.webView else { return [:] }
        return [
            "microphone": Self.name(webView.microphoneCaptureState),
            "camera": Self.name(webView.cameraCaptureState)
        ]
    }

    private static func name(_ state: WKMediaCaptureState) -> String {
        switch state {
        case .active: return "active"
        case .muted: return "muted"
        case .none: return "none"
        @unknown default: return "none"
        }
    }
}
