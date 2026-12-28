import AVFoundation
import Foundation

@MainActor
final class CoachViewModel: NSObject, ObservableObject, AVAudioPlayerDelegate {
    @Published var messages: [CoachMessage] = []
    @Published var draft = ""
    @Published var isSending = false
    @Published var isSpeaking = false
    @Published var statusText = "Ready"
    @Published var runtimeState = "unknown"
    @Published var runtimeMetadata: String?
    @Published private(set) var isBackendReachable: Bool?
    @Published var coachEmotion: CoachEmotion = .watching
    @Published var showConfetti = false
    @Published private(set) var diagnosticEvents: [ReportEventPayload] = []

    let recorder = VoiceRecorder()

    private var startingRecording = false
    private var audioPlayer: AVAudioPlayer?
    private var emotionResetTask: Task<Void, Never>?
    private var pendingChatMessages: [QueuedChatMessage] = []
    private var chatQueueProcessing = false
    private var pendingVoiceSegments: [(URL, APIClient)] = []
    private var voiceQueueProcessing = false
    var reconcileAlarms: (() async -> Void)?

    var isRecording: Bool {
        recorder.isRecording
    }

    private(set) var isSessionActive = true
    private var runtimeRevision = 0

    // Requests may outlive the signed-in view. Retire this model permanently on logout.
    func endSession() {
        isSessionActive = false
        _ = SharedTaskStore.write(.empty)
        emotionResetTask?.cancel()
        finishPlayback()
        recorder.discardSession()
        reconcileAlarms = nil
        pendingChatMessages.removeAll()
        pendingVoiceSegments.removeAll()
        chatQueueProcessing = false
        voiceQueueProcessing = false
        draft = ""
        isSending = false
        statusText = "Ready"
        isSpeaking = false
        runtimeState = "unknown"
        runtimeMetadata = nil
        isBackendReachable = nil
        coachEmotion = .watching
        showConfetti = false
        messages.removeAll()
        diagnosticEvents.removeAll()
    }

    func sendDraft(client: APIClient) async {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        draft = ""
        await send(text, client: client)
    }

    func refreshRuntimeState(client: APIClient, deviceId: String) async {
        guard isSessionActive else { return }
        runtimeRevision += 1
        let revision = runtimeRevision
        let previous = runtimeState
        do {
            let response = try await client.fetchRuntimeState(deviceId: deviceId)
            guard isSessionActive, revision == runtimeRevision else { return }
            isBackendReachable = true
            updateRuntime(response.runtimeState)
            if runtimeState != previous {
                recordDiagnosticEvent(
                    kind: "state.changed",
                    summary: "\(previous) -> \(runtimeState)",
                    detail: "source=runtime refresh"
                )
            }
        } catch {
            guard isSessionActive, revision == runtimeRevision else { return }
            isBackendReachable = false
            recordDiagnosticEvent(
                kind: "state.refresh_failed",
                summary: "Runtime refresh failed; keeping \(runtimeState).",
                detail: error.localizedDescription
            )
        }
    }

    private func updateRuntime(_ payload: RuntimeStatePayload?) {
        guard let state = payload?.state, !state.isEmpty else {
            runtimeState = "unknown"
            runtimeMetadata = nil
            return
        }
        runtimeState = state
        runtimeMetadata = payload?.metadata
    }

    private func applyRuntimeState(from response: ChatCoachResponse) {
        // A refresh started before this reply must not overwrite the new state.
        runtimeRevision += 1
        let previous = runtimeState
        updateRuntime(response.runtimeState)
        if runtimeState != previous {
            recordDiagnosticEvent(
                kind: "state.changed",
                summary: "\(previous) -> \(runtimeState)",
                detail: "source=chat response"
            )
        }
    }

    private func applyEmotion(from response: ChatCoachResponse) {
        coachEmotion = response.emotion
        scheduleEmotionReset()
    }

    private func scheduleEmotionReset() {
        emotionResetTask?.cancel()
        emotionResetTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 7 * 1_000_000_000)
            guard !Task.isCancelled, let self else { return }
            self.coachEmotion = .watching
        }
    }

    func toggleVoice(client: APIClient) async {
        guard isSessionActive else { return }
        if recorder.isRecording {
            guard let url = recorder.stop() else { return }
            recordDiagnosticEvent(kind: "voice.stop", summary: "Voice recording stopped.")
            await enqueueVoiceSegment(url: url, client: client)
        } else {
            guard !startingRecording else { return }
            startingRecording = true
            defer { startingRecording = false }
            finishPlayback()
            await recorder.start { [weak self] url in
                Task { @MainActor in
                    await self?.enqueueVoiceSegment(url: url, client: client)
                }
            }
            guard isSessionActive else { return }
            statusText = recorder.isRecording ? "Listening: gentle VAD waits for a useful clip" : (recorder.lastError ?? "Mic unavailable")
            recordDiagnosticEvent(
                kind: recorder.isRecording ? "voice.start" : "voice.failed",
                summary: statusText
            )
        }
    }

    func playVoiceMessage(_ url: URL) {
        guard isSessionActive else { return }
        guard !recorder.isRecording, !startingRecording else { return }
        guard FileManager.default.fileExists(atPath: url.path) else {
            statusText = "Voice file missing"
            messages.append(CoachMessage(
                role: .system,
                text: "Voice playback failed: the local audio file is no longer available."
            ))
            return
        }

        finishPlayback()
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .spokenAudio, options: [.duckOthers])
            try session.setActive(true)

            try startPlayback(AVAudioPlayer(contentsOf: url), speech: false)
            statusText = "Playing voice message"
        } catch {
            finishPlayback()
            deactivatePlayback()
            statusText = "Voice playback failed"
            messages.append(CoachMessage(
                role: .system,
                text: "Voice playback failed: \(error.localizedDescription)"
            ))
        }
    }

    private func startPlayback(_ player: AVAudioPlayer, speech: Bool) throws {
        player.delegate = self
        guard player.prepareToPlay(), player.play() else {
            throw VoiceMessageError.playbackDidNotStart
        }
        audioPlayer = player
        isSpeaking = speech
        NotificationCenter.default.addObserver(
            self, selector: #selector(interrupted(_:)), name: AVAudioSession.interruptionNotification, object: nil
        )
    }

    @objc private func interrupted(_ notification: Notification) {
        guard let type = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              type == AVAudioSession.InterruptionType.began.rawValue else { return }
        finishPlayback()
    }

    private func deactivatePlayback() {
        do {
            try AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        } catch {
            recordDiagnosticEvent(kind: "audio.deactivate_failed", summary: "Could not restore audio session.")
        }
    }

    private func finishPlayback(failed: Bool = false) {
        guard let player = audioPlayer else { return }
        NotificationCenter.default.removeObserver(self, name: AVAudioSession.interruptionNotification, object: nil)
        player.stop()
        audioPlayer = nil
        if !recorder.isRecording { deactivatePlayback() }
        if statusText == "Playing voice message" {
            statusText = failed ? "Voice playback failed" : "Ready"
        } else if failed && isSpeaking && statusText == "Ready" {
            statusText = "Text only"
        }
        isSpeaking = false
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        let id = ObjectIdentifier(player)
        Task { @MainActor [weak self] in
            guard let self, let active = self.audioPlayer, ObjectIdentifier(active) == id else { return }
            self.finishPlayback(failed: !flag)
        }
    }

    nonisolated func audioPlayerDecodeErrorDidOccur(_ player: AVAudioPlayer, error: Error?) {
        audioPlayerDidFinishPlaying(player, successfully: false)
    }

    func send(_ text: String, visibleText: String? = nil, client: APIClient, audioURL: URL? = nil) async {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isSessionActive, !trimmed.isEmpty else { return }
        let visible = visibleText?.trimmingCharacters(in: .whitespacesAndNewlines)
        let visibleText: String?
        if let visible {
            visibleText = visible.isEmpty ? nil : visible
        } else {
            visibleText = trimmed
        }
        pendingChatMessages.append(QueuedChatMessage(
            text: trimmed,
            visibleText: visibleText,
            requestId: UUID().uuidString,
            client: client,
            audioURL: audioURL
        ))
        recordDiagnosticEvent(
            kind: "chat.enqueued",
            summary: "Queued user message.",
            detail: visibleText ?? trimmed
        )
        await processChatQueue()
    }

    private func processChatQueue() async {
        guard !chatQueueProcessing else { return }
        chatQueueProcessing = true

        while !pendingChatMessages.isEmpty {
            let queued = pendingChatMessages.removeFirst()
            let client = queued.client
            if let visibleText = queued.visibleText {
                messages.append(CoachMessage(role: .user, text: visibleText, audioFileURL: queued.audioURL))
            }
            emotionResetTask?.cancel()
            isSending = true
            coachEmotion = .thinking
            statusText = pendingChatMessages.isEmpty ? "Thinking" : "Thinking (\(pendingChatMessages.count) queued)"

            do {
                let response = try await client.chat(message: queued.text, requestId: queued.requestId)
                guard isSessionActive else { return }
                messages.append(CoachMessage(role: .coach, text: response.reply))
                statusText = "Ready"
                recordDiagnosticEvent(kind: "chat.reply", summary: "Coach reply received.", detail: response.reply)
                applyRuntimeState(from: response)
                if let reconcileAlarms {
                    await reconcileAlarms()
                    guard isSessionActive else { return }
                }
                applyEmotion(from: response)
                if let preface = response.voicePreface?.trimmingCharacters(in: .whitespacesAndNewlines), !preface.isEmpty {
                    await speak(preface, client: client)
                } else {
                    await speak(response.reply, client: client)
                }
            } catch {
                guard isSessionActive else { return }
                coachEmotion = .watching
                statusText = "Chat failed"
                messages.append(CoachMessage(role: .system, text: error.localizedDescription))
                recordDiagnosticEvent(kind: "chat.failed", summary: "Chat failed.", detail: error.localizedDescription)
            }
        }

        chatQueueProcessing = false
        isSending = voiceQueueProcessing
    }

    private func enqueueVoiceSegment(url: URL, client: APIClient) async {
        guard isSessionActive else { return }
        pendingVoiceSegments.append((url, client))
        await processVoiceQueue()
    }

    private func processVoiceQueue() async {
        guard !voiceQueueProcessing else { return }
        voiceQueueProcessing = true

        while !pendingVoiceSegments.isEmpty {
            let (url, client) = pendingVoiceSegments.removeFirst()
            isSending = true
            statusText = pendingVoiceSegments.isEmpty ? "Transcribing" : "Transcribing (\(pendingVoiceSegments.count) queued)"

            do {
                let response = try await client.transcribeAudio(fileURL: url)
                guard isSessionActive else { return }
                guard !response.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                    throw VoiceMessageError.emptyTranscript
                }
                recordDiagnosticEvent(kind: "voice.transcribed", summary: "Voice segment transcribed.", detail: response.text)
                // Append the playable row with its queued turn, after any earlier reply.
                await send(response.text, visibleText: "Voice message", client: client, audioURL: url)
            } catch {
                guard isSessionActive else { return }
                messages.append(CoachMessage(role: .user, text: "", audioFileURL: url))
                statusText = "Voice failed"
                messages.append(CoachMessage(
                    role: .system,
                    text: "Voice transcription failed: \(error.localizedDescription)"
                ))
                recordDiagnosticEvent(kind: "voice.failed", summary: "Voice transcription failed.", detail: error.localizedDescription)
            }
        }

        voiceQueueProcessing = false
        isSending = chatQueueProcessing
    }

    private func speak(_ text: String, client: APIClient) async {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        do {
            let response = try await client.synthesizeSpeech(text: String(text.unicodeScalars.prefix(1200)))
            guard isSessionActive, !recorder.isRecording, !startingRecording else { return }
            guard let data = response.audioData else { throw VoiceMessageError.playbackDidNotStart }
            finishPlayback()
            try startPlayback(AVAudioPlayer(data: data), speech: true)
        } catch {
            guard isSessionActive else { return }
            statusText = "Text only"
        }
    }

    func recordDiagnosticEvent(kind: String, summary: String, detail: String? = nil) {
        guard isSessionActive else { return }
        diagnosticEvents.append(ReportEventPayload(
            at: Date(),
            kind: kind,
            summary: summary,
            detail: detail
        ))

        if diagnosticEvents.count > 120 {
            diagnosticEvents.removeFirst(diagnosticEvents.count - 120)
        }
    }
}

private struct QueuedChatMessage {
    var text: String
    var visibleText: String?
    var requestId: String
    var client: APIClient
    var audioURL: URL?
}

private enum VoiceMessageError: LocalizedError {
    case playbackDidNotStart
    case emptyTranscript

    var errorDescription: String? {
        switch self {
        case .playbackDidNotStart: "The voice message could not start playing."
        case .emptyTranscript: "No speech was transcribed."
        }
    }
}
