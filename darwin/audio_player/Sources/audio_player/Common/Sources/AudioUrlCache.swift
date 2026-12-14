import CryptoKit
import Foundation

/// Disk cache for remote audio in `Caches/audio_player_url_cache/`: one file per URL (SHA-256 of the URL plus its
/// extension). A file older than the caller's max age is downloaded again and replaces the old one. Downloads are
/// shared per URL and report back on the main thread; the cache is used from the main thread only.
final class AudioUrlCache {
    static let shared = AudioUrlCache()

    private let session = URLSession(configuration: .default)
    private var pending: [String: [(URL?, Error?) -> Void]] = [:]

    private var directory: URL {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("audio_player_url_cache", isDirectory: true)
    }

    /// The cached file for `url` when it exists and is younger than `maxAgeMs`, otherwise `nil`.
    func freshFile(_ url: String, maxAgeMs: Int64) -> URL? {
        let file = fileURL(for: url)
        guard let attributes = try? FileManager.default.attributesOfItem(atPath: file.path),
              let modified = attributes[.modificationDate] as? Date,
              (attributes[.size] as? NSNumber)?.int64Value ?? 0 > 0 else {
            return nil
        }
        return Date().timeIntervalSince(modified) * 1000 < Double(maxAgeMs) ? file : nil
    }

    /// The URI a cached progressive source should play: the fresh cached file, or else `url` itself while the file is
    /// downloaded in the background for the next load. Non-http(s) URIs are returned unchanged.
    func resolve(_ url: String, headers: [String: String]?, maxAgeMs: Int64) -> String {
        guard url.hasPrefix("http://") || url.hasPrefix("https://") else { return url }
        if let file = freshFile(url, maxAgeMs: maxAgeMs) {
            return file.absoluteString
        }
        download(url, headers: headers, maxAgeMs: maxAgeMs) { _, error in
            if let error { NSLog("AudioUrlCache: background cache of %@ failed: %@", url, error.localizedDescription) }
        }
        return url
    }

    /// Makes sure a fresh copy of `url` is cached; `done` runs on the main thread with the file or the error.
    func download(
        _ url: String,
        headers: [String: String]?,
        maxAgeMs: Int64,
        done: @escaping (URL?, Error?) -> Void
    ) {
        if let file = freshFile(url, maxAgeMs: maxAgeMs) {
            done(file, nil)
            return
        }
        if pending[url] != nil {
            pending[url]?.append(done)
            return
        }
        guard let remote = URL(string: url) else {
            done(nil, URLError(.badURL))
            return
        }
        pending[url] = [done]
        var request = URLRequest(url: remote, timeoutInterval: 30)
        headers?.forEach { request.setValue($0.value, forHTTPHeaderField: $0.key) }
        let target = fileURL(for: url)
        let directory = self.directory
        session.downloadTask(with: request) { location, response, error in
            var file: URL?
            var failure = error
            if failure == nil, let location {
                let status = (response as? HTTPURLResponse)?.statusCode ?? 200
                if (200..<300).contains(status) {
                    do {
                        // The temporary file is deleted when this handler returns, so move it now.
                        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                        if FileManager.default.fileExists(atPath: target.path) {
                            _ = try FileManager.default.replaceItemAt(target, withItemAt: location)
                        } else {
                            try FileManager.default.moveItem(at: location, to: target)
                        }
                        try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: target.path)
                        file = target
                    } catch {
                        failure = error
                    }
                } else {
                    failure = NSError(
                        domain: "AudioUrlCache",
                        code: status,
                        userInfo: [NSLocalizedDescriptionKey: "Audio download failed with HTTP \(status)"]
                    )
                }
            }
            DispatchQueue.main.async {
                let callbacks = self.pending.removeValue(forKey: url) ?? []
                callbacks.forEach { $0(file, failure ?? (file == nil ? URLError(.unknown) : nil)) }
            }
        }.resume()
    }

    /// Runs the plugin-level `cacheAudio` / `clearAudioCache` calls; `result` gets the reply on the main thread.
    func handle(_ method: String, _ request: [String: Any], _ result: @escaping NativeResult) {
        guard method == "cacheAudio" else {
            clear()
            result([String: Any]())
            return
        }
        guard let uri = request["uri"] as? String, let maxAge = (request["maxAgeMs"] as? NSNumber)?.int64Value else {
            result(NativeError(code: "invalid_argument", message: "Missing uri or maxAgeMs", details: nil))
            return
        }
        let headers = (request["headers"] as? [String: Any])?.compactMapValues { $0 as? String }
        download(uri, headers: headers, maxAgeMs: maxAge) { file, error in
            if let file {
                result(["path": file.path])
            } else {
                result(NativeError(code: "error", message: error?.localizedDescription ?? "Audio download failed", details: nil))
            }
        }
    }

    /// Deletes every cached file.
    func clear() {
        try? FileManager.default.removeItem(at: directory)
    }

    private func fileURL(for url: String) -> URL {
        let name = SHA256.hash(data: Data(url.utf8)).map { String(format: "%02x", $0) }.joined()
        let ext = (URL(string: url)?.pathExtension ?? "").lowercased()
        let valid = (1...5).contains(ext.count) && ext.allSatisfy { $0.isLetter || $0.isNumber }
        return directory.appendingPathComponent(valid ? "\(name).\(ext)" : name)
    }
}
