import 'package:audio_player/src/platform_interface/audio_player_platform_interface.dart';

/// Returns the platform used on web or targets without `dart:ffi`.
AudioPlayerPlatform createDefaultAudioPlayerPlatform() => UnsupportedAudioPlayerPlatform();

/// Name of the current operating system when `dart:io` is unavailable.
String currentOperatingSystem() => 'web';
