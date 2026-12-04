import 'dart:io' show Platform;

import 'package:audio_player/src/platform_interface/audio_player_android.dart';
import 'package:audio_player/src/platform_interface/audio_player_darwin.dart';
import 'package:audio_player/src/platform_interface/audio_player_platform_interface.dart';

/// Selects the native FFI/JNI [AudioPlayerPlatform] on Android, iOS, and macOS.
AudioPlayerPlatform createDefaultAudioPlayerPlatform() {
  if (Platform.isAndroid) {
    return AndroidAudioPlayerPlatform();
  }
  if (Platform.isIOS || Platform.isMacOS) {
    return DarwinAudioPlayerPlatform();
  }
  return UnsupportedAudioPlayerPlatform();
}

/// Name of the current operating system from `dart:io`.
String currentOperatingSystem() => Platform.operatingSystem;
