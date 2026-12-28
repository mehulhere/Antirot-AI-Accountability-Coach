import XCTest
@testable import Antirot

@MainActor
final class SettingsStoreTests: XCTestCase {
    final class MemoryTokenStore: SecureTokenStoring, @unchecked Sendable {
        enum Failure: Error { case read, write, clear }
        var failure: Failure?
        var token = ""

        func load() throws -> String {
            if failure == .read { throw Failure.read }
            return token
        }

        func save(_ token: String) throws {
            if failure == .write { throw Failure.write }
            self.token = token
        }

        func clear() throws {
            if failure == .clear { throw Failure.clear }
            token = ""
        }
    }

    func testGeneratedDeviceIdPersistsAcrossStoreInstances() {
        let suiteName = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let firstStore = SettingsStore(defaults: defaults, tokenStore: MemoryTokenStore())
        let secondStore = SettingsStore(defaults: defaults, tokenStore: MemoryTokenStore())

        XCTAssertFalse(firstStore.deviceId.isEmpty)
        XCTAssertEqual(secondStore.deviceId, firstStore.deviceId)
    }

    func testNormalizedServerURLStripsEndpointPath() {
        XCTAssertEqual(
            SettingsStore.normalizedServerURL("https://api.antirot.org/v1/auth/google"),
            "https://api.antirot.org"
        )
    }

    func testNormalizedServerURLRejectsLocalhost() {
        XCTAssertEqual(
            SettingsStore.normalizedServerURL("http://localhost:3000"),
            SettingsStore.defaultServerURL
        )
    }

    func testNormalizedServerURLPreservesRemotePort() {
        XCTAssertEqual(
            SettingsStore.normalizedServerURL("https://api.antirot.org:8443/debug"),
            "https://api.antirot.org:8443"
        )
    }

    func testAutoSnapshotOnStopDefaultsOnAndPersists() {
        let suiteName = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let firstStore = SettingsStore(defaults: defaults, tokenStore: MemoryTokenStore())
        XCTAssertTrue(firstStore.autoSnapshotOnStop)

        firstStore.autoSnapshotOnStop = false
        let secondStore = SettingsStore(defaults: defaults, tokenStore: MemoryTokenStore())
        XCTAssertFalse(secondStore.autoSnapshotOnStop)
    }

    func testLegacyUserDefaultsTokenMigratesToSecureStore() {
        let suiteName = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        let tokenStore = MemoryTokenStore()
        defaults.set("legacy-device-token", forKey: "apiToken")
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = SettingsStore(defaults: defaults, tokenStore: tokenStore)

        XCTAssertEqual(store.apiToken, "legacy-device-token")
        XCTAssertEqual(tokenStore.token, "legacy-device-token")
        XCTAssertNil(defaults.string(forKey: "apiToken"))
    }

    func testRegistrationNeedsUsableCredentials() throws {
        let suite = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let tokens = MemoryTokenStore()
        for blank in ["", " \n"] {
            defaults.set(true, forKey: "registered")
            tokens.token = blank
            let store = SettingsStore(defaults: defaults, tokenStore: tokens)
            XCTAssertFalse(store.registered)
            XCTAssertFalse(defaults.bool(forKey: "registered"))
            XCTAssertTrue(store.apiToken.isEmpty)
            XCTAssertThrowsError(try store.completeRegistration(ok: true, token: nil, message: nil))
            XCTAssertThrowsError(try store.completeRegistration(ok: true, token: blank, message: nil))
        }
    }

    func testUnavailableStorageDefersRestorationWithoutOverwritingEitherSource() {
        let suite = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let tokens = MemoryTokenStore()
        defaults.set(true, forKey: "registered")
        defaults.set("legacy", forKey: "apiToken")
        tokens.token = "current"
        tokens.failure = .read
        let blocked = SettingsStore(defaults: defaults, tokenStore: tokens)
        XCTAssertFalse(blocked.registered)
        XCTAssertTrue(blocked.apiToken.isEmpty)
        XCTAssertEqual(tokens.token, "current")
        XCTAssertEqual(defaults.string(forKey: "apiToken"), "legacy")
        tokens.failure = nil
        let restored = SettingsStore(defaults: defaults, tokenStore: tokens)
        XCTAssertTrue(restored.registered)
        XCTAssertEqual(restored.apiToken, "current")

        tokens.token = ""
        defaults.set("legacy", forKey: "apiToken")
        tokens.failure = .write
        XCTAssertFalse(SettingsStore(defaults: defaults, tokenStore: tokens).registered)
        XCTAssertEqual(defaults.string(forKey: "apiToken"), "legacy")
        tokens.failure = nil
        XCTAssertTrue(SettingsStore(defaults: defaults, tokenStore: tokens).registered)
        XCTAssertEqual(tokens.token, "legacy")
    }

    func testRegistrationPublishesOnlyAfterSecureWrite() throws {
        let suite = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let tokens = MemoryTokenStore()
        let store = SettingsStore(defaults: defaults, tokenStore: tokens)
        tokens.failure = .write
        XCTAssertThrowsError(try store.completeRegistration(ok: true, token: "first", user: "new", message: "Success"))
        XCTAssertFalse(store.registered)
        XCTAssertTrue(store.apiToken.isEmpty)
        XCTAssertNotEqual(store.userId, "new")
        XCTAssertNotEqual(store.statusMessage, "Success")
        tokens.failure = nil
        try store.completeRegistration(ok: true, token: "first", user: "new", message: nil)
        try store.completeRegistration(ok: true, token: nil, message: nil)
        XCTAssertTrue(store.registered)
        XCTAssertEqual(store.userId, "new")
        tokens.failure = .write
        XCTAssertThrowsError(try store.completeRegistration(ok: true, token: "rotation", message: nil))
        XCTAssertFalse(store.registered)
        XCTAssertEqual(store.apiToken, "first")
        XCTAssertFalse(SettingsStore(defaults: defaults, tokenStore: tokens).registered)
        tokens.failure = nil
        XCTAssertThrowsError(try store.completeRegistration(ok: false, token: "rejected", message: "Success"))
        XCTAssertEqual(tokens.token, "first")
    }

    func testFailedLogoutClearCannotRestoreEitherCredential() throws {
        let suite = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let tokens = MemoryTokenStore()
        let store = SettingsStore(defaults: defaults, tokenStore: tokens)
        try store.completeRegistration(ok: true, token: "old", message: nil)
        defaults.set("legacy", forKey: "apiToken")
        tokens.failure = .clear
        store.resetBackendSession()
        XCTAssertTrue(store.apiToken.isEmpty)
        XCTAssertFalse(store.registered)
        XCTAssertNil(defaults.string(forKey: "apiToken"))
        tokens.failure = nil
        let next = SettingsStore(defaults: defaults, tokenStore: tokens)
        XCTAssertTrue(next.apiToken.isEmpty)
        XCTAssertFalse(next.registered)
        try next.completeRegistration(ok: true, token: "fresh", message: nil)
        XCTAssertEqual(SettingsStore(defaults: defaults, tokenStore: tokens).apiToken, "fresh")
    }

    func testConnectionEditsCommitTogetherAndInvalidateOnlyEffectiveChanges() throws {
        let suite = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let tokens = MemoryTokenStore()
        let store = SettingsStore(defaults: defaults, tokenStore: tokens)
        try store.completeRegistration(ok: true, token: "original", message: nil)
        try store.applyConnection(server: store.serverURL + "/v1", token: "original")
        XCTAssertTrue(store.registered)
        XCTAssertThrowsError(try store.applyConnection(server: "https://", token: "replacement"))
        XCTAssertTrue(store.registered)
        XCTAssertEqual(tokens.token, "original")
        let other = "https://other.invalid"
        tokens.failure = .write
        XCTAssertThrowsError(try store.applyConnection(server: other, token: "replacement"))
        XCTAssertTrue(store.registered)
        XCTAssertEqual(store.serverURL, SettingsStore.defaultServerURL)
        XCTAssertEqual(store.apiToken, "original")
        tokens.failure = nil
        try store.applyConnection(server: store.serverURL, token: "replacement")
        XCTAssertFalse(store.registered)
        XCTAssertEqual(tokens.token, "replacement")
        try store.completeRegistration(ok: true, token: nil, message: nil)
        try store.applyConnection(server: other, token: "replacement")
        XCTAssertFalse(store.registered)
        XCTAssertTrue(store.apiToken.isEmpty)
        let next = SettingsStore(defaults: defaults, tokenStore: tokens)
        XCTAssertEqual(next.serverURL, other)
        XCTAssertFalse(next.registered)
        XCTAssertTrue(next.apiToken.isEmpty)
    }

    func testEndedCoachSessionDiscardsPrivateStateAndRejectsLateEvents() {
        let coach = CoachViewModel()
        coach.messages.append(CoachMessage(role: .user, text: "Previous check-in"))
        coach.draft = "Unsent draft"
        coach.runtimeState = "working"
        coach.runtimeMetadata = "Private task"
        coach.recordDiagnosticEvent(kind: "chat.reply", summary: "Private reply")

        let suite = "SettingsStoreTests.\(UUID().uuidString)"
        defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
        SharedTaskStore.$testSuiteName.withValue(suite) {
            let previous = CurrentTaskSnapshot.empty.updatedAt
            XCTAssertTrue(SharedTaskStore.write(CurrentTaskSnapshot(
                title: "Example", subtitle: "", mode: "working", updatedAt: previous, seriesId: "one"
            )))
            SharedTaskStore.clearCancelledSeries(["two"])
            XCTAssertEqual(SharedTaskStore.read().seriesId, "one")
            coach.endSession()
            XCTAssertEqual(SharedTaskStore.read().mode, "idle")
            XCTAssertGreaterThan(SharedTaskStore.read().updatedAt, previous)
        }
        coach.recordDiagnosticEvent(kind: "chat.reply", summary: "Late reply")

        XCTAssertFalse(coach.isSessionActive)
        XCTAssertTrue(coach.messages.isEmpty)
        XCTAssertTrue(coach.draft.isEmpty)
        XCTAssertTrue(coach.diagnosticEvents.isEmpty)
        XCTAssertEqual(coach.runtimeState, "unknown")
        XCTAssertNil(coach.runtimeMetadata)
        XCTAssertTrue(CoachViewModel().isSessionActive)
    }

    func testApiTokenUpdatesAndLogoutUseSecureStore() throws {
        let suiteName = "SettingsStoreTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        let tokenStore = MemoryTokenStore()
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let store = SettingsStore(defaults: defaults, tokenStore: tokenStore)

        store.alarmSoundName = "custom.caf"
        store.autoSnapshotOnStop = false
        store.onboardingName = "Previous user"
        try store.completeRegistration(ok: true, token: "new-device-token", message: nil)
        XCTAssertEqual(tokenStore.token, "new-device-token")
        XCTAssertNil(defaults.string(forKey: "apiToken"))

        let previousDeviceId = store.deviceId
        store.resetBackendSession()
        XCTAssertEqual(tokenStore.token, "")
        let nextStore = SettingsStore(defaults: defaults, tokenStore: tokenStore)
        XCTAssertNotEqual(nextStore.deviceId, previousDeviceId)
        XCTAssertEqual(nextStore.deviceId, store.deviceId)
        XCTAssertTrue(nextStore.apiToken.isEmpty)
        XCTAssertTrue(nextStore.onboardingName.isEmpty)
        XCTAssertEqual(nextStore.alarmSoundName, "custom.caf")
        XCTAssertFalse(nextStore.autoSnapshotOnStop)
    }
}
