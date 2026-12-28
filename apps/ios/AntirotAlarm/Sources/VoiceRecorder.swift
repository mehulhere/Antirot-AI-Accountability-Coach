import AVFoundation
import Foundation

@MainActor
final class VoiceRecorder: NSObject, ObservableObject {
    private enum Vad {
        static let minimumClipDuration: TimeInterval = 10
        static let hardClipDuration: TimeInterval = 60
        static let settledSilenceDuration: TimeInterval = 1.5
        static let gentleVoicePower: Float = -46
        static let fallbackSpeechWindow: TimeInterval = 4
    }

    @Published private(set) var isRecording = false
    @Published var lastError: String?

    private var sessionFiles: Set<URL> = []
    private var isStarting = false
    private var isDiscarded = false
    private var recorder: AVAudioRecorder?
    private var currentURL: URL?
    private var startedAt: Date?
    private var lastVoiceAt: Date?
    private var vadTimer: Timer?
    private var onSegmentReady: ((URL) -> Void)?

    func start(onSegmentReady: ((URL) -> Void)? = nil) async {
        guard !isStarting, !isRecording, !isDiscarded else { return }
        isStarting = true
        defer { isStarting = false }
        lastError = nil
        let permitted = await requestMicrophonePermission()
        guard !isDiscarded else { return }
        guard permitted else {
            lastError = "Microphone permission is required for voice check-ins."
            return
        }

        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playAndRecord, mode: .spokenAudio, options: [.defaultToSpeaker])
            try session.setActive(true)

            let url = FileManager.default.temporaryDirectory
                .appendingPathComponent("antirot-voice-\(UUID().uuidString).m4a")
            sessionFiles.insert(url)
            let settings: [String: Any] = [
                AVFormatIDKey: Int(kAudioFormatMPEG4AAC),
                AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: 1,
                AVEncoderAudioQualityKey: AVAudioQuality.high.rawValue
            ]
            let recorder = try AVAudioRecorder(url: url, settings: settings)
            recorder.isMeteringEnabled = true
            recorder.prepareToRecord()
            guard recorder.record() else {
                throw VoiceRecorderError.recordingDidNotStart
            }
            let start = Date()
            self.recorder = recorder
            self.currentURL = url
            self.startedAt = start
            self.lastVoiceAt = nil
            self.onSegmentReady = onSegmentReady
            self.isRecording = true
            startGentleVadTimer()
        } catch {
            deactivateAudioSession()
            lastError = error.localizedDescription
            isRecording = false
        }
    }

    func stop() -> URL? {
        guard isRecording else { return nil }
        vadTimer?.invalidate()
        vadTimer = nil
        recorder?.stop()
        recorder = nil
        isRecording = false
        startedAt = nil
        lastVoiceAt = nil
        onSegmentReady = nil
        let finishedURL = currentURL
        currentURL = nil
        deactivateAudioSession()
        return finishedURL
    }

    func discardSession() {
        isDiscarded = true
        _ = stop()
        lastError = nil
        // Includes clips still queued or being transcribed, before they have a chat row.
        for url in sessionFiles where FileManager.default.fileExists(atPath: url.path) {
            do {
                try FileManager.default.removeItem(at: url)
            } catch {
                print("🔴 FALLBACK: voice clip deletion failed - Reason: \(error.localizedDescription) - Impact: a temporary recording may remain on this device")
            }
        }
        sessionFiles.removeAll()
    }

    private func startGentleVadTimer() {
        vadTimer?.invalidate()
        vadTimer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [weak self] _ in
            Task { @MainActor in
                self?.evaluateGentleVad()
            }
        }
    }

    private func evaluateGentleVad() {
        guard isRecording, let recorder, let startedAt else { return }
        recorder.updateMeters()

        let now = Date()
        let elapsed = now.timeIntervalSince(startedAt)
        if elapsed >= Vad.hardClipDuration {
            finishSegment()
            return
        }
        let averagePower = recorder.averagePower(forChannel: 0)
        let peakPower = recorder.peakPower(forChannel: 0)

        if averagePower >= Vad.gentleVoicePower || peakPower >= Vad.gentleVoicePower + 6 {
            lastVoiceAt = now
            return
        }

        if Self.shouldFinishQuietClip(elapsed: elapsed, silenceAfterVoice: lastVoiceAt.map { now.timeIntervalSince($0) }) {
            finishSegment()
        }
    }

    static func shouldFinishQuietClip(elapsed: TimeInterval, silenceAfterVoice: TimeInterval?) -> Bool {
        guard let silenceAfterVoice else {
            return elapsed >= Vad.minimumClipDuration + Vad.fallbackSpeechWindow
        }
        return elapsed >= Vad.minimumClipDuration && silenceAfterVoice >= Vad.settledSilenceDuration
    }

    private func finishSegment() {
        let callback = onSegmentReady
        guard let url = stop() else { return }
        callback?(url)
    }

    private func requestMicrophonePermission() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }

    private func deactivateAudioSession() {
        do {
            try AVAudioSession.sharedInstance().setActive(
                false,
                options: [.notifyOthersOnDeactivation]
            )
        } catch {
            print("🔴 FALLBACK: audio session deactivation failed - Reason: \(error.localizedDescription) - Impact: other audio may resume later than expected")
        }
    }
}

private enum VoiceRecorderError: LocalizedError {
    case recordingDidNotStart

    var errorDescription: String? {
        "The microphone recorder could not start."
    }
}
