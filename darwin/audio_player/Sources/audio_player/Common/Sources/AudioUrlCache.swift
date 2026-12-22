import Foundation

/// Disk cache for remote audio in `Caches/audio_player_url_cache/`: one file per URL and request headers. A file older
/// than the caller's max age is downloaded again and replaces the old one. Downloads are shared per file; the cache,
/// its session delegate included, runs on the main thread only.
final class AudioUrlCache: NSObject, URLSessionDownloadDelegate {
    typealias Completion = (URL?, Error?) -> Void

    static let shared = AudioUrlCache(
        directory: FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("audio_player_url_cache", isDirectory: true)
    )

    private final class Download {
        let key: String
        var callbacks: [Completion]
        var file: URL?
        var failure: Error?

        init(key: String, done: @escaping Completion) {
            self.key = key
            callbacks = [done]
        }
    }

    private let store: AudioCacheStore
    private let maxFileBytes: Int64
    private var tasks: [String: URLSessionDownloadTask] = [:]
    private var downloads: [Int: Download] = [:]
    private lazy var session = URLSession(configuration: .default, delegate: self, delegateQueue: .main)

    init(directory: URL, maxFileBytes: Int64 = 200 * 1024 * 1024, maxTotalBytes: Int64 = 500 * 1024 * 1024) {
        store = AudioCacheStore(directory: directory, maxTotalBytes: maxTotalBytes)
        self.maxFileBytes = maxFileBytes
    }

    /// The URI a cached progressive source should play: the fresh cached file, or else `url` itself while the file is
    /// downloaded in the background for the next load. Non-http(s) URIs are returned unchanged.
    func resolve(_ url: String, headers: [String: String]?, maxAgeMs: Int64) -> String {
        guard Self.isHttp(url) else { return url }
        if let file = store.freshFile(AudioCacheStore.key(url, headers: headers), maxAgeMs: maxAgeMs) {
            return file.absoluteString
        }
        download(url, headers: headers, maxAgeMs: maxAgeMs) { _, error in
            guard let error else { return }
            // Never log the URL or a system error's text: they can carry signatures and tokens.
            let reason = (error as? AudioCacheError)?.localizedDescription
                ?? "\((error as NSError).domain) \((error as NSError).code)"
            NSLog("AudioUrlCache: background cache failed: %@", reason)
        }
        return url
    }

    /// Keeps the cached file at `uri`, if `resolve` returned one, for as long as `source` is alive.
    func markInUse(_ uri: String, by source: AnyObject) {
        if let file = URL(string: uri), file.isFileURL { store.markInUse(file, by: source) }
    }

    /// Makes sure a fresh copy of `url` is cached; `done` runs on the main thread with the file or the error.
    func download(_ url: String, headers: [String: String]?, maxAgeMs: Int64, done: @escaping Completion) {
        let key = AudioCacheStore.key(url, headers: headers)
        if let file = store.freshFile(key, maxAgeMs: maxAgeMs) {
            done(file, nil)
            return
        }
        if let task = tasks[key], let running = downloads[task.taskIdentifier] {
            running.callbacks.append(done)
            return
        }
        guard Self.isHttp(url), let remote = URL(string: url) else {
            done(nil, AudioCacheError.badUrl)
            return
        }
        var request = URLRequest(url: remote, timeoutInterval: 30)
        headers?.forEach { request.setValue($0.value, forHTTPHeaderField: $0.key) }
        let task = session.downloadTask(with: request)
        tasks[key] = task
        downloads[task.taskIdentifier] = Download(key: key, done: done)
        task.resume()
    }

    /// Runs the plugin-level `cacheAudio` / `clearAudioCache` calls; `result` gets the reply on the main thread.
    func handle(_ method: String, _ request: [String: Any], _ result: @escaping NativeResult) {
        guard method == "cacheAudio" else {
            do {
                try clear()
                result([String: Any]())
            } catch {
                result(NativeError(code: "error", message: "Could not delete the audio cache", details: nil))
            }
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

    /// Cancels the running downloads, which then report an error, and deletes every cached file.
    func clear() throws {
        let cancelled = downloads.values.flatMap { $0.callbacks }
        tasks.values.forEach { $0.cancel() }
        tasks.removeAll()
        downloads.removeAll()
        defer { cancelled.forEach { $0(nil, AudioCacheError.cancelled) } }
        try store.clear()
    }

    // MARK: URLSessionDownloadDelegate. A download that `clear` removed is ignored.

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        guard let download = downloads[downloadTask.taskIdentifier], download.failure == nil else { return }
        do {
            try check(downloadTask.response, bytes: max(totalBytesWritten, totalBytesExpectedToWrite))
            // On the first bytes only: this lists the cache directory.
            if bytesWritten == totalBytesWritten, totalBytesExpectedToWrite > 0,
               !store.hasRoom(totalBytesExpectedToWrite, key: download.key) {
                throw AudioCacheError.full
            }
        } catch {
            download.failure = error
            downloadTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard let download = downloads[downloadTask.taskIdentifier], download.failure == nil else { return }
        do {
            try check(downloadTask.response, bytes: downloadTask.countOfBytesReceived)
            // The temporary file is deleted when this method returns, so the store moves it now.
            download.file = try store.commit(
                location,
                key: download.key,
                url: downloadTask.originalRequest?.url,
                mimeType: downloadTask.response?.mimeType
            )
        } catch {
            download.failure = error
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let download = downloads.removeValue(forKey: task.taskIdentifier) else { return }
        tasks[download.key] = nil
        let failure = download.failure ?? error ?? (download.file == nil ? URLError(.unknown) : nil)
        download.callbacks.forEach { $0(download.file, failure) }
    }

    private func check(_ response: URLResponse?, bytes: Int64) throws {
        guard let response = response as? HTTPURLResponse else { return }
        guard (200..<300).contains(response.statusCode) else { throw AudioCacheError.http(response.statusCode) }
        // Error and login pages, and HLS/DASH manifests, whose segments would not be cached.
        let type = response.mimeType?.lowercased() ?? ""
        if ["html", "json", "xml", "mpegurl"].contains(where: type.contains) { throw AudioCacheError.notAudio }
        if bytes > maxFileBytes { throw AudioCacheError.tooLarge }
        // Icecast and Shoutcast radio never ends.
        let isRadio = response.allHeaderFields.keys.contains { ($0 as? String)?.lowercased().hasPrefix("icy-") == true }
        if isRadio, response.expectedContentLength < 0 { throw AudioCacheError.liveStream }
    }

    private static func isHttp(_ url: String) -> Bool {
        url.hasPrefix("http://") || url.hasPrefix("https://")
    }
}
