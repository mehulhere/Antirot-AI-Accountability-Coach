import XCTest
@testable import Antirot

final class CoachSessionDataRegressionTests: XCTestCase {
    func testExplicitSessionDurationPrefixMatchesChecklist() {
        let board = TaskBoardParser.parse(
            tasksMarkdown: "- [x] Review",
            workLogMarkdown: "- session_end: 25 actual mins, productivity level 80% task: 25m - Review at 2026-07-06T00:10:00Z",
            runtimeState: "idle", runtimeMetadata: nil
        )
        XCTAssertEqual(board.done.map(\.title), ["Review"])
        XCTAssertEqual(TaskBoardPresentation.totalRecordedMinutes(items: board.done), 25)
    }

    func testInvalidEndsDoNotConsumeLegacyStartOrInflateTotals() {
        let board = TaskBoardParser.parse(
            tasksMarkdown: "",
            workLogMarkdown: """
            - session_start: Review (estimated 20 mins) at noon
            - session_end: note
            - session_end: -4 actual mins
            - session_end: \(Int.max) actual mins
            - session_end: \(Int.max) actual mins
            - session_end: 20 actual mins
            """,
            runtimeState: "idle", runtimeMetadata: nil
        )
        XCTAssertEqual(board.done.map(\.title), ["Review"])
        XCTAssertEqual(TaskBoardPresentation.totalRecordedMinutes(items: board.done), 20)
    }

    func testRoutinePlaceholderDoesNotHideDescriptions() {
        let items = RoutinePlanItem.parseMarkdown("""
        ## Personalized Categories
        - None yet. Add only recurring categories the user actually mentions.
        - Workout: None yet
        - Work: Write
        """)
        XCTAssertEqual(items.map(\.title), ["Workout", "Work"])
        XCTAssertEqual(items.map(\.systemImage), ["figure.strengthtraining.traditional", "timer"])
    }

    func testCompositionCountsDeskMinutesOnce() {
        let period = StatsPeriodResponse(label: "Today", workMinutes: 40, idleMinutes: 20,
                                         unproductiveDeskMinutes: 10, sessionsCompleted: 1, tasksDone: 1)
        XCTAssertEqual(StatsPresentation.productiveMinutes(period), 30)
    }

    func testPrimaryHomeAndPlanActionsAgree() {
        for (state, id) in [("idle", "start"), ("working", "done")] {
            let primary = CoachStateActions.actions(for: state).primary
            XCTAssertEqual(primary.id, id)
            XCTAssertEqual(primary.message, CoachQuickAction.primary(for: state).first?.message)
        }
    }

    func testScreenTimeApprovalAndFailureLabels() {
        XCTAssertTrue(ScreenTimeCenter.isAuthorized("Authorized"))
        XCTAssertTrue(ScreenTimeCenter.isAuthorized("Screen Time authorized"))
        XCTAssertFalse(ScreenTimeCenter.isAuthorized("Screen Time authorization failed: not authorized"))
    }

    @MainActor
    func testSilentClipUsesFallbackOnlyWithoutSpeech() {
        XCTAssertFalse(VoiceRecorder.shouldFinishQuietClip(elapsed: 10, silenceAfterVoice: nil))
        XCTAssertTrue(VoiceRecorder.shouldFinishQuietClip(elapsed: 14, silenceAfterVoice: nil))
        XCTAssertTrue(VoiceRecorder.shouldFinishQuietClip(elapsed: 10, silenceAfterVoice: 2))
        XCTAssertFalse(VoiceRecorder.shouldFinishQuietClip(elapsed: 14, silenceAfterVoice: 0.5))
    }

    @MainActor
    func testExplicitFailedSubmissionOverridesLegacyNameInference() throws {
        let defaults = try XCTUnwrap(UserDefaults(suiteName: UUID().uuidString))
        let name = "antirot:onboardingName"
        let sent = "antirot:onboardingNameSent"
        defaults.setVolatileDomain([name: "Test"], forName: UserDefaults.argumentDomain)
        XCTAssertTrue(SettingsStore.hasSubmittedName(defaults: defaults))
        defaults.setVolatileDomain([name: "Test", sent: false], forName: UserDefaults.argumentDomain)
        XCTAssertFalse(SettingsStore.hasSubmittedName(defaults: defaults))
    }

    @MainActor
    func testInvalidServerHostsUseDefault() {
        for url in ["https:///path", "http://[::1]:3000"] {
            XCTAssertEqual(SettingsStore.normalizedServerURL(url), SettingsStore.defaultServerURL)
        }
    }
}
