package com.mehulhere.antirot;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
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
        SettingsStore settings = new SettingsStore(context);
        serverUrl = settings.getServerUrl();
        apiToken = settings.getApiToken();
        deviceId = settings.getDeviceId();
    }

    boolean isCurrentSession(Context context) {
        SettingsStore current = new SettingsStore(context);
        return serverUrl.equals(current.getServerUrl()) && deviceId.equals(current.getDeviceId())
                && apiToken.equals(current.getApiToken());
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
            body.put("appVersion", "0.1.0");
            body.put("notificationCapability", "foreground_alarm");
            body.put("usageCapability", "recent_summary");
            String text = request("POST", "/v1/devices/register", body);
            String deviceToken = new JSONObject(text).optString("deviceToken", "");
            callback.onRegistered(deviceToken);
        }, callback);
    }

    public void signInWithGoogle(String idToken, RegistrationCallback callback) {
        runAsync(() -> {
            JSONObject body = new JSONObject();
            body.put("idToken", idToken);
            body.put("deviceId", deviceId);
            body.put("platform", "android");
            body.put("appVersion", BuildConfig.VERSION_NAME);
            body.put("notificationCapability", "background_poll");
            body.put("usageCapability", "recent_summary");
            String text = request("POST", "/v1/auth/google", body);
            JSONObject response = new JSONObject(text);
            String deviceToken = response.optString("deviceToken", "");
            if (deviceToken.isEmpty()) {
                throw new IllegalStateException("Google sign-in returned no device credential");
            }
            callback.onRegistered(deviceToken);
        }, callback);
    }

    public void acknowledge(String alarmId, String action, int minutes, Callback callback) {
        runAsync(() -> {
            JSONObject body = new JSONObject();
            body.put("deviceId", deviceId);
            body.put("action", action);
            body.put("at", IsoDates.now());
            if (minutes > 0) {
                body.put("minutes", minutes);
            }
            request("POST", "/v1/alarms/" + alarmId + "/" + action, body);
            callback.onResult("Alarm " + action + " sent");
        }, callback);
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

    private String readResponse(HttpURLConnection connection) throws Exception {
        int code = connection.getResponseCode();
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                code < 300 ? connection.getInputStream() : connection.getErrorStream(),
                StandardCharsets.UTF_8
        ))) {
            String line;
            while ((line = reader.readLine()) != null) {
                builder.append(line);
            }
        }
        if (code >= 300) {
            throw new IllegalStateException("Server returned " + code + ": " + builder);
        }
        return builder.toString();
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
            alarms.add(AlarmJob.fromJson(array.getJSONObject(index)));
        }
        return alarms;
    }

    private static List<String> stringList(JSONArray array) {
        List<String> values = new ArrayList<>();
        if (array == null) {
            return values;
        }
        for (int index = 0; index < array.length(); index++) {
            String value = array.optString(index, "");
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }
}
