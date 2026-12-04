import 'dart:async';
import 'dart:math';

import 'package:audio_player/audio_player.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:patrol/patrol.dart';

import 'common.dart';

const _stressTimeout = Duration(seconds: 30);

void main() {
  patrolTest('creates, plays, and disposes many players sequentially', ($) async {
    await pumpHost($);

    for (var i = 0; i < 20; i++) {
      final player = AudioPlayer();
      try {
        expectNear(await player.setAsset(tone).timeout(nativeTimeout), toneDuration);
        unawaited(player.play().catchError((Object _) {}));
        await Future<void>.delayed(const Duration(milliseconds: 50));
      } finally {
        await player.dispose().timeout(nativeTimeout);
      }
    }

    // Verify native audio focus / session and callback registry remain healthy after churn.
    final verifier = AudioPlayer();
    addTearDown(verifier.dispose);
    expectNear(await verifier.setAsset(tone).timeout(nativeTimeout), toneDuration);
    final playing = verifier.play();
    await waitForPosition(verifier, const Duration(milliseconds: 300));
    expect(verifier.playing, isTrue);
    await verifier.pause();
    await playing.timeout(nativeTimeout);
  });

  patrolTest('disposes players mid-flight during concurrent load and play', ($) async {
    await pumpHost($);

    for (var i = 0; i < 12; i++) {
      final player = AudioPlayer();
      Future<void>? pendingLoad;
      Future<void>? pendingPlay;
      try {
        pendingLoad = player.setAsset(tone).then<void>((_) {}, onError: (Object _) {});
        pendingPlay = player.play().then<void>((_) {}, onError: (Object _) {});
        await Future<void>.delayed(Duration(milliseconds: (i % 4) * 15));
      } finally {
        await player.dispose().timeout(nativeTimeout);
        await Future.wait([?pendingLoad, ?pendingPlay]).timeout(nativeTimeout);
      }
    }

    final verifier = AudioPlayer();
    addTearDown(verifier.dispose);
    expectNear(await verifier.setAsset(tone).timeout(nativeTimeout), toneDuration);
    final playing = verifier.play();
    await waitForPosition(verifier, const Duration(milliseconds: 300));
    await verifier.pause();
    await playing.timeout(nativeTimeout);
  });

  patrolTest('runs and disposes multiple concurrent players in parallel', ($) async {
    await pumpHost($);

    final players = [for (var i = 0; i < 5; i++) AudioPlayer(handleInterruptions: false)];
    addTearDown(() async {
      await Future.wait([for (final player in players) player.dispose()]);
    });

    await Future.wait([for (final player in players) player.setAsset(tone)]).timeout(_stressTimeout);

    for (var i = 0; i < players.length; i++) {
      final player = players[i];
      await player.setVolume(0.2 + i * 0.15);
      await player.setSpeed(0.9 + i * 0.1);
      unawaited(player.play().catchError((Object _) {}));
    }

    await Future.wait([for (final player in players) waitForPosition(player, const Duration(milliseconds: 250))]);

    for (final player in players) {
      expect(player.playing, isTrue);
    }

    await Future.wait([for (final player in players) player.pause()]).timeout(_stressTimeout);
    await Future.wait([for (final player in players) player.dispose()]).timeout(_stressTimeout);

    final verifier = AudioPlayer();
    addTearDown(verifier.dispose);
    expectNear(await verifier.setAsset(tone).timeout(nativeTimeout), toneDuration);
    unawaited(verifier.play().catchError((Object _) {}));
    await waitForPosition(verifier, const Duration(milliseconds: 300));
    await verifier.pause();
  });

  patrolTest(
    'survives rapid seeks, rate changes, and stop-reload cycles',
    ($) => withPlayer($, (player) async {
      await player.setAsset(tone).timeout(nativeTimeout);
      unawaited(player.play().catchError((Object _) {}));

      const seekTargetsMs = [200, 2400, 700, 1900, 300, 2600, 1100, 150, 2200, 900];
      for (var i = 0; i < seekTargetsMs.length; i++) {
        await player.seek(Duration(milliseconds: seekTargetsMs[i])).timeout(nativeTimeout);
        await player.setVolume(i.isEven ? 0.4 : 0.9);
        await player.setSpeed(i.isEven ? 1.5 : 0.85);
      }

      for (var i = 0; i < 5; i++) {
        await player.stop().timeout(nativeTimeout);
        expect(player.processingState, ProcessingState.idle);
        expectNear(await player.load().timeout(nativeTimeout), toneDuration);
        unawaited(player.play().catchError((Object _) {}));
        await Future<void>.delayed(const Duration(milliseconds: 40));
      }

      await player.pause();
      await player.setSpeed(1);
      await player.setVolume(1);
      await player.seek(const Duration(milliseconds: 500)).timeout(nativeTimeout);
      expectNear(player.position, const Duration(milliseconds: 500));

      final playing = player.play();
      await waitForPosition(player, const Duration(milliseconds: 900));
      await player.pause();
      await playing.timeout(nativeTimeout);
    }),
  );

  patrolTest(
    'handles rapid playlist mutations and reshuffles while playing',
    ($) => withPlayer($, (player) async {
      final initialSources = [for (var i = 0; i < 6; i++) AudioSource.asset(tone, tag: 'init-$i')];
      await player
          .setAudioSources(initialSources, shuffleOrder: DefaultShuffleOrder(random: Random(42)))
          .timeout(_stressTimeout);

      await player.setLoopMode(LoopMode.all);
      await player.setShuffleModeEnabled(enabled: true);
      unawaited(player.play().catchError((Object _) {}));

      for (var i = 0; i < 10; i++) {
        await player.addAudioSource(AudioSource.asset(tone, tag: 'add-$i')).timeout(nativeTimeout);
        await player.insertAudioSource(0, AudioSource.asset(tone, tag: 'ins-$i')).timeout(nativeTimeout);
        final lastIndex = player.sequence.length - 1;
        await player.moveAudioSource(lastIndex, 1).timeout(nativeTimeout);
        await player.removeAudioSourceAt(0).timeout(nativeTimeout);
        await player.shuffle().timeout(nativeTimeout);
        await player.seekToNext().timeout(nativeTimeout);
      }

      // Each iteration adds 2 items and removes 1, starting from 6 => 16 items total.
      expect(player.sequence.length, 16);
      expect(player.currentIndex, inInclusiveRange(0, 15));

      await player.pause();
      await player.clearAudioSources().timeout(nativeTimeout);
      expect(player.sequence, isEmpty);

      expectNear(await player.setAsset(tone).timeout(nativeTimeout), toneDuration);
    }),
  );
}
