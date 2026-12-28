import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var settings: SettingsStore
    @EnvironmentObject private var alarmCenter: AlarmCenter
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Group {
            if settings.registered {
                MainTabView()
                    .id(settings.deviceId)
            } else {
                LoginView()
            }
        }
        .onChange(of: settings.deviceId) { oldDeviceId, _ in
            alarmCenter.retireDevice(oldDeviceId)
        }
        .preferredColorScheme(.dark)
        .tint(.arAccent)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.35), value: settings.registered)
    }
}

#Preview {
    ContentView()
        .environmentObject(SettingsStore())
        .environmentObject(AlarmCenter())
}
