import Foundation

// Deadline, media completion and OS expiry can race on different threads.
for _ in 0..<500 {
    let lock = NSLock()
    var results: [(String, String)] = []
    var cancellations = 0
    let delivery = NotificationDelivery(content: "preview") { content, reason in
        lock.lock()
        results.append((content, reason))
        lock.unlock()
    }
    delivery.onFinish {
        lock.lock()
        cancellations += 1
        lock.unlock()
    }
    DispatchQueue.concurrentPerform(iterations: 3) { index in
        if index == 0 {
            delivery.finish("image") { $0 = "preview+image" }
        } else {
            delivery.finish(index == 1 ? "deadline" : "expiry")
        }
    }
    precondition(results.count == 1)
    precondition(results[0].0 == (results[0].1 == "image" ? "preview+image" : "preview"))
    precondition(cancellations == 1)
    precondition(!delivery.pending)
}

// Late callbacks must not mutate the reference already handed to the OS.
final class Content { var text = "preview" }
var delivered: Content?
let delivery = NotificationDelivery(content: Content()) { content, _ in delivered = content }
delivery.finish("deadline")
delivery.update { $0.text = "late decryption" }
delivery.finish("image") { $0.text = "late image" }
precondition(delivered?.text == "preview")
var cancelledLateTask = false
delivery.onFinish { cancelledLateTask = true }
precondition(cancelledLateTask)

// Cancellation and delivery callbacks can reenter without deadlocking.
var reentrant: NotificationDelivery<String>!
reentrant = NotificationDelivery(content: "preview") { _, _ in reentrant.finish("again") }
reentrant.onFinish { reentrant.update { $0 = "cancelled" } }
reentrant.finish("expiry")
print("notification delivery: all passed")

func bytes(_ count: Int) -> AsyncStream<UInt8> {
    AsyncStream { stream in
        for _ in 0..<count { stream.yield(1) }
        stream.finish()
    }
}
let relayLimit = 16 * 1024
let empty = try await PushTransport.collect(bytes(0), limit: relayLimit)
let full = try await PushTransport.collect(bytes(relayLimit), limit: relayLimit)
precondition(empty.isEmpty)
precondition(full.count == relayLimit)
do {
    _ = try await PushTransport.collect(bytes(relayLimit + 1), limit: relayLimit)
    preconditionFailure("oversized response accepted")
} catch let error as URLError {
    precondition(error.code == .dataLengthExceedsMaximum)
}

func imageExtension(_ status: Int, _ headers: [String: String]) -> String? {
    let url = URL(string: "https://example.test/image")!
    return PushTransport.imageExtension(HTTPURLResponse(url: url, statusCode: status, httpVersion: nil, headerFields: headers)!)
}
precondition(imageExtension(201, ["Content-Type": "IMAGE/PNG; x=y"]) == "png")
precondition(imageExtension(302, ["Content-Type": "image/png"]) == nil)
precondition(imageExtension(200, ["Content-Type": "text/html"]) == nil)
precondition(imageExtension(200, [:]) == nil)

let now: TimeInterval = 10 * 24 * 60 * 60
let expired = ["expired": now - PushDeleteBacklog.lifetime]
precondition(PushDeleteBacklog.bounded(expired, now: now).isEmpty)
let candidates = Dictionary(uniqueKeysWithValues: (0..<70).map { ("delete-\($0)", now - Double(70 - $0)) })
let pending = PushDeleteBacklog.bounded(candidates, now: now)
precondition(pending.count == 64)
precondition(pending["delete-5"] == nil && pending["delete-6"] != nil)
print("push transport bounds: all passed")
