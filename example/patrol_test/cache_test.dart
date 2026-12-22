import 'dart:async';
import 'dart:io';

import 'package:audio_player/audio_player.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:patrol/patrol.dart';

import 'common.dart';

/// Serves [handler] on the loopback interface until the test ends.
Future<(HttpServer, Uri)> _serve(void Function(HttpRequest request) handler) async {
  final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
  addTearDown(() => server.close(force: true));
  server.listen(handler);
  return (server, Uri.parse('http://127.0.0.1:${server.port}'));
}

Future<void> _sendTone(HttpRequest request) async {
  final data = await rootBundle.load(tone);
  final bytes = data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes);
  request.response
    ..headers.contentType = ContentType('audio', 'wav')
    ..contentLength = bytes.length
    ..add(bytes);
  await request.response.close();
}

void main() {
  // Patrol does not allow '/' in test names.
  for (final (name, path) in [
    ('an audio extension', '/tone.wav'),
    ('no extension', '/tone'),
    ('a wrong extension', '/tone.php?id=1'),
  ]) {
    patrolTest(
      'plays a URL with $name from the cache without the server',
      ($) => withPlayer($, (player) async {
        await AudioCache.clear();
        final (server, base) = await _serve(_sendTone);
        final uri = base.resolve(path);
        await AudioCache.preload(uri).timeout(nativeTimeout);
        await server.close(force: true);

        expectNear(await player.setAudioSource(AudioSource.uri(uri, cache: true)).timeout(nativeTimeout), toneDuration);
      }),
    );
  }

  patrolTest('a file cached with one token is not used for another', ($) async {
    await pumpHost($);
    await AudioCache.clear();
    var requests = 0;
    final (_, base) = await _serve((request) {
      requests++;
      unawaited(_sendTone(request));
    });
    final uri = base.resolve('/private');
    for (final token in ['a', 'a', 'b']) {
      await AudioCache.preload(uri, headers: {'Authorization': token}).timeout(nativeTimeout);
    }
    expect(requests, 2);
  });

  patrolTest('login pages and live streams are not cached', ($) async {
    await pumpHost($);
    await AudioCache.clear();
    final (_, base) = await _serve((request) async {
      final response = request.response;
      if (request.uri.path == '/login') {
        response.headers.contentType = ContentType.html;
        response.write('<html></html>');
        await response.close();
        return;
      }
      response.headers
        ..contentType = ContentType('audio', 'mpeg')
        ..set('icy-name', 'radio');
      response
        ..bufferOutput = false
        ..add(List<int>.filled(64 * 1024, 1));
      await response.flush();
    });
    for (final path in ['/login', '/radio']) {
      await expectLater(
        AudioCache.preload(base.resolve(path)).timeout(nativeTimeout),
        throwsA(isA<PlatformException>()),
      );
    }
  });

  patrolTest('clear cancels a running download', ($) async {
    await pumpHost($);
    await AudioCache.clear();
    final started = Completer<void>();
    final (_, base) = await _serve((request) async {
      request.response
        ..bufferOutput = false
        ..contentLength = 1000
        ..add(List<int>.filled(500, 1));
      await request.response.flush();
      started.complete();
    });
    final preload = expectLater(
      AudioCache.preload(base.resolve('/slow.mp3')).timeout(nativeTimeout),
      throwsA(isA<PlatformException>()),
    );
    await started.future.timeout(nativeTimeout);
    await AudioCache.clear();
    await preload;
  });

  patrolTest('stalled downloads do not hold up new ones after clear', ($) async {
    await pumpHost($);
    await AudioCache.clear();
    var stalled = 0;
    final allStalled = Completer<void>();
    final (_, base) = await _serve((request) async {
      if (request.uri.path == '/tone') {
        await _sendTone(request);
        return;
      }
      request.response
        ..bufferOutput = false
        ..contentLength = 1000
        ..add(List<int>.filled(500, 1));
      await request.response.flush();
      if (++stalled == 3) {
        allStalled.complete();
      }
    });
    final preloads = [
      for (final path in ['/1', '/2', '/3'])
        expectLater(AudioCache.preload(base.resolve(path)), throwsA(isA<PlatformException>())),
    ];
    await allStalled.future.timeout(nativeTimeout);
    await AudioCache.clear();
    await Future.wait(preloads);
    // Well under the 30 second network timeout of the stalled downloads.
    await AudioCache.preload(base.resolve('/tone')).timeout(const Duration(seconds: 5));
  });
}
