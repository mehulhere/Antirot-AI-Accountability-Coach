import Foundation
import WidgetKit

public struct CurrentTaskSnapshot: Codable, Equatable {
    public var title: String
    public var subtitle: String
    public var mode: String
    public var updatedAt: Date
    public var dueAt: Date?
    public var seriesId: String?

    public init(
        title: String,
        subtitle: String,
        mode: String,
        updatedAt: Date = Date(),
        dueAt: Date? = nil,
        seriesId: String? = nil
    ) {
        self.title = title
        self.subtitle = subtitle
        self.mode = mode
        self.updatedAt = updatedAt
        self.dueAt = dueAt
        self.seriesId = seriesId
    }

    public static var empty: CurrentTaskSnapshot {
        CurrentTaskSnapshot(
            title: "No active task",
            subtitle: "Open Antirot when you are ready to work.",
            mode: "idle"
        )
    }
}

public enum SharedTaskStore {
    public static let appGroupId = "group.com.mehulhere.antirot"
    @TaskLocal static var testSuiteName: String?
    private static let currentTaskKey = "currentTaskSnapshot"

    public static func read() -> CurrentTaskSnapshot {
        guard
            let defaults = UserDefaults(suiteName: testSuiteName ?? appGroupId),
            let data = defaults.data(forKey: currentTaskKey),
            let snapshot = try? JSONDecoder().decode(CurrentTaskSnapshot.self, from: data)
        else {
            return .empty
        }
        return snapshot
    }

    public static func write(_ snapshot: CurrentTaskSnapshot) -> Bool {
        guard
            let defaults = UserDefaults(suiteName: testSuiteName ?? appGroupId),
            let data = try? JSONEncoder().encode(snapshot)
        else {
            return false
        }
        defaults.set(data, forKey: currentTaskKey)
        if testSuiteName == nil, #available(iOS 14.0, *) {
            WidgetCenter.shared.reloadTimelines(ofKind: "AntirotCurrentTaskWidget")
        }
        return true
    }

    public static func clearCancelledSeries(_ seriesIds: [String]) {
        guard !seriesIds.isEmpty else { return }
        let snapshot = read()
        if snapshot.seriesId.map({ seriesIds.contains($0) }) ?? (snapshot.mode != "idle") {
            _ = write(.empty)
        }
    }

    public static func canAccessAppGroup() -> Bool {
        UserDefaults(suiteName: appGroupId) != nil
    }
}
