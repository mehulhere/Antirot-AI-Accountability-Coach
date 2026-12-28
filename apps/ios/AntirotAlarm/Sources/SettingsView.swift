import SwiftUI
import UIKit

struct SettingsView: View {
    @EnvironmentObject private var settings: SettingsStore
    @EnvironmentObject private var alarmCenter: AlarmCenter
    @EnvironmentObject private var coach: CoachViewModel
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var screenTimeMessage = "Not requested"
    @State private var showDeveloperSettings = false
    @State private var serverDraft = ""
    @State private var tokenDraft = ""
    @State private var connectionError: String?
    @State private var showFullError = false
    @State private var isCopyingDiagnostics = false
    @State private var diagnosticsStatus = "Copies the last 3 exchanges and changed files."
    @State private var memorySnapshotCache: [String: String] = [:]
    @State private var diagnosticsPreview = ""
    @State private var showDiagnosticsPreview = false

    private var client: APIClient {
        APIClient(baseURL: settings.baseURL, apiToken: settings.apiToken)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 24) {
            HStack(spacing: 12) {
                Image(systemName: "person.crop.circle.fill")
                    .font(.system(size: 30))
                    .foregroundStyle(.arTextPrimary)
                    .frame(width: 48, height: 48)

                VStack(alignment: .leading, spacing: 2) {
                    Text("Signed in")
                        .font(.subheadline)
                        .foregroundStyle(.arTextPrimary)
                    Text(settings.statusMessage)
                        .font(.caption)
                        .foregroundStyle(.arTextSecondary)
                }
                Spacer()
                Button {
                    resetBackendSession()
                } label: {
                    Text("Logout")
                }
                .buttonStyle(AntirotDestructiveButtonStyle())
            }
            .padding(.vertical, 14)
            .overlay(alignment: .top) { Rectangle().fill(Color.arBorder).frame(height: 1) }
            .overlay(alignment: .bottom) { Rectangle().fill(Color.arBorder).frame(height: 1) }

            VStack(alignment: .leading, spacing: 10) {
                Text("PERMISSIONS")
                    .font(.system(size: 11, weight: .bold, design: .monospaced))
                    .tracking(1.2)
                    .foregroundStyle(.arAccent)

                permissionLayout {
                    permissionDot(
                        label: "Notifications",
                        status: notificationStatusLabel,
                        color: notificationStatusColor
                    ) {
                        Task { await alarmCenter.requestNotificationPermission() }
                    }

                    permissionDot(
                        label: "AlarmKit",
                        status: alarmKitStatusLabel,
                        color: alarmCenter.alarmKitStatus.contains("authorized")
                            ? .arSuccess : .arDanger
                    ) {
                        Task { await alarmCenter.requestAlarmKitPermission() }
                    }

                    permissionDot(
                        label: "Screen Time",
                        status: screenTimeStatusLabel,
                        color: screenTimeStatusColor
                    ) {
                        Task {
                            let result = await ScreenTimeCenter.requestAuthorization()
                            guard coach.isSessionActive else { return }
                            screenTimeMessage = result
                            if ScreenTimeCenter.isAuthorized(result) {
                                await alarmCenter.registerDevice()
                            } else if result != "Not requested" {
                                alarmCenter.lastErrorDetails = result
                            }
                        }
                    }
                }
                if alarmCenter.lastErrorDetails != nil {
                    Button("Show full error") { showFullError = true }
                        .buttonStyle(AntirotGhostButtonStyle())
                }
            }
            .padding(.vertical, 4)

            VStack(spacing: 0) {
                NavigationLink {
                    ScrollView(.vertical, showsIndicators: true) {
                        AlarmsView()
                            .padding(20)
                    }
                    .background(Color.arBg)
                    .navigationTitle("Alarms")
                    .navigationBarTitleDisplayMode(.inline)
                } label: {
                    settingsDestinationRow(title: "Alarm controls", icon: "bell")
                }
                .buttonStyle(.plain)

                SectionDivider()

                NavigationLink {
                    ScrollView(.vertical, showsIndicators: true) {
                        PlanView()
                            .padding(20)
                    }
                    .background(Color.arBg)
                    .navigationTitle("Plan")
                    .navigationBarTitleDisplayMode(.inline)
                } label: {
                    settingsDestinationRow(title: "Daily plan", icon: "list.bullet")
                }
                .buttonStyle(.plain)
            }
            .overlay(alignment: .top) { Rectangle().fill(Color.arBorder).frame(height: 1) }
            .overlay(alignment: .bottom) { Rectangle().fill(Color.arBorder).frame(height: 1) }

            VStack(spacing: 0) {
                infoRow(
                    label: "Device ID",
                    value: String(settings.deviceId.prefix(12)) + "..."
                )
                SectionDivider()
                infoRow(
                    label: "Server",
                    value: URL(string: settings.effectiveServerURL)?.host() ?? "api.antirot.org"
                )
            }
            .overlay(alignment: .top) { Rectangle().fill(Color.arBorder).frame(height: 1) }
            .overlay(alignment: .bottom) { Rectangle().fill(Color.arBorder).frame(height: 1) }

            VStack(spacing: 0) {
                Button {
                    withAnimation(.easeInOut(duration: 0.25)) {
                        showDeveloperSettings.toggle()
                        resetConnectionDraft()
                    }
                } label: {
                    HStack {
                        Text("Developer")
                            .font(.subheadline)
                            .foregroundStyle(.arTextMuted)
                        Spacer()
                        Image(systemName: showDeveloperSettings ? "chevron.down" : "chevron.right")
                            .font(.caption2)
                            .foregroundStyle(.arTextMuted)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 12)
                }
                .buttonStyle(.plain)

                if showDeveloperSettings {
                    SectionDivider()

                    VStack(alignment: .leading, spacing: 12) {
                        NavigationLink {
                            MemoryFilesView()
                                .environmentObject(settings)
                        } label: {
                            developerRow(
                                title: "Memory Files",
                                subtitle: "View backend markdown files",
                                icon: "doc.text.magnifyingglass",
                                trailing: "Open"
                            )
                        }
                        .buttonStyle(.plain)

                        NavigationLink {
                            MemorySnapshotsView()
                                .environmentObject(settings)
                                .environmentObject(coach)
                        } label: {
                            developerRow(
                                title: "Memory Snapshots",
                                subtitle: "Save and restore the coach state",
                                icon: "clock.arrow.circlepath",
                                trailing: "Open"
                            )
                        }
                        .buttonStyle(.plain)

                        Toggle(isOn: $settings.autoSnapshotOnStop) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Snapshot on Stop")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.arTextPrimary)
                                Text("Beta safety net. Keeps only the last 10 snapshots.")
                                    .font(.caption2)
                                    .foregroundStyle(.arTextMuted)
                            }
                        }
                        .tint(.arAccent)
                        .padding(.vertical, 12)

                        Button {
                            Task { await copyDiagnostics() }
                        } label: {
                            developerRow(
                                title: "Copy Diagnostics",
                                subtitle: diagnosticsStatus,
                                icon: "stethoscope",
                                trailing: "Copy"
                            )
                        }
                        .buttonStyle(.plain)
                        .disabled(isCopyingDiagnostics)

                        VStack(alignment: .leading, spacing: 4) {
                            Text("Server URL")
                                .font(.caption)
                                .foregroundStyle(.arTextMuted)
                            TextField("https://api.antirot.org", text: $serverDraft)
                                .textContentType(.URL)
                                .keyboardType(.URL)
                                .textInputAutocapitalization(.never)
                                .font(.subheadline)
                                .foregroundStyle(.arTextPrimary)
                                .padding(10)
                                .background(Color.arDeepBg.opacity(0.56))
                                .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 4).stroke(Color.arBorder, lineWidth: 1))
                        }

                        VStack(alignment: .leading, spacing: 4) {
                            Text("API Token")
                                .font(.caption)
                                .foregroundStyle(.arTextMuted)
                            SecureField("API token", text: $tokenDraft)
                                .font(.subheadline)
                                .foregroundStyle(.arTextPrimary)
                                .padding(10)
                                .background(Color.arDeepBg.opacity(0.56))
                                .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 4).stroke(Color.arBorder, lineWidth: 1))
                        }

                        Text("Changing the server or token requires registration again. The current token won’t transfer to another server.")
                            .font(.caption)
                            .foregroundStyle(.arTextMuted)
                        if let connectionError {
                            Text(connectionError).foregroundStyle(.arDanger)
                        }
                        Button("Save connection") {
                            do {
                                try settings.applyConnection(server: serverDraft, token: tokenDraft)
                                resetConnectionDraft()
                                if !settings.registered {
                                    alarmCenter.lastMessage = settings.statusMessage
                                    alarmCenter.lastErrorDetails = nil
                                }
                            } catch {
                                connectionError = error.localizedDescription
                            }
                        }
                        .buttonStyle(AntirotGhostButtonStyle())
                    }
                    .padding(14)
                    .transition(.opacity.combined(with: .move(edge: .top)))
                }
            }
            .overlay(alignment: .top) { Rectangle().fill(Color.arBorder).frame(height: 1) }
            .overlay(alignment: .bottom) { Rectangle().fill(Color.arBorder).frame(height: 1) }
        }
        .onChange(of: settings.serverURL) { resetDiagnostics() }
        .onChange(of: settings.apiToken) { resetDiagnostics() }
        .alert("Full Error", isPresented: $showFullError) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(alarmCenter.lastErrorDetails ?? "No error details.")
        }
        .task {
            screenTimeMessage = ScreenTimeCenter.authorizationLabel()
        }
        .sheet(isPresented: $showDiagnosticsPreview) {
            NavigationStack {
                ScrollView(.vertical, showsIndicators: true) {
                    Text(diagnosticsPreview)
                        .font(.system(size: 13, design: .monospaced))
                        .foregroundStyle(.arTextPrimary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .textSelection(.enabled)
                        .padding(18)
                }
                .background(Color.arBg)
                .navigationTitle("Diagnostics")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Copy") {
                            UIPasteboard.general.string = diagnosticsPreview
                            diagnosticsStatus = "Copied diagnostics again."
                        }
                    }
                }
            }
        }
    }

    // MARK: - Components

    @ViewBuilder
    private func permissionDot(
        label: String,
        status: String,
        color: Color,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            VStack(spacing: 6) {
                StatusDot(color: color, animated: false)
                Text(label)
                    .font(.caption2)
                    .foregroundStyle(.arTextPrimary)
                Text(status)
                    .font(.caption2)
                    .foregroundStyle(.arTextSecondary)
                    .multilineTextAlignment(.center)
            }
            .frame(maxWidth: .infinity, minHeight: 54)
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(label)
        .accessibilityValue(status)
    }

    private func infoRow(label: String, value: String) -> some View {
        HStack {
            Text(label)
                .font(.subheadline)
                .foregroundStyle(.arTextMuted)
            Spacer()
            Text(value)
                .font(.caption.monospaced())
                .foregroundStyle(.arTextSecondary)
                .lineLimit(1)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
    }

    private var permissionLayout: AnyLayout {
        dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: 8))
            : AnyLayout(HStackLayout(spacing: 8))
    }

    private func settingsDestinationRow(title: String, icon: String) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon)
                .foregroundStyle(.arAccent)
                .frame(width: 24)
            Text(title)
                .font(.headline)
                .foregroundStyle(.arTextPrimary)
            Spacer()
            Image(systemName: "chevron.right")
                .font(.caption.weight(.bold))
                .foregroundStyle(.arTextMuted)
        }
        .padding(.vertical, 14)
    }

    private func developerRow(title: String, subtitle: String, icon: String, trailing: String) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(.arTextSecondary)
                .frame(width: 22)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.arTextPrimary)
                Text(subtitle)
                    .font(.caption2)
                    .foregroundStyle(.arTextMuted)
                    .lineLimit(2)
            }
            Spacer()
            Text(trailing)
                .font(.caption.weight(.semibold))
                .foregroundStyle(.arTextSecondary)
        }
        .padding(12)
        .overlay(alignment: .bottom) {
            Rectangle().fill(Color.arBorder).frame(height: 1)
        }
    }

    // MARK: - Helpers

    private var notificationStatusColor: Color {
        switch alarmCenter.notificationStatus {
        case .authorized:
            return .arSuccess
        case .provisional:
            return .arWarning
        default:
            return .arDanger
        }
    }

    private var notificationStatusLabel: String {
        switch alarmCenter.notificationStatus {
        case .authorized: return "Authorized"
        case .provisional: return "Provisional"
        default: return "Needs attention"
        }
    }

    private var alarmKitStatusLabel: String {
        let status = alarmCenter.alarmKitStatus.lowercased()
        if status.contains("authorized") { return "Authorized" }
        if status.contains("denied") { return "Denied" }
        if status.contains("notdetermined") || status == "unknown" { return "Not requested" }
        if status.contains("unavailable") { return "Unavailable" }
        return "Unknown"
    }

    private var screenTimeStatusColor: Color {
        if ScreenTimeCenter.isAuthorized(screenTimeMessage) {
            return .arSuccess
        } else if screenTimeMessage == "Not requested" {
            return .arWarning
        } else {
            return .arDanger
        }
    }

    private var screenTimeStatusLabel: String {
        if ScreenTimeCenter.isAuthorized(screenTimeMessage) {
            return "Authorized"
        } else if screenTimeMessage == "Not requested" {
            return "Not requested"
        } else {
            return "Needs attention"
        }
    }

    private func resetBackendSession() {
        coach.endSession()
        settings.resetBackendSession()
        alarmCenter.lastMessage = "Logged out. Sign in again when you're ready."
        alarmCenter.lastErrorDetails = nil
    }

    private func resetConnectionDraft() {
        serverDraft = showDeveloperSettings ? settings.serverURL : ""
        tokenDraft = showDeveloperSettings ? settings.apiToken : ""
        connectionError = nil
    }

    private func resetDiagnostics() {
        resetConnectionDraft()
        memorySnapshotCache = [:]
        diagnosticsPreview = ""
        showDiagnosticsPreview = false
        diagnosticsStatus = "Copies the last 3 exchanges and changed files."
    }

    private func copyDiagnostics() async {
        guard !isCopyingDiagnostics, coach.isSessionActive else { return }
        isCopyingDiagnostics = true
        defer { isCopyingDiagnostics = false }
        let sessionClient = client
        let deviceId = settings.deviceId
        @MainActor func isCurrent() -> Bool {
            coach.isSessionActive && settings.deviceId == deviceId
                && settings.baseURL == sessionClient.baseURL && settings.apiToken == sessionClient.apiToken
        }
        diagnosticsStatus = "Loading markdown snapshots..."
        let now = Date()
        let events = DiagnosticsReporter.reportEvents(from: coach.diagnosticEvents, now: now)
        var snapshots: [DiagnosticMemorySnapshot] = []
        for key in DiagnosticsReporter.memoryKeys {
            let previous = memorySnapshotCache[key]
            do {
                let response = try await sessionClient.fetchMemory(key: key)
                snapshots.append(DiagnosticMemorySnapshot(
                    key: key, previous: previous, content: response.content, error: nil
                ))
            } catch {
                snapshots.append(DiagnosticMemorySnapshot(
                    key: key, previous: previous, content: nil, error: error.localizedDescription
                ))
            }
            guard isCurrent() else { return }
        }
        for snapshot in snapshots {
            if let content = snapshot.content { memorySnapshotCache[snapshot.key] = content }
        }
        let reportMarkdown = DiagnosticsReporter.buildMarkdown(
            messages: coach.messages,
            events: events,
            memorySnapshots: snapshots,
            runtimeState: coach.runtimeState,
            statusText: coach.statusText,
            deviceId: deviceId,
            now: now
        )

        UIPasteboard.general.string = reportMarkdown
        diagnosticsPreview = reportMarkdown
        showDiagnosticsPreview = true
        diagnosticsStatus = "Copied. Saving report..."

        let windowStart = events.map(\.at).min() ?? now.addingTimeInterval(-30 * 60)
        do {
            let response = try await sessionClient.createReport(CreateReportRequest(
                deviceId: deviceId,
                title: "iOS diagnostics report",
                windowStart: windowStart,
                windowEnd: now,
                reportMarkdown: reportMarkdown,
                events: events
            ))
            guard isCurrent() else { return }
            diagnosticsStatus = "Copied and saved: \(String(response.reportId.prefix(8)))"
            coach.recordDiagnosticEvent(
                kind: "diagnostics.saved",
                summary: "Diagnostics copied and saved.",
                detail: response.reportId
            )
        } catch {
            guard isCurrent() else { return }
            diagnosticsStatus = "Copied. Save failed."
            coach.recordDiagnosticEvent(
                kind: "diagnostics.save_failed",
                summary: "Diagnostics copied but backend save failed.",
                detail: error.localizedDescription
            )
        }
    }
}

#Preview {
    SettingsView()
        .padding(.horizontal, 24)
        .background(Color.arBg)
        .environmentObject(SettingsStore())
        .environmentObject(AlarmCenter())
        .environmentObject(CoachViewModel())
        .environmentObject(TaskCompletionAction())
}
