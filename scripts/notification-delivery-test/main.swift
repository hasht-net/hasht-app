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
