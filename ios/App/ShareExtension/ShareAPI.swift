import Foundation

struct ShareDestination {
    let id: String
    let name: String
    let detail: String
    let kind: Kind
    let subtitle: String
    let avatarPath: String?

    enum Kind { case directMessage, channel }

    init(id: String, name: String, detail: String, kind: Kind = .channel, subtitle: String = "", avatarPath: String? = nil) {
        self.id = id
        self.name = name
        self.detail = detail
        self.kind = kind
        self.subtitle = subtitle
        self.avatarPath = avatarPath
    }
}

/// Refuse redirects so bearer credentials cannot leave the chosen instance.
final class ShareAPI: NSObject, URLSessionTaskDelegate {
    let auth: ShareSession
    private let configuration: URLSessionConfiguration
    private lazy var session: URLSession = {
        let config = configuration
        config.timeoutIntervalForRequest = 60
        // The idle timeout above catches stalls; this must outlast a 1 GB share on a slow uplink.
        config.timeoutIntervalForResource = 3600
        return URLSession(configuration: config, delegate: self, delegateQueue: nil)
    }()

    init(auth: ShareSession, configuration: URLSessionConfiguration = .ephemeral) {
        self.auth = auth
        self.configuration = configuration
    }
    func cancel() { session.invalidateAndCancel() }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    private func request(_ path: String, method: String = "GET") throws -> URLRequest {
        guard let base = ShareSession.httpsURL(auth.origin) else {
            throw ShareError.message("Sharing requires an HTTPS instance. Open Hasht and reconnect.")
        }
        guard let url = URL(string: "/api" + path, relativeTo: base) else {
            throw ShareError.message("Invalid instance address. Open Hasht and reconnect.")
        }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("Bearer " + auth.token, forHTTPHeaderField: "Authorization")
        request.setValue("app", forHTTPHeaderField: "X-Client-Kind")
        return request
    }

    private func decode(_ data: Data, _ response: URLResponse) throws -> Any {
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        let json = try? JSONSerialization.jsonObject(with: data)
        guard (200..<300).contains(status) else {
            if status == 401 { throw ShareError.message("Your session expired. Open Hasht and sign in again.") }
            let message = (json as? [String: Any])?["error"] as? String ?? "The instance returned HTTP \(status)."
            if (400..<500).contains(status), ![408, 409, 425, 429].contains(status) { throw ShareError.rejected(message) }
            throw ShareError.message(message)
        }
        return json ?? [:]
    }

    func get(_ path: String) async throws -> Any {
        let (data, response) = try await session.data(for: request(path))
        return try decode(data, response)
    }

    func avatarData(_ path: String) async throws -> Data {
        let (data, response) = try await session.data(for: request(path))
        guard let response = response as? HTTPURLResponse, response.statusCode == 200,
              response.mimeType?.hasPrefix("image/") == true else {
            throw ShareError.message("Avatar unavailable.")
        }
        return data
    }

    func destinations() async throws -> [ShareDestination] {
        let channels = try await get("/me/channels") as? [[String: Any]] ?? []
        let servers = try await get("/servers") as? [[String: Any]] ?? []
        let dms = try await get("/dms") as? [[String: Any]] ?? []
        let writable = Set(channels.filter { $0["can_send_messages"] as? Bool == true }.compactMap { $0["id"] as? String })
        var result: [ShareDestination] = []
        for dm in dms {
            guard let id = dm["channel_id"] as? String, writable.contains(id) else { continue }
            let peer = dm["peer"] as? [String: Any]
            if peer?["can_message"] as? Bool == false { continue }
            let members = dm["members"] as? [[String: Any]] ?? []
            let names = members.map { $0["display_name"] as? String ?? $0["username"] as? String ?? "Unknown" }
            let name = dm["name"] as? String ?? peer?["display_name"] as? String ?? peer?["username"] as? String ?? names.joined(separator: ", ")
            let subtitle = dm["is_group"] as? Bool == true ? "Group conversation" : peer?["username"] as? String ?? "Direct message"
            var avatarPath: String?
            if dm["is_group"] as? Bool != true, let peerID = peer?["id"] as? String,
               let version = peer?["avatar_updated_at"] as? String {
                let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._~"))
                if let user = peerID.addingPercentEncoding(withAllowedCharacters: allowed),
                   let version = version.addingPercentEncoding(withAllowedCharacters: allowed) {
                    avatarPath = "/avatars/\(user)?v=\(version)"
                }
            }
            result.append(ShareDestination(id: id, name: name, detail: "Direct messages", kind: .directMessage, subtitle: subtitle, avatarPath: avatarPath))
        }
        for channel in channels {
            guard let id = channel["id"] as? String, writable.contains(id), channel["is_dm"] as? Bool != true,
                  channel["channel_type"] as? String == "text", let name = channel["name"] as? String else { continue }
            let server = servers.first { $0["id"] as? String == channel["server_id"] as? String }
            result.append(ShareDestination(id: id, name: "#" + name, detail: server?["name"] as? String ?? "Channels", subtitle: channel["topic"] as? String ?? "Text channel"))
        }
        return result
    }

    func upload(_ file: ShareFile, channel: String) async throws -> String {
        let boundary = UUID().uuidString
        let body = MultipartBody(
            head: Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\(file.name)\"\r\nContent-Type: \(file.type)\r\n\r\n".utf8),
            file: file.url,
            tail: Data("\r\n--\(boundary)--\r\n".utf8))
        defer { body.close() }
        var req = try request("/channels/\(channel)/attachments", method: "POST")
        req.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        req.setValue(String(try body.length()), forHTTPHeaderField: "Content-Length")
        req.httpBodyStream = try body.stream()
        let (data, response) = try await session.data(for: req, delegate: body)
        guard let json = try decode(data, response) as? [String: Any], let id = json["id"] as? String else {
            throw ShareError.message("The instance returned an invalid attachment.")
        }
        return id
    }

    func send(channel: String, text: String, attachments: [String], clientID: String) async throws {
        var req = try request("/channels/\(channel)/messages", method: "POST")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try JSONSerialization.data(withJSONObject: ["body": text, "attachment_ids": attachments, "client_id": clientID], options: .sortedKeys)
        let (data, response) = try await session.data(for: req)
        _ = try decode(data, response)
    }
}

/// Streams the multipart framing around the file, so a large share isn't on disk twice.
private final class MultipartBody: NSObject, URLSessionTaskDelegate {
    private let head: Data
    private let file: URL
    private let tail: Data
    private let lock = NSLock()
    private var streams: [InputStream] = []

    init(head: Data, file: URL, tail: Data) {
        self.head = head
        self.file = file
        self.tail = tail
    }

    func length() throws -> UInt64 {
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        return try UInt64(head.count) + handle.seekToEnd() + UInt64(tail.count)
    }

    func stream() throws -> InputStream {
        let handle = try FileHandle(forReadingFrom: file)
        var input: InputStream?
        var output: OutputStream?
        Stream.getBoundStreams(withBufferSize: 64 * 1024, inputStream: &input, outputStream: &output)
        guard let input, let output else { throw ShareError.message("Couldn't read the shared file.") }
        lock.lock()
        streams.append(input)
        lock.unlock()
        // Writes block until URLSession reads, so they need a thread of their own.
        Thread.detachNewThread { [head, tail] in Self.pump(head, handle, tail, into: output) }
        return input
    }

    private static func pump(_ head: Data, _ file: FileHandle, _ tail: Data, into output: OutputStream) {
        output.open()
        defer { output.close(); try? file.close() }
        func write(_ data: Data) -> Bool {
            data.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
                var sent = 0
                while sent < bytes.count {
                    let count = output.write(bytes.bindMemory(to: UInt8.self).baseAddress! + sent, maxLength: bytes.count - sent)
                    if count <= 0 { return false }
                    sent += count
                }
                return true
            }
        }
        guard write(head) else { return }
        var more = true
        while more {
            // Drain per chunk: extensions have a small memory limit.
            more = autoreleasepool {
                guard let chunk = try? file.read(upToCount: 64 * 1024), !chunk.isEmpty else { return false }
                return write(chunk)
            }
        }
        _ = write(tail)
    }

    /// A writer stays blocked if its reader was never opened, as when a connection fails.
    func close() {
        lock.lock()
        defer { lock.unlock() }
        for stream in streams {
            stream.open()
            stream.close()
        }
        streams = []
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, needNewBodyStream completionHandler: @escaping (InputStream?) -> Void) {
        completionHandler(try? stream())
    }
}
