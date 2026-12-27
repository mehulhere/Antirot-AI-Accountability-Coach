import SwiftUI
import XCTest
@testable import Antirot

final class CinematicLayoutTests: XCTestCase {
    func testCoachChatFloatsAboveBottomNavigation() {
        XCTAssertGreaterThan(AppBottomBarMetrics.coachChatClearance, AppBottomBarMetrics.bottomPadding)
        XCTAssertEqual(AppBottomBarMetrics.horizontalPadding, 0, accuracy: 0.1)
        XCTAssertEqual(AppBottomBarMetrics.coachChatClearance, 76, accuracy: 0.1)
        XCTAssertEqual(AppBottomBarMetrics.barHeight, 64, accuracy: 0.1)
        XCTAssertGreaterThanOrEqual(AppBottomBarMetrics.minimumHitTarget, 44)
        XCTAssertFalse(AppBottomBarMetrics.usesFullScreenHitTestOverlay)
    }

    func testCoachPaletteUsesInkAndCoolAccents() {
        XCTAssertEqual(Color.arBg, Color(red: 16 / 255, green: 30 / 255, blue: 42 / 255))
        XCTAssertEqual(Color.arAccent, Color(red: 136 / 255, green: 227 / 255, blue: 220 / 255))
        XCTAssertEqual(Color.arWarning, Color(red: 154 / 255, green: 205 / 255, blue: 242 / 255))
        XCTAssertNotEqual(Color.arWarning, Color.arDanger)
    }

    func testCoachControlsAndLabelsHaveReadableContrast() {
        func luminance(_ color: Color) -> Double {
            let rgb = color.resolve(in: EnvironmentValues())
            return 0.2126 * Double(rgb.linearRed) + 0.7152 * Double(rgb.linearGreen) + 0.0722 * Double(rgb.linearBlue)
        }

        let pairs: [(light: Color, dark: Color)] = [
            (.arAccent, .arDeepBg), (.arDanger, .arDeepBg),
            (.arTextPrimary, .arPrimary), (.white, .arUrgentFill),
            (.arTextMuted, .arElevated), (.arWarning, .arElevated), (.arDanger, .arElevated)
        ]
        for pair in pairs {
            let contrast = (luminance(pair.light) + 0.05) / (luminance(pair.dark) + 0.05)
            XCTAssertGreaterThanOrEqual(contrast, 4.5, "Low contrast for \(pair)")
        }
    }

    func testEditorialSystemCapsActiveCornerRadius() {
        XCTAssertEqual(AntirotEditorialMetrics.maximumRadius, 16, accuracy: 0.1)
        XCTAssertLessThanOrEqual(AntirotCinematicMetrics.cardRadius, 16)
        XCTAssertLessThanOrEqual(AntirotCinematicMetrics.pillRadius, 16)
    }

    func testReferenceBottomBarHasFourTabs() {
        XCTAssertEqual(AppScreen.allCases.map(\.title), ["Coach", "Tasks", "Stats", "Settings"])
    }

    func testCoachSymbolFitsBetweenHeaderAndControls() {
        for size in [CGSize(width: 280, height: 80), CGSize(width: 360, height: 400), .zero] {
            let diameter = CoachStageLayoutMetrics.diameter(in: size)
            XCTAssertLessThanOrEqual(diameter * 1.035, min(size.width, size.height))
            if size.height > 0 {
                XCTAssertGreaterThan(diameter, 0)
            }
        }
    }

    func testCoachHeaderDoesNotLeaveLargeTopGap() {
        XCTAssertLessThanOrEqual(HomeLayoutMetrics.headerTopPadding, 40)
    }

    func testConnectionCopyDoesNotInferReachabilityFromRuntimeState() {
        XCTAssertEqual(BackendConnectionPresentation.label(isReachable: nil), "SYNCING")
        XCTAssertEqual(BackendConnectionPresentation.label(isReachable: false), "OFFLINE")
        XCTAssertEqual(BackendConnectionPresentation.label(isReachable: true), "CONNECTED")
    }

    func testCoachScreenDoesNotShowTopMenuShortcut() {
        XCTAssertFalse(AppChromeMetrics.showsCoachTopMenuShortcut)
    }
}
