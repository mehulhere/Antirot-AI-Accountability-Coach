import Foundation
import UIKit
import UserNotifications

// Separate centers serve APNs, alarm actions and the foreground. MainActor alone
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

    private static let pollQueue = AlarmPollQueue()
    private var settings: SettingsStore?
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

    func registerDevice() async {
        guard let settings else { return }
        let client = APIClient(baseURL: settings.baseURL, apiToken: settings.apiToken)
        do {
            let response = try await client.registerDevice(DeviceRegistrationRequest(
                deviceId: settings.deviceId,
                platform: "ios",
                appVersion: Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0.1.0",
                notificationCapability: notificationCapability,
                usageCapability: await ScreenTimeCenter.currentCapability(),
                pushProvider: settings.pushToken.isEmpty ? nil : "apns",
                pushToken: settings.pushToken.isEmpty ? nil : settings.pushToken
            ))
            if let deviceToken = response.deviceToken {
                settings.apiToken = deviceToken
            }
            settings.registered = response.ok
            settings.statusMessage = response.message ?? "Registered as \(response.deviceId)"
            lastMessage = settings.statusMessage
            lastErrorDetails = nil
        } catch {
            settings.statusMessage = "Registration failed"
            lastMessage = settings.statusMessage
            recordError("Registration failed", error)
        }
    }

    func pollPendingAlarms() async {
        guard let settings, !settings.apiToken.isEmpty else { return }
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
                for alarm in response.alarms.sorted(by: { $0.fireAt < $1.fireAt }) {
                    guard current() else { return }
                    guard canSchedule, let deliveryToken = alarm.deliveryToken else {
                        failures += 1
                        continue
                    }
                    do {
                        let localAlarmId = try await schedule(alarm)
                        guard current() else {
                            _ = await cancelLocalAlarm(localAlarmId)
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
                _ = try await client.reconcileAlarms(AlarmReconcileRequest(
                    deviceId: deviceId,
                    scheduled: confirmations,
                    cancelledSeriesIds: cancelled.confirmedSeriesIds
                ))
                pending.remove(Set(confirmations.map(\.localAlarmId)))
                guard current() else { return }
                if failures == 0 && !canSchedule {
                    lastMessage = "Allow alarms or notifications to schedule reminders."
                    lastErrorDetails = nil
                } else if failures == 0 {
                    lastMessage = confirmations.isEmpty ? "Alarms reconciled" : "Scheduled \(confirmations.count) alarm(s)"
                    lastErrorDetails = nil
                } else {
                    lastMessage = "Some alarms could not be updated. Reconciliation will retry."
                    lastErrorDetails = "🔴 FALLBACK: partial alarm reconciliation - Reason: \(failures) local updates failed - Impact: only successful changes were confirmed"
                }
            } catch {
                if current() { recordError("Poll failed", error) }
            }
        }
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
                scheduledAlarms.removeAll { $0.seriesId == tombstone.seriesId }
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

    func scheduleTestAlarm(severity: AlarmJob.Severity) async {
        do {
            _ = try await schedule(.test(severity: severity))
        } catch {
            recordError("Test alarm failed", error)
        }
    }

    func schedule(_ alarm: AlarmJob) async throws -> String {
        if let localAdapterId = localAdapterIds[alarm.id] {
            return localAdapterId
        }

        let soundChoice = alarmSoundChoice(for: alarm.severity)
        let soundName = soundChoice.name
        let scheduledWithAlarmKit = try await AlarmKitCenter.schedule(alarm, soundName: soundName)
        if scheduledWithAlarmKit {
            scheduledAlarms.append(alarm)
            let widgetUpdated = writeCurrentTaskSnapshot(for: alarm)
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
        content.categoryIdentifier = AlarmNotificationActions.categoryIdentifier
        content.userInfo = ["alarmId": alarm.id]

        let delay = max(1, alarm.fireAt.timeIntervalSinceNow)
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: delay, repeats: false)
        let request = UNNotificationRequest(identifier: alarm.id, content: content, trigger: trigger)
        try await UNUserNotificationCenter.current().add(request)
        scheduledAlarms.append(alarm)
        let localAdapterId = "notification:\(alarm.id)"
        localAdapterIds[alarm.id] = localAdapterId
        let widgetUpdated = writeCurrentTaskSnapshot(for: alarm)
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
