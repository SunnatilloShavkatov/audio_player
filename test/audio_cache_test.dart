import 'package:audio_player/audio_player.dart';
import 'package:audio_player/src/platform_interface/audio_player_platform_interface.dart';
import 'package:flutter_test/flutter_test.dart';

import 'test_platform.dart';

class _CachePlatform extends SimpleMockAudioPlayerPlatform {
  final List<CacheAudioRequest> cached = <CacheAudioRequest>[];
  int clears = 0;

  @override
  Future<void> cacheAudio(CacheAudioRequest request) async => cached.add(request);

  @override
  Future<void> clearAudioCache() async => clears++;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final _CachePlatform platform = _CachePlatform();
  AudioPlayerPlatform.instance = platform;

  tearDown(() => AudioCache.maxAge = const Duration(days: 7));

  test('preload sends the url, headers and max age to the platform', () async {
    await AudioCache.preload(Uri.parse('https://example.com/a.mp3'), headers: <String, String>{'k': 'v'});

    expect(platform.cached.single.toMap(), <dynamic, dynamic>{
      'uri': 'https://example.com/a.mp3',
      'headers': <String, String>{'k': 'v'},
      'maxAgeMs': const Duration(days: 7).inMilliseconds,
    });
  });

  test('clear reaches the platform', () async {
    await AudioCache.clear();

    expect(platform.clears, 1);
  });

  test('a cached source carries the max age, a plain one does not', () async {
    AudioCache.maxAge = const Duration(hours: 1);
    final AudioPlayer player = AudioPlayer();

    await player.setAudioSource(AudioSource.uri(Uri.parse('https://example.com/b.mp3'), cache: true));
    final Map<dynamic, dynamic> cachedMessage = platform.players.values.single.lastLoadRequest!.audioSourceMessage
        .toMap();
    await player.setUrl('https://example.com/c.mp3');
    final Map<dynamic, dynamic> plainMessage = platform.players.values.single.lastLoadRequest!.audioSourceMessage
        .toMap();
    await player.dispose();

    expect(_progressive(cachedMessage)['cacheMaxAgeMs'], const Duration(hours: 1).inMilliseconds);
    expect(_progressive(plainMessage)['cacheMaxAgeMs'], isNull);
  });
}

/// The progressive child, whether the player wrapped the source in a playlist or not.
Map<dynamic, dynamic> _progressive(Map<dynamic, dynamic> message) => message['type'] == 'progressive'
    ? message
    : _progressive((message['children'] as List<dynamic>).first as Map<dynamic, dynamic>);
