part of '../audio_player.dart';

/// Native disk cache for remote audio. The platform downloads the URL into the app's cache directory (Android
/// `Context.cacheDir`, iOS/macOS `Caches`), and a source created with `cache: true` then plays that file instead of
/// the network. A file older than [maxAge] is downloaded again and replaces the old one.
///
/// ```dart
/// final uri = Uri.parse('https://example.com/sound.mp3');
/// await AudioCache.preload(uri);                                 // e.g. before opening a screen
/// await player.setAudioSource(AudioSource.uri(uri, cache: true)); // cached file, no network wait
/// await player.play();
/// ```
// A namespace for the plugin-wide native cache; there is nothing per instance.
// ignore: avoid_classes_with_only_static_members
abstract final class AudioCache {
  /// How long a cached file is used before it is downloaded again. Defaults to 7 days.
  static Duration maxAge = const Duration(days: 7);

  /// Downloads [uri] into the cache unless a file younger than [maxAge] is already there; completes when the file is
  /// ready. Concurrent calls for the same [uri] share one download. [headers] are sent with the HTTP request.
  ///
  /// Throws a [PlatformException] when the download fails; nothing is cached then.
  static Future<void> preload(Uri uri, {Map<String, String>? headers}) =>
      _pluginPlatform.cacheAudio(CacheAudioRequest(uri: uri.toString(), headers: headers, maxAge: maxAge));

  /// Deletes every cached file.
  static Future<void> clear() => _pluginPlatform.clearAudioCache();
}
