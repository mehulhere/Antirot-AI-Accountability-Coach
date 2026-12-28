import Foundation
import UIKit
import UserNotifications

// APNs, alarm actions and the foreground share a center. MainActor alone
// still permits a second fetch while a previous poll awaits the OS or server.
@MainActor
final class AlarmPollQueue {
    private var previous: Task<Void, Never>?

    func run(_ operation: @escaping @MainActor () async -> Void) async {
        let earlier = previous
        let task = Task {
            await earlier?.value
            await operation()
        }
        previous = task
        await task.value
    }
}

// The server cannot include a local ID in a tombstone until confirmation arrives.
// Retain just the adapter IDs for that gap, including across a process restart.
struct PendingAlarmAdapters {
    private let defaults: UserDefaults
    private let key: String

    init(deviceId: String, defaults: UserDefaults = .standard) {
        self.defaults = defaults
        key = "pendingAlarmAdapters:" + deviceId
    }

    private var series: [String: [String]] {
        defaults.dictionary(forKey: key) as? [String: [String]] ?? [:]
    }

    func record(_ localId: String, for seriesId: String) {
        var saved = series
        if saved[seriesId]?.contains(localId) == true { return }
        saved[seriesId, default: []].append(localId)
        defaults.set(saved, forKey: key)
    }

    var allIds: Set<String> { Set(series.values.flatMap { $0 }) }

    func adapterIds(for alarm: AlarmJob) -> Set<String> {
        let candidates = ["alarmkit:" + alarm.id, "notification:" + alarm.id]
        return Set(series[alarm.seriesId] ?? []).intersection(candidates)
    }

    func cancellationIds(for tombstone: AlarmCancellationTombstone) -> Set<String> {
        Set(tombstone.localAlarmIds + (series[tombstone.seriesId] ?? []))
    }

    func remove(_ localIds: Set<String>) {
        guard !localIds.isEmpty else { return }
        let remaining = series.mapValues { $0.filter { !localIds.contains($0) } }.filter { !$0.value.isEmpty }
        defaults.set(remaining, forKey: key)
    }
}

@MainActor
final class AlarmCenter: ObservableObject {
    @Published var notificationStatus: UNAuthorizationStatus = .notDetermined
    @Published var alarmKitStatus: String = "unknown"
    @Published var scheduledAlarms: [AlarmJob] = []
    @Published var lastMessage: String = "No alarms scheduled"
    @Published var lastErrorDetails: String?

    static let appSettings = SettingsStore()
    static let shared: AlarmCenter = {
        let center = AlarmCenter()
        center.settings = appSettings
        return center
    }()

    private static let pollQueue = AlarmPollQueue()
    private var settings: SettingsStore?
    private var widgetWriteFailures = Set<String>()
    private var localAdapterIds: [String: String] = [:]

    var nextReminderAlarms: [AlarmJob] {
        var nextByReminder: [String: AlarmJob] = [:]
        for alarm in scheduledAlarms {
            let key = reminderKey(for: alarm)
            if let current = nextByReminder[key], current.fireAt <= alarm.fireAt {
                continue
            }
            nextByReminder[key] = alarm
        }
        return nextByReminder.values.sorted { $0.fireAt < $1.fireAt }
    }

    func configure(settings: SettingsStore) async {
        self.settings = settings
        await refreshAuthorizationStatus()
        alarmKitStatus = AlarmKitCenter.authorizationLabel()
        RemoteNotificationRegistrar.register()
    }

    func requestNotificationPermission() async {
        do {
            let granted = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .badge, .sound])
            await refreshAuthorizationStatus()
            if granted {
                RemoteNotificationRegistrar.register()
            }
            lastMessage = granted ? "Notification permission granted" : "Notification permission denied"
            if granted { await pollPendingAlarms() }
        } catch {
            recordError("Notification permission failed", error)
        }
    }

    func requestAlarmKitPermission() async {
        alarmKitStatus = await AlarmKitCenter.requestAuthorization()
        lastMessage = alarmKitStatus
        if AlarmKitCenter.canSchedule { await pollPendingAlarms() }
    }

    func registerDevice(remotePush: Bool = false) async {
        guard let settings else { return }
        let deviceId = settings.deviceId
        let client = APIClient(baseURL: settings.baseURL, apiToken: settings.apiToken)
        func current() -> Bool {
            settings.deviceId == deviceId && settings.isCurrentDevice(deviceId) &&
                settings.apiToken == client.apiToken && settings.baseURL == client.baseURL
        }
        let pushToken = remotePush ? PushTokenStore.currentToken() : settings.pushToken
        let usage = await ScreenTimeCenter.currentCapability()
        guard current() else { return }
        do {
            let response = try await client.registerDevice(DeviceRegistrationRequest(
                deviceId: deviceId,
                platform: "ios",
                appVersion: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0.1.0",
                notificationCapability: remotePush ? "remote_notification" : notificationCapability,
                usageCapability: usage,
                pushProvider: pushToken.isEmpty ? nil : "apns",
                pushToken: pushToken.isEmpty ? nil : pushToken
            ))
            guard current(), response.deviceId == deviceId else { return }
            try settings.completeRegistration(ok: response.ok, token: response.deviceToken, message: response.message)
            guard !remotePush else { return }
            lastMessage = settings.statusMessage
            lastErrorDetails = nil
        } catch {
            guard current() else { return }
            if remotePush && !(error is SettingsStore.SessionError) {
                print("🔴 FALLBACK: APNs token backend registration failed - Reason: \(error.localizedDescription) - Impact: backend wake pushes may not reach this device until next manual registration")
                return
            }
            settings.statusMessage = (error as? SettingsStore.SessionError)?.localizedDescription ?? "Registration failed"
            recordError(settings.statusMessage, error)
        }
    }

    @discardableResult
    func pollPendingAlarms() async -> UIBackgroundFetchResult {
        guard let settings, !settings.apiToken.isEmpty else { return .noData }
        var result = UIBackgroundFetchResult.noData
        let deviceId = settings.deviceId
        let token = settings.apiToken
        let server = settings.baseURL
        await Self.pollQueue.run { [self] in
            let current = { settings.deviceId == deviceId && settings.apiToken == token &&
                settings.baseURL == server && settings.isCurrentDevice(deviceId) }
            guard current() else { return }
            let client = APIClient(baseURL: server, apiToken: token)
            let pending = PendingAlarmAdapters(deviceId: deviceId)
            do {
                await refreshAuthorizationStatus()
                guard current() else { return }
                let canSchedule = AlarmKitCenter.canSchedule || notificationCapability != "none"
                let response = try await client.fetchPendingAlarms(
                    deviceId: deviceId, cancellationsOnly: !canSchedule
                )
                guard current() else { return }
                let cancelled = await cancelObsoleteSeries(response.cancellations, pending: pending)
                var confirmations: [ScheduledAlarmConfirmation] = []
                var failures = cancelled.failedLocalIds.count
                var warnings = Set<String>()
                for alarm in response.alarms.sorted(by: { $0.fireAt < $1.fireAt }) {
                    guard current() else { return }
                    guard canSchedule, let deliveryToken = alarm.deliveryToken else {
                        failures += 1
                        continue
                    }
                    do {
                        let localAlarmId = try await schedule(alarm, pending: pending)
                        if localAlarmId.hasPrefix("notification:") {
                            warnings.insert("AlarmKit unavailable. Using notifications.")
                        }
                        if widgetWriteFailures.contains(alarm.id) {
                            warnings.insert("Widget app-group storage unavailable.")
                        }
                        guard current() else {
                            _ = await cancelLocalAlarm(localAlarmId)
                            forgetSchedule(alarm.id)
                            SharedTaskStore.clearCancelledSeries([alarm.seriesId])
                            return
                        }
                        pending.record(localAlarmId, for: alarm.seriesId)
                        confirmations.append(ScheduledAlarmConfirmation(
                            alarmId: alarm.id, deliveryToken: deliveryToken, localAlarmId: localAlarmId
                        ))
                    } catch {
                        failures += 1
                    }
                }
                guard current() else { return }
                let responseCounts = try await client.reconcileAlarms(AlarmReconcileRequest(
                    deviceId: deviceId,
                    scheduled: confirmations,
                    cancelledSeriesIds: cancelled.confirmedSeriesIds
                ))
                pending.remove(Set(confirmations.map(\.localAlarmId)))
                guard current() else { return }
                if failures > 0 {
                    result = .failed
                } else if responseCounts.scheduledCount > 0 || responseCounts.cancellationCount > 0 {
                    result = .newData
                }
                if failures == 0 && !canSchedule {
                    lastMessage = "Allow alarms or notifications to schedule reminders."
                    lastErrorDetails = nil
                } else if failures == 0 {
                    lastMessage = confirmations.isEmpty ? "Alarms reconciled" : "Scheduled \(confirmations.count) alarm(s)"
                    if !warnings.isEmpty { lastMessage += ". " + warnings.sorted().joined(separator: " ") }
                    lastErrorDetails = nil
                } else {
                    lastMessage = "Some alarms could not be updated. Reconciliation will retry."
                    lastErrorDetails = "🔴 FALLBACK: partial alarm reconciliation - Reason: \(failures) local updates failed - Impact: only successful changes were confirmed"
                }
            } catch {
                if current() {
                    result = .failed
                    recordError("Poll failed", error)
                }
            }
        }
        return result
    }

    func reconcileAlarms() async {
        await pollPendingAlarms()
    }

    private func cancelObsoleteSeries(
        _ tombstones: [AlarmCancellationTombstone], pending: PendingAlarmAdapters
    ) async -> CancellationResult {
        var confirmedSeriesIds: [String] = []
        var failedLocalIds: [String] = []
        for tombstone in tombstones {
            var succeeded = true
            let ids = pending.cancellationIds(for: tombstone)
            for localAlarmId in ids {
                if !(await cancelLocalAlarm(localAlarmId)) {
                    succeeded = false
                    failedLocalIds.append(localAlarmId)
                }
            }
            if succeeded {
                pending.remove(ids)
                confirmedSeriesIds.append(tombstone.seriesId)
                for alarm in scheduledAlarms where alarm.seriesId == tombstone.seriesId {
                    forgetSchedule(alarm.id)
                }
                localAdapterIds = localAdapterIds.filter { _, localAdapterId in
                    !ids.contains(localAdapterId)
                }
            }
        }
        SharedTaskStore.clearCancelledSeries(confirmedSeriesIds)
        return CancellationResult(
            confirmedSeriesIds: confirmedSeriesIds,
            failedLocalIds: failedLocalIds
        )
    }

    private func cancelLocalAlarm(_ localAlarmId: String) async -> Bool {
        if localAlarmId.hasPrefix("alarmkit:") {
            return await AlarmKitCenter.cancel(
                alarmId: String(localAlarmId.dropFirst("alarmkit:".count))
            )
        }
        if localAlarmId.hasPrefix("notification:") {
            let alarmId = String(localAlarmId.dropFirst("notification:".count))
            UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: [alarmId])
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [alarmId])
            return true
        }
        return false
    }

    private func forgetSchedule(_ id: String) {
        localAdapterIds.removeValue(forKey: id)
        widgetWriteFailures.remove(id)
        scheduledAlarms.removeAll { $0.id == id }
    }

    func retireDevice(_ deviceId: String) {
        let pending = PendingAlarmAdapters(deviceId: deviceId)
        let ids = Set(localAdapterIds.values).union(pending.allIds)
        localAdapterIds.removeAll()
        widgetWriteFailures.removeAll()
        scheduledAlarms.removeAll()
        Task {
            await Self.pollQueue.run { [self] in
                for id in ids {
                    if await cancelLocalAlarm(id) { pending.remove([id]) }
                }
            }
        }
    }

    func scheduleTestAlarm(severity: AlarmJob.Severity) async {
        let owner = settings?.deviceId
        do {
            _ = try await schedule(.test(severity: severity))
            guard owner == settings?.deviceId else { return }
            lastErrorDetails = nil
        } catch {
            guard owner == settings?.deviceId else { return }
            recordError("Test alarm failed", error)
            lastMessage = "Test alarm failed: \(error.localizedDescription)"
        }
    }

    func schedule(_ alarm: AlarmJob, pending: PendingAlarmAdapters? = nil) async throws -> String {
        var existing = pending?.adapterIds(for: alarm) ?? []
        if let localAdapterId = localAdapterIds[alarm.id] {
            if let cached = scheduledAlarms.first(where: { $0.id == alarm.id }),
               cached.matchesSchedule(alarm), existing.isSubset(of: [localAdapterId]) {
                return localAdapterId
            }
            existing.insert(localAdapterId)
        }
        let owner = settings?.deviceId
        for id in existing {
            guard await cancelLocalAlarm(id) else { throw AlarmScheduleError.replacementFailed }
            pending?.remove([id])
            if localAdapterIds[alarm.id] == id {
                forgetSchedule(alarm.id)
            }
        }

        guard owner == settings?.deviceId else { throw CancellationError() }
        let soundChoice = alarmSoundChoice(for: alarm.severity)
        let soundName = soundChoice.name
        let scheduledWithAlarmKit = try await AlarmKitCenter.schedule(alarm, soundName: soundName)
        if scheduledWithAlarmKit {
            guard owner == settings?.deviceId else {
                _ = await AlarmKitCenter.cancel(alarm)
                throw CancellationError()
            }
            scheduledAlarms.append(alarm)
            let widgetUpdated = writeCurrentTaskSnapshot(for: alarm)
            if !widgetUpdated { widgetWriteFailures.insert(alarm.id) }
            alarmKitStatus = AlarmKitCenter.authorizationLabel()
            let soundMessage = "Real AlarmKit alarm scheduled with \(soundChoice.label)"
            lastMessage = widgetUpdated ? soundMessage : "\(soundMessage). Widget app-group storage unavailable."
            let localAdapterId = "alarmkit:\(alarm.id)"
            localAdapterIds[alarm.id] = localAdapterId
            return localAdapterId
        }

        let content = UNMutableNotificationContent()
        content.title = alarm.title
        content.body = alarm.message
        content.sound = UNNotificationSound(named: UNNotificationSoundName(rawValue: soundName))
        if !alarm.isLocalTest { content.categoryIdentifier = AlarmNotificationActions.categoryIdentifier }
        content.userInfo = ["alarmId": alarm.id]

        let delay = max(1, alarm.fireAt.timeIntervalSinceNow)
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: delay, repeats: false)
        let request = UNNotificationRequest(identifier: alarm.id, content: content, trigger: trigger)
        try await UNUserNotificationCenter.current().add(request)
        guard owner == settings?.deviceId else {
            _ = await cancelLocalAlarm("notification:" + alarm.id)
            throw CancellationError()
        }
        scheduledAlarms.append(alarm)
        let localAdapterId = "notification:\(alarm.id)"
        localAdapterIds[alarm.id] = localAdapterId
        let widgetUpdated = writeCurrentTaskSnapshot(for: alarm)
        if !widgetUpdated { widgetWriteFailures.insert(alarm.id) }
        let scheduleMessage = "AlarmKit unavailable; scheduled notification fallback with \(soundChoice.label)"
        lastMessage = widgetUpdated ? scheduleMessage : "\(scheduleMessage). Widget app-group storage unavailable."
        return localAdapterId
    }

    func refreshAuthorizationStatus() async {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        notificationStatus = settings.authorizationStatus
    }

    private var notificationCapability: String {
        switch notificationStatus {
        case .authorized, .provisional, .ephemeral:
            settings?.pushToken.isEmpty == false ? "remote_notification" : "notification"
        default:
            "none"
        }
    }

    private func alarmSoundChoice(for severity: AlarmJob.Severity) -> (name: String, label: String) {
        guard let settings else {
            return (bundledSoundName(for: severity), "bundled sound")
        }

        let mode = AlarmSoundMode(storedValue: settings.alarmSoundMode)
        switch mode {
        case .automatic:
            return (bundledSoundName(for: severity), "automatic bundled sound")
        case .bundledNormal:
            return ("antirot-normal.wav", "bundled normal sound")
        case .bundledLoud:
            return ("antirot-loud.wav", "bundled loud sound")
        case .custom:
            if let customName = settings.alarmSoundName.nilIfBlank {
                return (customName, "custom sound")
            }
            return (bundledSoundName(for: severity), "automatic bundled sound because no custom sound is imported")
        }
    }

    private func bundledSoundName(for severity: AlarmJob.Severity) -> String {
        switch severity {
        case .normal:
            "antirot-normal.wav"
        case .loud, .urgent:
            "antirot-loud.wav"
        }
    }

    private func reminderKey(for alarm: AlarmJob) -> String {
        [
            alarm.kind.rawValue,
            alarm.title,
            alarm.message
        ].joined(separator: "|")
    }

    private func writeCurrentTaskSnapshot(for alarm: AlarmJob) -> Bool {
        guard alarm.kind == .sessionAlarm || alarm.kind == .sessionOverdue else { return true }
        let current = SharedTaskStore.read()
        if current.seriesId == alarm.seriesId, let due = current.dueAt, due <= alarm.fireAt {
            return true
        }
        return SharedTaskStore.write(CurrentTaskSnapshot(
            title: "Work session",
            subtitle: "Check in when your session ends.",
            mode: "working",
            dueAt: alarm.fireAt,
            seriesId: alarm.seriesId
        ))
    }

    private func recordError(_ summary: String, _ error: Error) {
        lastMessage = summary
        lastErrorDetails = [
            summary,
            error.localizedDescription,
            String(describing: error)
        ].joined(separator: "\n\n")
    }
}

private enum AlarmScheduleError: Error {
    case replacementFailed
}

extension AlarmJob {
    var isLocalTest: Bool { seriesId == "local-test" && kind == .test && deliveryToken == nil }

    func matchesSchedule(_ other: AlarmJob) -> Bool {
        var previous = self
        previous.deliveryToken = other.deliveryToken
        return previous == other
    }
}

private struct CancellationResult {
    var confirmedSeriesIds: [String]
    var failedLocalIds: [String]
}

private extension String {
    var nilIfBlank: String? {
        let trimmed = trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }
}
