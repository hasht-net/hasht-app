import Foundation

/// Expiry runs on a different thread from attachment completion. Once handed
/// to the OS, content must never be mutated or delivered a second time.
final class NotificationDelivery<Content> {
    private let lock = NSLock()
    private var content: Content
    private var handler: ((Content, String) -> Void)?
    private var cancellations: [() -> Void] = []

    init(content: Content, handler: @escaping (Content, String) -> Void) {
        self.content = content
        self.handler = handler
    }

    var pending: Bool {
        lock.lock()
        defer { lock.unlock() }
        return handler != nil
    }

    func update(_ change: (inout Content) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        if handler != nil { change(&content) }
    }

    func onFinish(_ cancel: @escaping () -> Void) {
        lock.lock()
        if handler != nil {
            cancellations.append(cancel)
            lock.unlock()
        } else {
            lock.unlock()
            cancel()
        }
    }

    func finish(_ reason: String, updating change: (inout Content) -> Void = { _ in }) {
        lock.lock()
        guard let handler else { lock.unlock(); return }
        self.handler = nil
        change(&content)
        let result = content
        let cancellations = self.cancellations
        self.cancellations = []
        lock.unlock()
        cancellations.forEach { $0() }
        handler(result, reason)
    }
}
