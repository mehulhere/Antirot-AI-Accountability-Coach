import XCTest
@testable import Antirot

final class AlarmAdapterAndCoachReportRecoveryTests: XCTestCase {
    func testAlarmActionEncodesSlashAndLiteralPercentExactlyOnce() throws {
        let path = try APIClient.alarmActionPath(alarmId: "a/b%2Fc", action: "ack")
        let base = try XCTUnwrap(URL(string: "https://example.invalid/base"))
        let url = try APIClient.endpointURL(baseURL: base, path: path)
        XCTAssertEqual(url.absoluteString, "https://example.invalid/base/v1/alarms/a%2Fb%252Fc/ack")
    }

    func testRetryCanReuseScheduleOnlyWhenPayloadIsUnchanged() {
        var original = AlarmJob.test(severity: .normal)
        original.deliveryToken = "lease-one"
        var retry = original
        retry.deliveryToken = "lease-two"
        XCTAssertTrue(original.matchesSchedule(retry))
        retry.fireAt = original.fireAt.addingTimeInterval(300)
        XCTAssertFalse(original.matchesSchedule(retry))
        retry.fireAt = original.fireAt
        retry.message = "Updated"
        XCTAssertFalse(original.matchesSchedule(retry))
    }

    func testPendingAdapterLookupAfterRestartExcludesSiblingJobs() throws {
        let suite = "PendingAdapterLookup-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let job = AlarmJob.test(severity: .normal)
        let first = PendingAlarmAdapters(deviceId: "a", defaults: defaults)
        first.record("notification:" + job.id, for: job.seriesId)
        first.record("alarmkit:sibling", for: job.seriesId)
        first.record("alarmkit:" + job.id, for: "another-series")
        let restarted = PendingAlarmAdapters(deviceId: "a", defaults: defaults)
        XCTAssertEqual(restarted.adapterIds(for: job), ["notification:" + job.id])
        XCTAssertTrue(PendingAlarmAdapters(deviceId: "b", defaults: defaults).adapterIds(for: job).isEmpty)
    }

    func testDuplicateMemoryLinesCountIndividually() {
        XCTAssertEqual(DiagnosticsReporter.summarizeMemoryDiff(previous: "a\na", content: "a"), "+0 / -1 lines, 1 chars")
        XCTAssertEqual(DiagnosticsReporter.summarizeMemoryDiff(previous: "a", content: "a\na"), "+1 / -0 lines, 3 chars")
    }

    func testFailedVoiceClipDoesNotReplacePendingTypedTurn() {
        let exchanges = DiagnosticsReporter.lastExchanges(from: [
            CoachMessage(role: .user, text: "typed"),
            CoachMessage(role: .user, text: "", audioFileURL: URL(fileURLWithPath: "/unused")),
            CoachMessage(role: .system, text: "transcription failed"),
            CoachMessage(role: .coach, text: "reply")
        ])
        XCTAssertEqual(exchanges.map(\.user), ["typed"])
    }

    func testReportExcludesOldAndFutureTurnsEvenWithoutEvents() {
        let now = Date(timeIntervalSince1970: 3600)
        let messages = [-1900, -10, 10].flatMap { offset in
            let date = now.addingTimeInterval(Double(offset))
            return [CoachMessage(role: .user, text: "turn \(offset)", createdAt: date),
                    CoachMessage(role: .coach, text: "reply", createdAt: date)]
        }
        let report = DiagnosticsReporter.buildMarkdown(
            messages: messages, events: [], memorySnapshots: [], runtimeState: "idle",
            statusText: "Ready", deviceId: "example", now: now
        )
        XCTAssertTrue(report.contains("Window: 1970-01-01T00:30:00Z -> 1970-01-01T01:00:00Z"))
        XCTAssertTrue(report.contains("turn -10"))
        XCTAssertFalse(report.contains("turn -1900"))
        XCTAssertFalse(report.contains("turn 10"))
    }
}
