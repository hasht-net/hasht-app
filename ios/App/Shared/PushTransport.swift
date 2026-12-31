import Foundation

enum PushTransport {
    private static let imageExtensions = ["image/jpeg": "jpg", "image/png": "png", "image/gif": "gif"]

    private final class NoRedirect: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static let session = URLSession(configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)

    static func load(_ request: URLRequest, limit: Int,
                     validate: (HTTPURLResponse) -> Bool = { _ in true }) async throws -> (Data, HTTPURLResponse) {
        let (bytes, response) = try await session.bytes(for: request)
        defer { bytes.task.cancel() }
        guard let http = response as? HTTPURLResponse, validate(http) else { throw URLError(.badServerResponse) }
        guard http.expectedContentLength <= Int64(limit) else { throw URLError(.dataLengthExceedsMaximum) }
        return (try await collect(bytes, limit: limit), http)
    }

    static func collect<S: AsyncSequence>(_ bytes: S, limit: Int) async throws -> Data where S.Element == UInt8 {
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw URLError(.dataLengthExceedsMaximum) }
            data.append(byte)
        }
        return data
    }

    static func imageExtension(_ response: HTTPURLResponse) -> String? {
        guard (200..<300).contains(response.statusCode),
              let contentType = response.value(forHTTPHeaderField: "Content-Type")
        else { return nil }
        let type = contentType.components(separatedBy: ";")[0].trimmingCharacters(in: .whitespaces).lowercased()
        return imageExtensions[type]
    }
}

enum PushDeleteBacklog {
    static let capacity = 64
    static let lifetime: TimeInterval = 7 * 24 * 60 * 60

    static func bounded(_ entries: [String: TimeInterval], now: TimeInterval) -> [String: TimeInterval] {
        Dictionary(uniqueKeysWithValues: entries.filter { $0.value > now - lifetime }
            .sorted { $0.value > $1.value }.prefix(capacity).map { ($0.key, $0.value) })
    }
}
