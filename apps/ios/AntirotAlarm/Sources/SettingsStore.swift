import Foundation

@MainActor
final class SettingsStore: ObservableObject {
    nonisolated static let defaultServerURL = "https://api.antirot.org"

    @Published private(set) var serverURL: String
    @Published private(set) var apiToken: String

    @Published var deviceId: String {
        didSet { defaults.set(deviceId, forKey: Keys.deviceId) }
    }

    @Published var userId: String {
        didSet { defaults.set(userId, forKey: Keys.userId) }
    }

    @Published private(set) var registered: Bool {
        didSet { defaults.set(registered, forKey: Keys.registered) }
    }

    @Published var alarmSoundName: String {
        didSet { defaults.set(alarmSoundName, forKey: Keys.alarmSoundName) }
    }

    @Published var alarmSoundMode: String {
        didSet { defaults.set(alarmSoundMode, forKey: Keys.alarmSoundMode) }
    }

    @Published var pushToken: String {
        didSet { defaults.set(pushToken, forKey: Keys.pushToken) }
    }

    @Published var onboardingName: String {
        didSet { defaults.set(onboardingName, forKey: Keys.onboardingName) }
    }

    @Published var onboardingNameSent: Bool {
        didSet { defaults.set(onboardingNameSent, forKey: Keys.onboardingNameSent) }
    }

    @Published var autoSnapshotOnStop: Bool {
        didSet { defaults.set(autoSnapshotOnStop, forKey: Keys.autoSnapshotOnStop) }
    }

    @Published var statusMessage: String = "Not registered"

    private let defaults: UserDefaults
    private let tokenStore: any SecureTokenStoring
    private var pushTokenObserver: NSObjectProtocol?

    init(
        defaults: UserDefaults = .standard,
        tokenStore: any SecureTokenStoring = SecureTokenStore()
    ) {
        self.defaults = defaults
        self.tokenStore = tokenStore
        let storedDeviceId = defaults.string(forKey: Keys.deviceId) ?? UUID().uuidString
        var restoredToken = ""
        var storageUnavailable = false
        if !defaults.bool(forKey: SecureTokenStore.inactiveKey) {
            do {
                let secure = try tokenStore.load()
                if Self.hasToken(secure) {
                    restoredToken = secure
                } else if let legacy = defaults.string(forKey: Keys.apiToken), Self.hasToken(legacy) {
                    try tokenStore.save(legacy)
                    restoredToken = legacy
                }
                defaults.removeObject(forKey: Keys.apiToken)
            } catch {
                // A failed read is not evidence that the secure slot is empty.
                storageUnavailable = true
                print("🔴 FALLBACK: secure credential unavailable - restoration deferred until retry")
            }
        }
        self.serverURL = Self.normalizedServerURL(defaults.string(forKey: Keys.serverURL))
        self.apiToken = restoredToken
        self.deviceId = storedDeviceId
        self.userId = defaults.string(forKey: Keys.userId) ?? "admin"
        self.registered = !restoredToken.isEmpty && defaults.bool(forKey: Keys.registered)
        if restoredToken.isEmpty && !storageUnavailable {
            defaults.set(false, forKey: Keys.registered)
        }
        self.alarmSoundName = defaults.string(forKey: Keys.alarmSoundName) ?? ""
        self.alarmSoundMode = defaults.string(forKey: Keys.alarmSoundMode) ?? AlarmSoundMode.automatic.rawValue
        self.pushToken = PushTokenStore.currentToken(defaults: defaults)
        self.onboardingName = defaults.string(forKey: Keys.onboardingName) ?? ""
        self.onboardingNameSent = Self.hasSubmittedName(defaults: defaults)
        if defaults.object(forKey: Keys.autoSnapshotOnStop) == nil {
            defaults.set(true, forKey: Keys.autoSnapshotOnStop)
        }
        self.autoSnapshotOnStop = defaults.bool(forKey: Keys.autoSnapshotOnStop)
        if defaults.string(forKey: Keys.deviceId) == nil {
            defaults.set(storedDeviceId, forKey: Keys.deviceId)
        }
        if storageUnavailable { statusMessage = "Could not restore sign-in. Unlock and reopen the app." }
        if registered { statusMessage = "Registered" }
        self.pushTokenObserver = NotificationCenter.default.addObserver(
            forName: .antirotPushTokenDidChange,
            object: nil,
            queue: .main
        ) { [weak self] notification in
            let token = notification.userInfo?["token"] as? String ?? ""
            Task { @MainActor in
                self?.pushToken = token
            }
        }
    }

    deinit {
        if let pushTokenObserver {
            NotificationCenter.default.removeObserver(pushTokenObserver)
        }
    }

    var baseURL: URL? {
        URL(string: Self.normalizedServerURL(serverURL))
    }

    var effectiveServerURL: String {
        Self.normalizedServerURL(serverURL)
    }

    // Background alarm handlers can outlive the foreground settings instance.
    func isCurrentDevice(_ id: String) -> Bool {
        defaults.string(forKey: Keys.deviceId) == id
    }

    private static func hasToken(_ token: String) -> Bool {
        !token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    enum SessionError: LocalizedError {
        case invalidResponse, storage, changed, invalidServer

        var errorDescription: String? {
            switch self {
            case .invalidServer: return "Enter a valid remote server URL."
            case .invalidResponse: return "Registration did not return a usable session."
            case .storage: return "Could not save credentials securely. Please try again."
            case .changed: return "Connection settings changed. Please try again."
            }
        }
    }

    private func persistToken(_ token: String) throws {
        do {
            if token.isEmpty {
                try tokenStore.clear()
            } else {
                try tokenStore.save(token)
            }
        } catch {
            throw SessionError.storage
        }
        defaults.removeObject(forKey: Keys.apiToken)
        defaults.removeObject(forKey: SecureTokenStore.inactiveKey)
        apiToken = token
    }

    func completeRegistration(ok: Bool, token: String?, user: String? = nil, message: String?) throws {
        guard ok, Self.hasToken(token ?? apiToken) else {
            registered = false
            statusMessage = "Registration failed"
            throw SessionError.invalidResponse
        }
        if let token {
            do {
                try persistToken(token)
            } catch {
                registered = false
                statusMessage = error.localizedDescription
                throw error
            }
        }
        if let user { userId = user }
        registered = true
        statusMessage = message ?? "Registered as \(deviceId)"
    }

    func applyConnection(server: String, token: String) throws {
        guard let endpoint = Self.remoteServerURL(server) else { throw SessionError.invalidServer }
        let changedServer = endpoint != effectiveServerURL
        guard changedServer || token != apiToken else { return }

        // An unchanged credential belongs to the old server. Keep it out of all readers.
        if changedServer && token == apiToken {
            defaults.set(true, forKey: SecureTokenStore.inactiveKey)
            apiToken = ""
        } else {
            try persistToken(Self.hasToken(token) ? token : "")
        }
        registered = false
        statusMessage = "Connection changed. Sign in again."
        defaults.set(endpoint, forKey: Keys.serverURL)
        serverURL = endpoint
    }

    func resetBackendSession() {
        registered = false
        defaults.set(true, forKey: SecureTokenStore.inactiveKey)
        defaults.removeObject(forKey: Keys.apiToken)
        apiToken = ""
        do {
            try tokenStore.clear()
        } catch {
            print("🔴 FALLBACK: secure credential removal failed - previous credential disabled locally")
        }
        serverURL = Self.defaultServerURL
        defaults.set(serverURL, forKey: Keys.serverURL)
        deviceId = UUID().uuidString
        userId = "admin"
        PushTokenStore.clear(defaults: defaults)
        pushToken = ""
        statusMessage = "Not registered"
        resetOnboardingNamePrompt()
    }

    static func hasSubmittedName(defaults: UserDefaults) -> Bool {
        (defaults.object(forKey: Keys.onboardingNameSent) as? Bool)
            ?? !(defaults.string(forKey: Keys.onboardingName) ?? "").isEmpty
    }

    func resetOnboardingNamePrompt() {
        onboardingName = ""
        onboardingNameSent = false
    }

    static func normalizedServerURL(_ value: String?) -> String {
        remoteServerURL(value) ?? defaultServerURL
    }

    private static func remoteServerURL(_ value: String?) -> String? {
        let trimmed = value?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard
            !trimmed.isEmpty,
            var components = URLComponents(string: trimmed),
            let scheme = components.scheme?.lowercased(),
            ["http", "https"].contains(scheme),
            let host = components.host?.lowercased(), !host.isEmpty
        else {
            return nil
        }
        if ["localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]"].contains(host) {
            return nil
        }
        components.scheme = scheme
        components.host = host
        components.path = ""
        components.query = nil
        components.fragment = nil
        return components.url?.absoluteString
    }

    private enum Keys {
        static let serverURL = "serverURL"
        static let apiToken = "apiToken"
        static let deviceId = "deviceId"
        static let userId = "userId"
        static let registered = "registered"
        static let alarmSoundName = "alarmSoundName"
        static let alarmSoundMode = "alarmSoundMode"
        static let pushToken = "apnsDeviceToken"
        static let onboardingName = "antirot:onboardingName"
        static let onboardingNameSent = "antirot:onboardingNameSent"
        static let autoSnapshotOnStop = "antirot:autoSnapshotOnStop"
    }
}

enum AlarmSoundMode: String, CaseIterable, Identifiable {
    case automatic
    case bundledNormal
    case bundledLoud
    case custom

    var id: String { rawValue }

    var label: String {
        switch self {
        case .automatic:
            return "Auto"
        case .bundledNormal:
            return "Normal"
        case .bundledLoud:
            return "Loud"
        case .custom:
            return "Custom"
        }
    }

    var detail: String {
        switch self {
        case .automatic:
            return "Normal alarms use normal sound. Loud/urgent alarms use loud sound."
        case .bundledNormal:
            return "Use the bundled normal sound for every alarm."
        case .bundledLoud:
            return "Use the bundled loud sound for every alarm."
        case .custom:
            return "Use your imported sound for every alarm."
        }
    }

    init(storedValue: String) {
        self = AlarmSoundMode(rawValue: storedValue) ?? .automatic
    }
}
