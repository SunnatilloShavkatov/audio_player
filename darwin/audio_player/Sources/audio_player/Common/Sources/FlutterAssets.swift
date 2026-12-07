import Foundation
#if os(iOS)
import Flutter
#elseif os(macOS)
import FlutterMacOS
#endif

/// Finds Flutter assets inside the app bundle, so `asset:///<key>` URIs play straight from it.
enum FlutterAssets {
    /// The file URL of the asset named by [uri] (`asset:///<key>`, where the key may start with `packages/<name>/`),
    /// or `nil` when [uri] is not an asset URI.
    static func fileURL(forAssetUri uri: String) -> URL? {
        guard let url = URL(string: uri), url.scheme == "asset" else { return nil }
        let key = FlutterDartProject.lookupKey(forAsset: String(url.path.drop(while: { $0 == "/" })))
        if let path = Bundle.main.path(forResource: key, ofType: nil) {
            return URL(fileURLWithPath: path)
        }
        // On macOS the key is a path relative to the app bundle (Contents/Frameworks/App.framework/...), which
        // `path(forResource:)` does not find.
        return Bundle.main.bundleURL.appendingPathComponent(key)
    }
}
