import SwiftUI

// The app and current-task widget use the same fixed dark surfaces.
extension Color {
    private init(antirotRGB rgb: UInt32) {
        self.init(
            red: Double((rgb >> 16) & 0xff) / 255,
            green: Double((rgb >> 8) & 0xff) / 255,
            blue: Double(rgb & 0xff) / 255
        )
    }

    static let arBg = Color(antirotRGB: 0x101E2A)
    static let arDeepBg = arBg
    static let arSurface = Color(antirotRGB: 0x1A3040)
    static let arElevated = Color(antirotRGB: 0x233F50)
    static let arBorder = Color(antirotRGB: 0x415E70)

    static let arTextPrimary = Color(antirotRGB: 0xF2F8FC)
    static let arTextSecondary = Color(antirotRGB: 0xBBD1DE)
    static let arTextMuted = Color(antirotRGB: 0xA0B9C8)

    // Pair light controls with ink, and deep teal fills with light text.
    static let arAccent = Color(antirotRGB: 0x88E3DC)
    static let arPrimary = Color(antirotRGB: 0x155964)
    static let arSky = Color(antirotRGB: 0x9ACDF2)
    static let arWarning = arSky
    static let arSuccess = Color(antirotRGB: 0x87D8A7)
    static let arDanger = Color(antirotRGB: 0xFF9CA9)
    static let arUrgentFill = Color(antirotRGB: 0xAF3656)
}
