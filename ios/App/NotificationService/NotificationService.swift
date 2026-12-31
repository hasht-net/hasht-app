import UserNotifications
import Security
import os

/// Decrypts each alert push and replaces the relay's placeholder text.
///
/// The relay sends `mutable-content` alerts carrying only ciphertext (`enc`);
/// Apple, Google and the relay never see the message. If anything here fails
/// or runs out of time, the placeholder ("Hasht — New message") is shown.
/// A message's image comes straight from the instance, by signed URL.
class NotificationService: UNNotificationServiceExtension {
    private let stateLock = NSLock()
    private var delivery: NotificationDelivery<UNMutableNotificationContent>?
    private static let logger = Logger(subsystem: "net.hasht.app", category: "NotificationDelivery")
    private static let work = DispatchQueue(label: "net.hasht.app.notification-work")

    override func didReceive(
        _ request: UNNotificationRequest,
        withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void
    ) {
        guard let content = request.content.mutableCopy() as? UNMutableNotificationContent else {
            contentHandler(request.content)
            return
        }
        // A hash correlates extension attempts without logging account IDs,
        // ciphertext, message text, tokens, or signed attachment URLs.
        let trace = request.identifier
        let started = ProcessInfo.processInfo.systemUptime
        let delivery = NotificationDelivery(content: content) { content, reason in
            let elapsed = Int((ProcessInfo.processInfo.systemUptime - started) * 1000)
            Self.logger.info("push \(trace, privacy: .private(mask: .hash)) finished \(reason, privacy: .public) in \(elapsed)ms")
            if let account = content.userInfo["accountKey"] as? String,
               (try? PushKeychain.blockedAccounts().contains(account)) != false {
                contentHandler(request.content)
            } else {
                contentHandler(content)
            }
        }
        stateLock.lock()
        self.delivery = delivery
        stateLock.unlock()
        Self.logger.info("push \(trace, privacy: .private(mask: .hash)) started")
        let enc = content.userInfo["enc"] as? String
        Self.work.async { self.decrypt(enc, delivery: delivery, trace: trace, attempt: 0) }
    }

    private func decrypt(_ enc: String?, delivery: NotificationDelivery<UNMutableNotificationContent>, trace: String, attempt: Int) {
        guard delivery.pending else { return }
        guard let enc else { return delivery.finish("missing-ciphertext") }
        let registrations: [PushRegistration]
        do {
            registrations = try PushKeychain.loadForDelivery()
        } catch {
            let status = (error as NSError).code
            Self.logger.notice("push \(trace, privacy: .private(mask: .hash)) keychain status \(status), attempt \(attempt)")
            // Never wait for an unlock indefinitely. Only transient access
            // failures get two retries, within half a second.
            if (error as NSError).domain == NSOSStatusErrorDomain,
               (status == Int(errSecInteractionNotAllowed) || status == Int(errSecNotAvailable)), attempt < 2 {
                let retry = DispatchWorkItem { self.decrypt(enc, delivery: delivery, trace: trace, attempt: attempt + 1) }
                delivery.onFinish { retry.cancel() }
                Self.work.asyncAfter(deadline: .now() + 0.25, execute: retry)
                return
            }
            return delivery.finish("keychain-unavailable")
        }
        guard let message = PushMessage.open(enc: enc, registrations: registrations) else {
            return delivery.finish(registrations.isEmpty ? "missing-keys" : "decrypt-failed")
        }
        Self.logger.info("push \(trace, privacy: .private(mask: .hash)) decrypted")
        // Disk access stays outside the delivery lock so OS expiry can always
        // hand off the best available text promptly.
        delivery.update { content in
            if let title = message.title { content.title = title }
            if let body = message.body { content.body = body }
            content.userInfo = message.userInfo
            if let tag = message.tag { content.threadIdentifier = message.key + " " + (tag.components(separatedBy: "/message:").first ?? tag) }
            if message.kind == "catch_up" || message.kind == "update" {
                content.sound = nil
                if #available(iOSApplicationExtension 15.0, *) { content.interruptionLevel = .passive }
            }
        }
        let covered = (try? PushReadState.shared?.suppresses(account: message.key, tag: message.tag,
            ids: message.ids, created: message.created)) ?? false
        delivery.update { content in
            if covered {
                content.sound = nil
                if #available(iOSApplicationExtension 15.0, *) { content.interruptionLevel = .passive }
            }
        }
        guard delivery.pending else { return }
        // Without Apple's filtering entitlement an NSE cannot discard its own
        // alert. Persisted reads still suppress foreground alerts and make a
        // delayed covered background alert quiet; the next repair removes it.
        let center = UNUserNotificationCenter.current()
        // iOS may suspend the extension once it delivers, so wait (briefly) for this.
        let cleanup = DispatchGroup()
        cleanup.enter()
        center.getDeliveredNotifications { delivered in
            let snapshot = try? PushReadState.shared?.snapshot(account: message.key)
            let ids = delivered.filter { note in
                let info = note.request.content.userInfo
                guard (info["accountKey"] as? String ?? info["origin"] as? String) == message.key else { return false }
                return snapshot?.suppresses(tag: info["tag"] as? String,
                    ids: info["ids"] as? [String] ?? [], created: info["created"] as? Double) ?? false
            }.map { $0.request.identifier }
            guard !ids.isEmpty else { return cleanup.leave() }
            center.removeDeliveredNotifications(withIdentifiers: ids)
            // Removal is asynchronous; a later query answers once it was received.
            center.getDeliveredNotifications { _ in cleanup.leave() }
        }
        guard let url = message.imageURL else {
            let bound = DispatchWorkItem { delivery.finish("text") }
            delivery.onFinish { bound.cancel() }
            DispatchQueue.global().asyncAfter(deadline: .now() + 0.5, execute: bound)
            cleanup.notify(queue: .global()) { delivery.finish("text") }
            return
        }
        // Optional media must not hold readable text for the OS's ~30s budget.
        let deadline = DispatchWorkItem { delivery.finish("image-deadline") }
        delivery.onFinish { deadline.cancel() }
        DispatchQueue.global().asyncAfter(deadline: .now() + 2, execute: deadline)
        let task = Task {
            let attachment = await Self.attachment(from: url)
            // Attach now, so the deadline keeps the image if cleanup is slow.
            delivery.update { content in
                if let attachment { content.attachments = [attachment] }
            }
            cleanup.notify(queue: .global()) { delivery.finish(attachment == nil ? "image-failed" : "image") }
        }
        delivery.onFinish { task.cancel() }
    }

    override func serviceExtensionTimeWillExpire() {
        stateLock.lock()
        let delivery = self.delivery
        stateLock.unlock()
        delivery?.finish("os-expiry")
    }

    /// The URL is signed, so the download needs no session.
    private static func attachment(from url: URL) async -> UNNotificationAttachment? {
        var request = URLRequest(url: url)
        request.timeoutInterval = 2
        guard let (data, response) = try? await PushTransport.load(request, limit: 5 * 1024 * 1024, validate: {
            PushTransport.imageExtension($0) != nil
        }), !Task.isCancelled, let ext = PushTransport.imageExtension(response) else { return nil }
        // The attachment API infers the type from the file extension.
        let file = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString).appendingPathExtension(ext)
        do {
            try data.write(to: file)
            return try UNNotificationAttachment(identifier: "image", url: file)
        } catch {
            try? FileManager.default.removeItem(at: file)
            return nil
        }
    }
}
