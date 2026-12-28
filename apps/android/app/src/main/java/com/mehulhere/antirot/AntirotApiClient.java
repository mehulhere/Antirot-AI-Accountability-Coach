package com.mehulhere.antirot;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class AntirotApiClient {
    static final int CHAT_READ_TIMEOUT_MS = 60_000;
    static final long MAX_AUDIO_UPLOAD_BYTES = 25L * 1024L * 1024L;
    // A queued request must never pick up a later login's credentials on its worker thread.
    private final String serverUrl;
    private final String apiToken;
    private final String deviceId;

    public AntirotApiClient(Context context) {
        synchronized (SettingsStore.class) {
            SettingsStore settings = new SettingsStore(context);
            serverUrl = settings.getServerUrl();
            apiToken = settings.getApiToken();
            deviceId = settings.getDeviceId();
        }
    }

    boolean isCurrentSession(Context context) {
        synchronized (SettingsStore.class) {
            SettingsStore current = new SettingsStore(context);
            return serverUrl.equals(current.getServerUrl()) && deviceId.equals(current.getDeviceId())
                    && apiToken.equals(current.getApiToken());
        }
    }

    List<AlarmJob> fetchAlarmPreview() throws Exception {
        String path = "/v1/alarms/pending?deviceId=" + deviceId + "&preview=true&limit=200";
        return alarmList(new JSONArray(request("GET", path, null)));
    }

    public void registerDevice(RegistrationCallback callback) {
        runAsync(() -> {
            JSONObject body = new JSONObject();
            body.put("deviceId", deviceId);
            body.put("platform", "android");
            body.put("appVersion", BuildConfig.VERSION_NAME);
            body.put("notificationCapability", "foreground_alarm");
            body.put("usageCapability", "recent_summary");
            String text = request("POST", "/v1/devices/register", body);
            String deviceToken = new JSONObject(text).optString("deviceToken", "");
            callback.onRegistered(deviceToken);
        }, callback);
    }

    static final class GoogleLogin {
        final String deviceId;
        final String deviceToken;
        final String userId;
        final String googleId;
        final boolean renewal;

        // The SDK ID only selects a candidate. The backend verifies the ID token
        // and restricts device updates to the existing owner.
        static boolean canRenew(boolean registered, String token, String userId,
                                String previousGoogleId, String googleId) {
            return registered && !token.trim().isEmpty() && !userId.trim().isEmpty()
                    && !previousGoogleId.trim().isEmpty() && previousGoogleId.equals(googleId);
        }

        GoogleLogin(JSONObject response, String requestedDevice, String googleId,
                    String expectedUser, String previousToken) {
            deviceId = requiredString(response, "deviceId");
            deviceToken = requiredString(response, "deviceToken");
            userId = requiredString(response, "userId");
            this.googleId = googleId;
            renewal = expectedUser != null;
            if (!Boolean.TRUE.equals(response.opt("ok")) || !deviceId.equals(requestedDevice)
                    || deviceToken.equals(previousToken) || (renewal && !userId.equals(expectedUser))) {
                throw new IllegalStateException("Google sign-in returned an unexpected session");
            }
        }

        private static String requiredString(JSONObject response, String key) {
            Object value = response.opt(key);
            if (!(value instanceof String) || ((String) value).trim().isEmpty()
                    || !value.equals(((String) value).trim())) {
                throw new IllegalStateException("Invalid Google sign-in response");
            }
            return (String) value;
        }
    }

    interface GoogleCallback extends Callback {
        void onSignedIn(GoogleLogin login);
    }

    void signInWithGoogle(String idToken, String loginDeviceId, String googleId,
                          String expectedUser, GoogleCallback callback) {
        runAsync(() -> {
            if (expectedUser != null) {
                // /auth/google rotates credentials without checking the previous bearer.
                // Verify device access first using a read-only, non-leasing request.
                new JSONArray(request("GET", "/v1/alarms/pending?deviceId="
                        + android.net.Uri.encode(deviceId) + "&preview=true&limit=1", null));
            }
            JSONObject body = new JSONObject();
            body.put("idToken", idToken);
            body.put("deviceId", loginDeviceId);
            body.put("platform", "android");
            body.put("appVersion", BuildConfig.VERSION_NAME);
            body.put("notificationCapability", "background_poll");
            body.put("usageCapability", "recent_summary");
            String text = request("POST", "/v1/auth/google", body);
            callback.onSignedIn(new GoogleLogin(new JSONObject(text), loginDeviceId,
                    googleId, expectedUser, apiToken));
        }, callback);
    }

    enum AlarmActionResult {
        INACTIVE, CURRENT_ONLY, GENERATION;

        static AlarmActionResult parse(AlarmJob alarm, String response) {
            try {
                JSONObject json = new JSONObject(response);
                if (!Boolean.TRUE.equals(json.opt("ok")) || !alarm.id.equals(json.opt("alarmId"))) {
                    throw new IllegalStateException("Invalid alarm action confirmation");
                }
                // An explicit empty list preserves later reminders. Older servers may omit it.
                if (!json.has("cancelledSeriesIds")) {
                    return alarm.isWorkReminder() ? CURRENT_ONLY : GENERATION;
                }
                return stringList(json.getJSONArray("cancelledSeriesIds")).contains(alarm.seriesId)
                        ? GENERATION : CURRENT_ONLY;
            } catch (org.json.JSONException invalid) {
                // JSONException can include the response body. Keep it out of the error shown on screen.
                throw new IllegalStateException("Invalid alarm action confirmation");
            }
        }
    }

    interface AlarmActionCallback {
        void complete(AlarmActionResult result, String failure);
    }

    void acknowledge(AlarmJob alarm, String action, int minutes, AlarmActionCallback callback) {
        runAsync(() -> {
            String alarmId = alarm.id;
            JSONObject body = new JSONObject();
            body.put("deviceId", deviceId);
            body.put("action", action);
            if (alarm.isWorkReminder()) body.put("preservesWorkReminders", true);
            body.put("at", IsoDates.now());
            if (minutes > 0) {
                body.put("minutes", minutes);
            }
            if (".".equals(alarmId) || "..".equals(alarmId)) throw new IllegalArgumentException("Invalid alarm ID");
            try {
                String response = request("POST", "/v1/alarms/" + android.net.Uri.encode(alarmId) + "/" + action, body);
                callback.complete(AlarmActionResult.parse(alarm, response), null);
            } catch (HttpError error) {
                if (!error.isTerminalAlarmAction(action)) throw error;
                callback.complete(AlarmActionResult.INACTIVE, null);
            }
        }, failure -> callback.complete(null, failure));
    }

    // Called on the WorkManager thread so the lease, adapter changes and confirmation
    // all finish before a newer poll can apply a cancellation for the same series.
    static final class AlarmBatch {
        final List<AlarmJob> alarms;
        final List<String> cancelledSeriesIds;
        final List<String> cancelledAlarmIds;

        AlarmBatch(JSONObject response) throws org.json.JSONException {
            alarms = alarmList(response.getJSONArray("alarms"));
            cancelledSeriesIds = stringList(response.optJSONArray("cancelledSeriesIds"));
            cancelledAlarmIds = stringList(response.optJSONArray("cancelledAlarmIds"));
        }
    }

    AlarmBatch fetchPendingAlarms(boolean canSchedule) throws Exception {
        String path = "/v1/alarms/pending?deviceId=" + deviceId + "&reconcile=true&limit=200";
        if (!canSchedule) path += "&cancellationsOnly=true";
        return new AlarmBatch(new JSONObject(request("GET", path, null)));
    }

    void reconcileAlarms(List<AlarmJob> scheduled, List<String> cancelledSeriesIds) throws Exception {
        JSONObject body = new JSONObject();
        body.put("deviceId", deviceId);
        JSONArray confirmations = new JSONArray();
        for (AlarmJob alarm : scheduled) {
            if (alarm.deliveryToken == null || alarm.deliveryToken.isEmpty()) {
                continue;
            }
            JSONObject confirmation = new JSONObject();
            confirmation.put("alarmId", alarm.id);
            confirmation.put("deliveryToken", alarm.deliveryToken);
            confirmation.put("localAlarmId", alarm.id);
            confirmations.put(confirmation);
        }
        body.put("scheduled", confirmations);
        body.put("cancelledSeriesIds", new JSONArray(cancelledSeriesIds));
        request("POST", "/v1/alarms/reconcile", body);
    }

    public void fetchRuntimeState(RuntimeStateCallback callback) {
        runAsync(() -> {
            String text = request("GET", "/v1/state", null);
            JSONObject body = new JSONObject(text);
            JSONObject runtimeState = body.optJSONObject("runtimeState");
            callback.onRuntimeState(CoachState.parse(runtimeState));
        }, callback);
    }

    public void saveOnboardingProfile(String name, Callback callback) {
        runAsync(() -> {
            JSONObject body = new JSONObject();
            body.put("name", name);
            body.put("timezone", java.time.ZoneId.systemDefault().getId());
            String text = request("POST", "/v1/profile/onboarding", body);
            callback.onResult(new JSONObject(text).optString("reply", text));
        }, callback);
    }

    public void chat(String message, String requestId, ChatCallback callback) {
        runAsync(() -> {
            JSONObject body = new JSONObject();
            body.put("message", message);
            body.put("requestId", requestId);
            String text = request("POST", "/v1/chat", body, CHAT_READ_TIMEOUT_MS);
            JSONObject response = new JSONObject(text);
            JSONObject runtimeState = response.optJSONObject("runtimeState");
            callback.onChat(
                    response.optString("reply", text),
                    CoachState.parse(runtimeState)
            );
        }, callback);
    }

    public void transcribeAudio(File file, Callback callback) {
        runAsync(() -> {
            String text = multipartAudioRequest("/v1/speech/transcribe", file);
            JSONObject response = new JSONObject(text);
            callback.onResult(response.optString("text", ""));
        }, callback);
    }

    private String request(String method, String path, JSONObject body) throws Exception {
        return request(method, path, body, 15_000);
    }

    private String request(String method, String path, JSONObject body, int readTimeoutMs) throws Exception {
        HttpURLConnection connection = openConnection(method, path, readTimeoutMs);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        return readResponse(connection);
    }

    private String multipartAudioRequest(String path, File file) throws Exception {
        if (file.length() > MAX_AUDIO_UPLOAD_BYTES) {
            throw new IllegalArgumentException("Voice note exceeds the 25 MB upload limit");
        }
        String boundary = "Boundary-" + System.currentTimeMillis();
        HttpURLConnection connection = openConnection("POST", path, 60_000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

        try (OutputStream output = connection.getOutputStream();
             FileInputStream input = new FileInputStream(file)) {
            write(output, "--" + boundary + "\r\n");
            write(output, "Content-Disposition: form-data; name=\"file\"; filename=\"" + file.getName() + "\"\r\n");
            write(output, "Content-Type: audio/mp4\r\n\r\n");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            write(output, "\r\n--" + boundary + "--\r\n");
        }

        return readResponse(connection);
    }

    private HttpURLConnection openConnection(String method, String path, int readTimeoutMs) throws Exception {
        URL url = new URL(serverUrl.replaceAll("/+$", "") + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(readTimeoutMs);
        if (!apiToken.isEmpty()) {
            connection.setRequestProperty("Authorization", "Bearer " + apiToken);
        }
        return connection;
    }

    static String readResponse(HttpURLConnection connection) throws Exception {
        int code = connection.getResponseCode();
        InputStream stream = code < 300 ? connection.getInputStream() : connection.getErrorStream();
        if (stream == null) throw new HttpError(code, "");
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                builder.append(line);
            }
        }
        if (code >= 300) {
            throw new HttpError(code, builder.toString());
        }
        return builder.toString();
    }

    static final class HttpError extends Exception {
        final int code;
        final String reason;

        HttpError(int code, String body) {
            super("Server returned " + code);
            this.code = code;
            String message = "";
            try {
                message = new JSONObject(body).optString("error", "");
            } catch (org.json.JSONException ignored) {
                // Proxies can return empty or non-JSON responses.
            }
            reason = message;
        }

        boolean isTerminalAlarmAction(String action) {
            return (code == 404 && "not found".equals(reason))
                    || (code == 409 && "snooze".equals(action)
                    && ("alarm is no longer active".equals(reason)
                    || "snooze was already applied with different parameters".equals(reason)));
        }
    }

    private void write(OutputStream output, String value) throws Exception {
        output.write(value.getBytes(StandardCharsets.UTF_8));
    }

    private void runAsync(ThrowingRunnable runnable, Callback callback) {
        new Thread(() -> {
            try {
                runnable.run();
            } catch (Exception error) {
                callback.onResult("🔴 FALLBACK: Android API request failed - Reason: " + error.getMessage() + " - Impact: action remains retryable");
            }
        }).start();
    }

    public interface Callback {
        void onResult(String message);
    }

    public interface RegistrationCallback extends Callback {
        void onRegistered(String deviceToken);
    }

    public interface ChatCallback extends Callback {
        void onChat(String reply, CoachState runtimeState);
    }

    public interface RuntimeStateCallback extends Callback {
        void onRuntimeState(CoachState state);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static List<AlarmJob> alarmList(JSONArray array) throws org.json.JSONException {
        List<AlarmJob> alarms = new ArrayList<>();
        for (int index = 0; index < array.length(); index++) {
            try {
                alarms.add(AlarmJob.fromJson(array.getJSONObject(index)));
            } catch (org.json.JSONException invalid) {
                android.util.Log.w("AntirotAlarms", "Invalid alarm skipped; delivery remains unconfirmed.");
            }
        }
        return alarms;
    }

    private static List<String> stringList(JSONArray array) {
        List<String> values = new ArrayList<>();
        if (array == null) {
            return values;
        }
        for (int index = 0; index < array.length(); index++) {
            Object value = array.opt(index);
            if (value instanceof String && !((String) value).trim().isEmpty()) {
                values.add((String) value);
            }
        }
        return values;
    }
}
