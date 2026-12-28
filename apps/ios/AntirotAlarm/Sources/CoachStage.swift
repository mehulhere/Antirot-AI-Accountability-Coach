import SwiftUI

enum CoachStageLayoutMetrics {
    static func diameter(in size: CGSize) -> CGFloat {
        max(0, min(size.width, size.height, 280)) * 0.9
    }
}

/// The coach sits in the space between the header and the session controls.
struct CoachStage: View {
    let emotion: CoachEmotion
    var isThinking: Bool = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var motionPhase = false

    var body: some View {
        GeometryReader { proxy in
            let diameter = CoachStageLayoutMetrics.diameter(in: proxy.size)
            ZStack {
                Circle()
                    .fill(RadialGradient(
                        colors: [.arPrimary, .arBg],
                        center: .center,
                        startRadius: diameter * 0.12,
                        endRadius: diameter * 0.5
                    ))
                Circle()
                    .stroke(emotion.accentColor.opacity(0.28), lineWidth: 1)
                    .scaleEffect(0.75)
                Image(systemName: isThinking ? "ellipsis.bubble.fill" : "face.smiling")
                    .resizable()
                    .scaledToFit()
                    .foregroundStyle(.arAccent)
                    .frame(width: diameter * 0.42, height: diameter * 0.42)
            }
            .frame(width: diameter, height: diameter)
            .scaleEffect(reduceMotion || !motionPhase ? 1 : 1.035)
            .position(x: proxy.size.width / 2, y: proxy.size.height / 2)
        }
        .accessibilityHidden(true)
        .task(id: reduceMotion ? 0 : (isThinking ? 1 : 2)) {
            motionPhase = false
            guard !reduceMotion else { return }
            await Task.yield()
            guard !Task.isCancelled else { return }
            withAnimation(.easeInOut(duration: isThinking ? 1.1 : 3.2).repeatForever(autoreverses: true)) {
                motionPhase = true
            }
        }
    }
}
