#if os(macOS)
import AVFoundation

// macOS does not use AVAudioSession; playback proceeds without session activation or interruption observers.
extension AudioPlayer {
    func activateAudioSession() -> Bool { true }

    func observeAudioSession() {}
}
#endif
