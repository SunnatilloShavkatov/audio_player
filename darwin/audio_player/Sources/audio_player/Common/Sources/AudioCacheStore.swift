import CryptoKit
import Foundation
import UniformTypeIdentifiers

/// The files of the audio cache in `directory`, kept under `maxTotalBytes`. A file is never evicted while a source that
/// plays it (`markInUse`) is alive: the player may open it again at any time. Main thread only.
final class AudioCacheStore {
    private let directory: URL
    private let maxTotalBytes: Int64
    private var holders: [Holder] = []

    private struct Holder {
        let name: String
        weak var source: AnyObject?
    }

    init(directory: URL, maxTotalBytes: Int64) {
        self.directory = directory
        self.maxTotalBytes = maxTotalBytes
    }

    /// SHA-256 of the URL and the request headers, so a response fetched with one user's credentials is never played
    /// for another. The user agent is left out: players add it to sources, `AudioCache.preload` does not.
    static func key(_ url: String, headers: [String: String]?) -> String {
        var hash = SHA256()
        func add(_ value: String) {
            let data = Data(value.utf8)
            hash.update(data: Data("\(data.count):".utf8))
            hash.update(data: data)
        }
        add(url)
        (headers ?? [:]).map { ($0.key.lowercased(), $0.value) }
            .filter { $0.0 != "user-agent" }
            .sorted { $0 < $1 }
            .forEach { add($0.0); add($0.1) }
        return hash.finalize().map { String(format: "%02x", $0) }.joined()
    }

    /// The cached file for `key` when it exists and is younger than `maxAgeMs`, otherwise `nil`.
    func freshFile(_ key: String, maxAgeMs: Int64) -> URL? {
        files().first { file in
            file.has(key) && file.size > 0
                && Date().timeIntervalSince(file.modified) * 1000 < Double(maxAgeMs)
        }?.url
    }

    /// Keeps `file` from being evicted for as long as `source` is alive.
    func markInUse(_ file: URL, by source: AnyObject) {
        holders.removeAll { $0.source == nil }
        holders.append(Holder(name: file.lastPathComponent, source: source))
    }

    /// Whether `bytes` more fit once every file that no source holds is evicted.
    func hasRoom(_ bytes: Int64, key: String) -> Bool {
        let inUse = namesInUse()
        let held = files().filter { !$0.has(key) && inUse.contains($0.url.lastPathComponent) }
        return held.reduce(bytes) { $0 + $1.size } <= maxTotalBytes
    }

    private func namesInUse() -> Set<String> {
        Set(holders.filter { $0.source != nil }.map(\.name))
    }

    /// Moves the finished download at `location` into the cache, evicting the oldest files to make room.
    func commit(_ location: URL, key: String, url: URL?, mimeType: String?) throws -> URL {
        let size = (try FileManager.default.attributesOfItem(atPath: location.path)[.size] as? NSNumber)?.int64Value ?? 0
        guard size > 0 else { throw AudioCacheError.empty }
        guard let ext = Self.fileExtension(of: location, url: url, mimeType: mimeType) else {
            throw AudioCacheError.notAudio
        }
        let target = directory.appendingPathComponent("\(key).\(ext)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        guard hasRoom(size, key: key) else { throw AudioCacheError.full }
        makeRoom(size, key: key)
        if FileManager.default.fileExists(atPath: target.path) {
            _ = try FileManager.default.replaceItemAt(target, withItemAt: location)
        } else {
            try FileManager.default.moveItem(at: location, to: target)
        }
        // The expired copy may have had another extension.
        for file in files() where file.has(key) {
            if file.url.lastPathComponent != target.lastPathComponent { try? FileManager.default.removeItem(at: file.url) }
        }
        try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: target.path)
        return target
    }

    func clear() throws {
        guard FileManager.default.fileExists(atPath: directory.path) else { return }
        try FileManager.default.removeItem(at: directory)
    }

    private struct File {
        let url: URL
        let size: Int64
        let modified: Date

        func has(_ key: String) -> Bool {
            url.deletingPathExtension().lastPathComponent == key
        }
    }

    private func files() -> [File] {
        let keys: Set<URLResourceKey> = [.fileSizeKey, .contentModificationDateKey]
        let urls = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: Array(keys))
        return (urls ?? []).compactMap { url in
            guard let values = try? url.resourceValues(forKeys: keys) else { return nil }
            return File(url: url, size: Int64(values.fileSize ?? 0), modified: values.contentModificationDate ?? .distantPast)
        }
    }

    private func makeRoom(_ bytes: Int64, key: String) {
        let inUse = namesInUse()
        let others = files().filter { !$0.has(key) }
        var total = others.reduce(bytes) { $0 + $1.size }
        let evictable = others.filter { !inUse.contains($0.url.lastPathComponent) }.sorted { $0.modified < $1.modified }
        for file in evictable where total > maxTotalBytes {
            if (try? FileManager.default.removeItem(at: file.url)) != nil { total -= file.size }
        }
    }

    /// AVPlayer picks the parser of a local file by its extension, which a URL may lack or have wrong (`.php`). The
    /// content decides first, then the URL, then the MIME type; `nil` when none of them says it is audio.
    static func fileExtension(of file: URL, url: URL?, mimeType: String?) -> String? {
        let urlExtension = url?.pathExtension.lowercased() ?? ""
        if let handle = try? FileHandle(forReadingFrom: file) {
            defer { try? handle.close() }
            let head = [UInt8]((try? handle.read(upToCount: 12)) ?? Data())
            if let found = sniff(head, isAac: urlExtension == "aac" || mimeType?.contains("aac") == true) { return found }
        }
        if let type = UTType(filenameExtension: urlExtension), type.conforms(to: .audiovisualContent) {
            return urlExtension
        }
        guard let mimeType, let type = UTType(mimeType: mimeType), type.conforms(to: .audiovisualContent) else {
            return nil
        }
        return type.preferredFilenameExtension
    }

    private static func sniff(_ head: [UInt8], isAac: Bool) -> String? {
        func has(_ text: String, at offset: Int = 0) -> Bool {
            head.dropFirst(offset).starts(with: Array(text.utf8))
        }
        if has("ID3") { return isAac ? "aac" : "mp3" }
        if has("RIFF"), has("WAVE", at: 8) { return "wav" }
        if has("ftyp", at: 4) { return "mp4" }
        if has("fLaC") { return "flac" }
        if has("FORM"), has("AIFF", at: 8) { return "aiff" }
        if has("FORM"), has("AIFC", at: 8) { return "aifc" }
        if has("caff") { return "caf" }
        guard head.count > 1, head[0] == 0xFF, head[1] & 0xE0 == 0xE0 else { return nil }
        // MPEG audio sync word: layer bits 00 mean ADTS AAC, anything else is an MP3 family frame.
        return head[1] & 0x06 == 0 ? "aac" : "mp3"
    }
}

/// Cache failures. Their text never contains the URL or the headers, so it is safe to log.
enum AudioCacheError: LocalizedError {
    case badUrl, http(Int), notAudio, liveStream, tooLarge, empty, full, cancelled

    var errorDescription: String? {
        switch self {
        case .badUrl: return "Only http and https audio can be cached"
        case .http(let status): return "Audio download failed with HTTP \(status)"
        case .notAudio: return "The response is not an audio file"
        case .liveStream: return "Live streams are not cached"
        case .tooLarge: return "The audio file is too large to cache"
        case .empty: return "The audio response is empty"
        case .full: return "The audio cache is full"
        case .cancelled: return "Audio download was cancelled"
        }
    }
}
