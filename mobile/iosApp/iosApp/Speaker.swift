import AVFoundation

/// Speaks in the headphones and lowers other audio only while speaking.
final class Speaker: NSObject, AVSpeechSynthesizerDelegate {
    /// Called after every line: what went wrong, or nil.
    var onResult: ((String?) -> Void)?
    /// Called once, when nothing is left to say.
    var onSilence: (() -> Void)?
    private let synthesizer = AVSpeechSynthesizer()
    /// Counted here because `isSpeaking` can still be true just after the last line has finished.
    private var linesLeft = 0

    override init() {
        super.init()
        synthesizer.delegate = self
    }

    func say(_ text: String, language: String) {
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playback, mode: .voicePrompt,
                                    options: [.duckOthers, .interruptSpokenAudioAndMixWithOthers])
            try session.setActive(true)
        } catch {
            onResult?("Can't speak: \(error.localizedDescription)")
            silent()
            return
        }
        let utterance = AVSpeechUtterance(string: text)
        utterance.voice = AVSpeechSynthesisVoice(language: language)
        #if targetEnvironment(simulator)
        if UserDefaults.standard.bool(forKey: "mute") { utterance.volume = 0 } // for the UI tests
        #endif
        linesLeft += 1
        synthesizer.speak(utterance)
    }

    func stop() {
        synthesizer.stopSpeaking(at: .immediate)
        linesLeft = 0
        silent()
        restoreOtherAudio(attempt: 1)
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        lineEnded()
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        lineEnded()
    }

    private func lineEnded() {
        DispatchQueue.main.async {
            self.linesLeft = max(0, self.linesLeft - 1)
            if self.linesLeft == 0 { self.silent() }
            self.restoreOtherAudio(attempt: 1)
        }
    }

    private func silent() {
        let done = onSilence
        onSilence = nil
        done?()
    }

    /// Other audio stays lowered until the session is inactive. iOS can refuse that while the last sound is
    /// still playing out, so keep trying for a few seconds.
    private func restoreOtherAudio(attempt: Int) {
        guard linesLeft == 0 else { return } // restored after the last line
        do {
            try AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            onResult?(nil)
        } catch {
            guard attempt < 12 else {
                onResult?("Music is still lowered: \(error.localizedDescription)")
                return
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                self.restoreOtherAudio(attempt: attempt + 1)
            }
        }
    }
}
