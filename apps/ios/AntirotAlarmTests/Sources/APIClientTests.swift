import XCTest
@testable import Antirot

final class APIClientTests: XCTestCase {
    func testUnconfirmedAlarmCancellationSurvivesRestartAndStaysDeviceScoped() throws {
        let suite = "alarm-tests-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let first = PendingAlarmAdapters(deviceId: "one", defaults: defaults)
        first.record("notification:lost", for: "old")
        first.record("alarmkit:other", for: "new")
        let restarted = PendingAlarmAdapters(deviceId: "one", defaults: defaults)
        let cancelled = AlarmCancellationTombstone(seriesId: "old", localAlarmIds: ["notification:confirmed"])
        XCTAssertEqual(restarted.cancellationIds(for: cancelled), ["notification:lost", "notification:confirmed"])
        let other = PendingAlarmAdapters(deviceId: "two", defaults: defaults)
        XCTAssertEqual(other.cancellationIds(for: cancelled), ["notification:confirmed"])
        restarted.remove(restarted.cancellationIds(for: cancelled))
        XCTAssertEqual(first.cancellationIds(for: cancelled), ["notification:confirmed"])
        XCTAssertEqual(first.cancellationIds(for: .init(seriesId: "new", localAlarmIds: [])), ["alarmkit:other"])
    }

    @MainActor
    func testConcurrentPollsFinishInOrderAcrossSuspensions() async {
        let queue = AlarmPollQueue()
        var events: [String] = []
        let leased = expectation(description: "First poll started")
        let queued = expectation(description: "Second poll submitted")
        let finished = expectation(description: "Both polls finished")
        finished.expectedFulfillmentCount = 2
        let gate = AsyncStream<Void>.makeStream()
        Task {
            await queue.run {
                events.append("lease")
                leased.fulfill()
                for await _ in gate.stream { break }
                events.append("schedule")
            }
            finished.fulfill()
        }
        await fulfillment(of: [leased], timeout: 2)
        Task {
            queued.fulfill()
            await queue.run { events.append("cancel") }
            finished.fulfill()
        }
        await fulfillment(of: [queued], timeout: 2)
        gate.continuation.finish()
        await fulfillment(of: [finished], timeout: 2)
        XCTAssertEqual(events, ["lease", "schedule", "cancel"])
    }

    func testEndpointURLJoinsLeadingSlashPath() throws {
        let url = try APIClient.endpointURL(
            baseURL: URL(string: "https://api.antirot.org")!,
            path: "/v1/auth/google"
        )

        XCTAssertEqual(url.absoluteString, "https://api.antirot.org/v1/auth/google")
    }

    func testEndpointURLJoinsBasePathAndRoute() throws {
        let url = try APIClient.endpointURL(
            baseURL: URL(string: "https://api.antirot.org/api")!,
            path: "/v1/health"
        )

        XCTAssertEqual(url.absoluteString, "https://api.antirot.org/api/v1/health")
    }

    func testDecoderAcceptsBackendTimestampsWithAndWithoutFractionalSeconds() throws {
        let json = Data(#"["2026-07-05T08:00:00Z", "2026-07-05T08:00:00.123456Z"]"#.utf8)
        let dates = try JSONDecoder.antirot.decode([Date].self, from: json)

        XCTAssertEqual(dates[1].timeIntervalSince(dates[0]), 0.123456, accuracy: 0.000001)
    }

    func testTransportErrorIncludesActionableDetails() {
        let error = APIClient.APIError.transportFailed(
            url: "https://api.antirot.org/v1/auth/google",
            underlying: "Could not connect to the server. | NSURLErrorDomain -1004 | URLError -1004"
        )

        XCTAssertEqual(error.shortMessage, "Backend network check failed")
        XCTAssertTrue(error.localizedDescription.contains("before an HTTP response"))
        XCTAssertTrue(error.localizedDescription.contains("NSURLErrorDomain -1004"))
        XCTAssertTrue(error.recoverySuggestion?.contains("/v1/health") == true)
    }

    func testTransportTimeoutExplainsBackendWait() {
        let description = APIClient.transportFailureDescription(URLError(.timedOut))
        XCTAssertTrue(description.contains("timed out before the backend replied"))
        XCTAssertTrue(description.contains("URLError -1001"))

        let error = APIClient.APIError.transportFailed(
            url: "https://api.antirot.org/v1/chat",
            underlying: description
        )

        XCTAssertTrue(error.localizedDescription.contains("timed out before the backend replied"))
        XCTAssertTrue(error.localizedDescription.contains("/v1/chat"))
        XCTAssertTrue(error.localizedDescription.contains("URLError -1001"))
    }
}
