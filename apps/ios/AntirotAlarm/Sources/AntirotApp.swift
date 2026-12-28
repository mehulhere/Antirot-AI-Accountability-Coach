import SwiftUI
import UserNotifications

@main
struct AntirotApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @StateObject private var settings = AlarmCenter.appSettings
    @StateObject private var alarmCenter = AlarmCenter.shared

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(settings)
                .environmentObject(alarmCenter)
                .task {
                    await alarmCenter.configure(settings: settings)
                }
                .onOpenURL { url in
                    _ = GoogleAuthCenter.handle(url: url)
                }
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        AlarmNotificationActions.register()
        return true
    }

    func application(
        _ application: UIApplication,
        didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data
    ) {
        PushTokenStore.save(deviceToken.map { String(format: "%02x", $0) }.joined())
        Task { @MainActor in
            let settings = AlarmCenter.appSettings
            guard !settings.apiToken.isEmpty else { return }

            await AlarmCenter.shared.registerDevice(remotePush: true)
        }
    }

    func application(
        _ application: UIApplication,
        didFailToRegisterForRemoteNotificationsWithError error: Error
    ) {
        print("🔴 FALLBACK: APNs registration failed - Reason: \(error.localizedDescription) - Impact: backend wake pushes cannot reach this device")
    }

    func application(
        _ application: UIApplication,
        didReceiveRemoteNotification userInfo: [AnyHashable: Any],
        fetchCompletionHandler completionHandler: @escaping (UIBackgroundFetchResult) -> Void
    ) {
        Task { @MainActor in
            let settings = AlarmCenter.appSettings
            guard !settings.apiToken.isEmpty else {
                print("🔴 FALLBACK: APNs wake ignored - Reason: device is not signed in - Impact: alarm remains pending until login/poll")
                completionHandler(.noData)
                return
            }

            let result = await AlarmCenter.shared.pollPendingAlarms()
            completionHandler(result)
        }
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification
    ) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse
    ) async {
        await AlarmNotificationActions.handle(response: response)
    }
}
