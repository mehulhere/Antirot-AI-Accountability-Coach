import SwiftUI

enum AntirotEditorialMetrics {
    static let maximumRadius: CGFloat = 16
    static let horizontalInset: CGFloat = 20
    static let ruleWidth: CGFloat = 1
}

// ShapeStyle convenience
extension ShapeStyle where Self == Color {
    static var arBg: Color { .arBg }
    static var arDeepBg: Color { .arDeepBg }
    static var arSurface: Color { .arSurface }
    static var arElevated: Color { .arElevated }
    static var arAccent: Color { .arAccent }
    static var arTextPrimary: Color { .arTextPrimary }
    static var arTextSecondary: Color { .arTextSecondary }
    static var arTextMuted: Color { .arTextMuted }
    static var arBorder: Color { .arBorder }
    static var arSuccess: Color { .arSuccess }
    static var arWarning: Color { .arWarning }
    static var arDanger: Color { .arDanger }
}

// MARK: - Section Divider

struct SectionDivider: View {
    var body: some View {
        Rectangle()
            .fill(Color.arBorder)
            .frame(height: AntirotEditorialMetrics.ruleWidth)
    }
}

// MARK: - State Pill

struct StatePill: View {
    let label: String
    var isActive: Bool = false

    var body: some View {
        HStack(spacing: 8) {
            Rectangle()
                .fill(isActive ? Color.arAccent : Color.arBorder)
                .frame(width: 12, height: 2)
            Text(label.uppercased())
                .font(.caption.monospaced().weight(.semibold))
                .tracking(1.0)
                .foregroundStyle(isActive ? .arTextPrimary : .arTextSecondary)
        }
    }
}

// MARK: - Cinematic App System

enum AntirotCinematicMetrics {
    static let cardRadius: CGFloat = 4
    static let pillRadius: CGFloat = 12
    static let screenHorizontalPadding: CGFloat = AntirotEditorialMetrics.horizontalInset
    static let screenTopPadding: CGFloat = 32
    static let bottomContentPadding: CGFloat = 32
}

struct CinematicBackdrop: View {
    var body: some View {
        Color.arBg.ignoresSafeArea()
    }
}

struct CinematicScreen<Content: View>: View {
    var title: String
    var subtitle: String
    var icon: String
    @ViewBuilder var content: Content

    var body: some View {
        ScrollView(.vertical, showsIndicators: true) {
            VStack(alignment: .leading, spacing: 32) {
                CinematicHeader(title: title, subtitle: subtitle, icon: icon)
                content
            }
            .padding(.horizontal, AntirotCinematicMetrics.screenHorizontalPadding)
            .padding(.top, AntirotCinematicMetrics.screenTopPadding)
            .padding(.bottom, AntirotCinematicMetrics.bottomContentPadding)
        }
        .background(CinematicBackdrop())
    }
}

struct CinematicHeader: View {
    let title: String
    let subtitle: String
    let icon: String

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            VStack(alignment: .leading, spacing: 8) {
                Text(title)
                    .font(.largeTitle.weight(.medium))
                    .fontDesign(.serif)
                    .foregroundStyle(.arTextPrimary)
                Text(subtitle)
                    .font(.subheadline)
                    .foregroundStyle(.arTextSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }

            Spacer(minLength: 0)

            Image(systemName: icon)
                .font(.headline.weight(.medium))
                .foregroundStyle(icon == "waveform.path.ecg" ? .arAccent : .arTextSecondary)
                .frame(width: 44, height: 44, alignment: .topTrailing)
        }
        .padding(.bottom, 20)
        .overlay(alignment: .bottom) {
            SectionDivider()
        }
    }
}

struct CinematicKicker: View {
    let title: String
    var icon: String?
    var tint: Color = .arAccent

    var body: some View {
        HStack(spacing: 8) {
            if let icon {
                Image(systemName: icon)
                    .font(.caption.weight(.bold))
                    .foregroundStyle(tint)
            }
            Text(title.uppercased())
                .font(.caption2.monospaced().weight(.semibold))
                .tracking(1.35)
                .foregroundStyle(.arTextSecondary)
            Spacer()
        }
    }
}

// MARK: - Status Dot

struct StatusDot: View {
    let color: Color
    var animated: Bool = true

    @State private var isPulsing = false

    var body: some View {
        Circle()
            .fill(color)
            .frame(width: 8, height: 8)
            .scaleEffect(animated && isPulsing ? 1.3 : 1.0)
            .opacity(animated && isPulsing ? 0.7 : 1.0)
            .onAppear {
                guard animated else { return }
                withAnimation(.easeInOut(duration: 1.5).repeatForever(autoreverses: true)) {
                    isPulsing = true
                }
            }
    }
}

// MARK: - Severity Color

extension AlarmJob.Severity {
    var color: Color {
        switch self {
        case .normal: return .arWarning
        case .loud: return .arDanger
        case .urgent: return .arDanger
        }
    }

    var label: String {
        switch self {
        case .normal: return "NORMAL"
        case .loud: return "LOUD"
        case .urgent: return "URGENT"
        }
    }
}

// MARK: - Button Styles

struct AntirotAccentButtonStyle: ButtonStyle {
    var fullWidth: Bool = false

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(.arDeepBg)
            .frame(maxWidth: fullWidth ? .infinity : nil)
            .padding(.horizontal, 24)
            .padding(.vertical, 14)
            .background(Color.arAccent)
            .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
            .scaleEffect(configuration.isPressed ? 0.97 : 1.0)
            .animation(.easeOut(duration: 0.15), value: configuration.isPressed)
    }
}

struct AntirotGhostButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.subheadline.weight(.medium))
            .foregroundStyle(.arTextSecondary)
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .background(Color.arSurface)
            .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 4).stroke(Color.arBorder, lineWidth: 1))
            .scaleEffect(configuration.isPressed ? 0.97 : 1.0)
            .animation(.easeOut(duration: 0.15), value: configuration.isPressed)
    }
}

struct AntirotDestructiveButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.subheadline.weight(.medium))
            .foregroundStyle(.arDanger)
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .background(Color.arDanger.opacity(0.08))
            .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
            .scaleEffect(configuration.isPressed ? 0.97 : 1.0)
            .animation(.easeOut(duration: 0.15), value: configuration.isPressed)
    }
}
