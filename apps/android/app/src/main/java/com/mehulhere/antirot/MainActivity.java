package com.mehulhere.antirot;

import android.Manifest;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.auth.api.signin.GoogleSignInClient;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.common.api.ApiException;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class MainActivity extends android.app.Activity {
    static final String ACTION_CHECK_IN = "com.mehulhere.antirot.CHECK_IN";
    private static final int PICK_ALARM_SOUND_REQUEST = 42;
    private static final int GOOGLE_SIGN_IN_REQUEST = 43;
    private static final long QUICK_ACTION_REFRESH_MS = 60_000L;

    private SettingsStore settings;
    private TextView status;
    private EditText serverUrl;
    private EditText apiToken;
    private EditText coachDraft;
    private CoachPanel coach;
    private LinearLayout root;
    private boolean showDeveloperSettings = false;
    private long coachSession;
    private boolean googleLoginPending;
    private long runtimeStateRequest;
    private AlertDialog namePrompt;
    private boolean namePromptSent = false;
    private String onboardingName = "";
    private CoachState runtimeState = CoachState.UNKNOWN;
    private final List<String[]> coachLog = new ArrayList<>();
    private final ArrayDeque<QueuedChatMessage> chatQueue = new ArrayDeque<>();
    private final ArrayDeque<File> speechQueue = new ArrayDeque<>();
    private final java.util.Map<Integer, File> voiceMessages = new java.util.HashMap<>();
    private boolean chatQueueProcessing = false;
    private boolean speechQueueProcessing = false;
    private GentleVoiceRecorder voiceRecorder;
    private MediaPlayer voicePlayer;
    private final Handler quickActionRefreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable quickActionRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            refreshRuntimeState();
            quickActionRefreshHandler.postDelayed(this, QUICK_ACTION_REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        settings = new SettingsStore(this);
        voiceRecorder = new GentleVoiceRecorder(this);
        NotificationHelper.ensureChannels(this);
        setContentView(buildView());
        requestNotificationPermissionIfNeeded();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (ACTION_CHECK_IN.equals(intent.getAction()) && coach.settingsOpen()) coach.toggleSettings();
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (Build.VERSION.SDK_INT < 33 && keyCode == KeyEvent.KEYCODE_BACK
                && !event.isCanceled() && coach.settingsOpen()) {
            coach.toggleSettings();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        quickActionRefreshHandler.removeCallbacks(quickActionRefreshRunnable);
        quickActionRefreshHandler.post(quickActionRefreshRunnable);
        AlarmSyncWorker.runNow(this);
    }

    @Override
    protected void onPause() {
        quickActionRefreshHandler.removeCallbacks(quickActionRefreshRunnable);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        clearCoachSession();
        super.onDestroy();
    }

    private void clearCoachSession() {
        // Invalidate callbacks before deleting the clips they may still be processing.
        coachSession++;
        googleLoginPending = false;
        releaseVoicePlayer();
        deleteClip(voiceRecorder.stop());
        voiceMessages.values().forEach(MainActivity::deleteClip);
        speechQueue.forEach(MainActivity::deleteClip);
        voiceMessages.clear();
        speechQueue.clear();
        chatQueue.clear();
        chatQueueProcessing = false;
        speechQueueProcessing = false;
        coachLog.clear();
        coachDraft.setText("");
        runtimeState = CoachState.UNKNOWN;
        onboardingName = "";
        namePromptSent = false;
        if (namePrompt != null) {
            namePrompt.dismiss();
            namePrompt = null;
        }
    }

    private static void deleteClip(File clip) {
        if (clip != null && !clip.delete() && clip.exists()) {
            System.err.println("🔴 FALLBACK: voice clip deletion failed - Reason: file could not be removed - Impact: a temporary recording may remain on this device");
        }
    }

    private View buildView() {
        String existingDraft = coachDraft == null ? "" : coachDraft.getText().toString();
        boolean signedIn = !settings.getApiToken().isEmpty();
        coach = new CoachPanel(this, signedIn, this::signInWithGoogle, this::toggleVoice, this::sendDraftToCoach);
        int top = coach.getPaddingTop(), bottom = coach.getPaddingBottom(), side = coach.getPaddingLeft();
        if (Build.VERSION.SDK_INT >= 35) {
            coach.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(side + safe.left, top + safe.top, side + safe.right, bottom + safe.bottom);
                return insets;
            });
        }
        root = coach.settings;
        status = coach.status;
        coachDraft = coach.draft;
        coachDraft.setText(existingDraft);
        coachDraft.setSelection(existingDraft.length());
        coach.setRecording(voiceRecorder.isRecording());
        for (int i = 0; i < coachLog.size(); i++) {
            String[] entry = coachLog.get(i);
            coach.addMessage(entry[0], entry[1]);
            File file = voiceMessages.get(i);
            if (file != null) coach.addPlayback(button("Play voice message", () -> playVoiceMessage(file)));
        }
        showRuntimeState(runtimeState);
        coach.addThemePicker(settings);
        coach.settingsGroup("Account");
        if (signedIn) root.addView(button("Refresh coach status", this::refreshRuntimeState));
        root.addView(button(signedIn ? "Switch Google account" : "Sign in with Google", this::signInWithGoogle));
        root.addView(button(signedIn ? "Sign out on this device" : "Reset local login", this::resetBackendSession));
        coach.settingsGroup("Alarm sound");
        coach.soundOption(SettingsStore.SOUND_AUTO, "Automatic", () -> setAlarmSoundMode(SettingsStore.SOUND_AUTO));
        coach.soundOption(SettingsStore.SOUND_NORMAL, "Normal", () -> setAlarmSoundMode(SettingsStore.SOUND_NORMAL));
        coach.soundOption(SettingsStore.SOUND_LOUD, "Loud", () -> setAlarmSoundMode(SettingsStore.SOUND_LOUD));
        coach.soundOption(SettingsStore.SOUND_CUSTOM, "Choose a sound…", this::chooseAlarmSound);
        coach.showSound(settings.getAlarmSoundMode());
        coach.settingsGroup("Alarms");
        root.addView(button("Exact alarm permission", this::openExactAlarmPermission));
        root.addView(button("Test normal alarm", () -> scheduleTest("normal")));
        root.addView(button("Test loud alarm", () -> scheduleTest("loud")));
        root.addView(button("Sync alarms", this::pollPending));
        coach.settingsGroup("App usage");
        root.addView(button("Usage access settings", () -> new UsageStatsHelper(this).openUsageAccessSettings()));
        root.addView(button("Last 30 minutes", this::showUsage));
        if (BuildConfig.DEBUG) {
            coach.settingsGroup("Development");
            root.addView(button("Developer settings", this::toggleDeveloperSettings));
        }

        TextView device = new TextView(this);
        device.setText("Device: " + settings.getDeviceId());
        device.setTextColor(getColor(R.color.antirot_muted));
        device.setPadding(0, 24, 0, 12);
        root.addView(device);
        renderDeveloperSettings();
        return coach;
    }

    private EditText input(String hint, String value) {
        EditText editText = new EditText(this);
        editText.setHint(hint);
        editText.setText(value);
        editText.setSingleLine(true);
        editText.setTextColor(getColor(R.color.antirot_text));
        editText.setHintTextColor(getColor(R.color.antirot_muted));
        return editText;
    }

    private Button button(String text, Runnable action) {
        return coach.action(text, false, action);
    }

    private void sendDraftToCoach() {
        String text = coachDraft.getText().toString().trim();
        if (text.isEmpty()) {
            return;
        }
        coachDraft.setText("");
        sendCoachMessage(text);
    }

    private void sendCoachMessage(String message) {
        sendCoachMessage(message, message);
    }

    private void sendCoachMessage(String message, String visibleMessage) {
        String trimmed = message == null ? "" : message.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        String visible = visibleMessage == null ? null : visibleMessage.trim();
        chatQueue.add(new QueuedChatMessage(
                trimmed,
                visible == null || visible.isEmpty() ? null : visible,
                UUID.randomUUID().toString()
        ));
        processChatQueue();
    }

    private void processChatQueue() {
        if (chatQueueProcessing || chatQueue.isEmpty()) {
            return;
        }
        chatQueueProcessing = true;
        QueuedChatMessage queued = chatQueue.poll();
        String message = queued.message;
        if (queued.visibleMessage != null) {
            appendCoach("you", queued.visibleMessage);
        }
        String thinking = chatQueue.isEmpty() ? "Thinking" : "Thinking (" + chatQueue.size() + " queued)";
        if (!voiceRecorder.isRecording() && !speechQueueProcessing) status.setText(thinking);
        long session = coachSession;
        new AntirotApiClient(this).chat(message, queued.requestId, new AntirotApiClient.ChatCallback() {
            @Override
            public void onChat(String reply, CoachState nextRuntimeState) {
                runOnUiThread(() -> {
                    if (session != coachSession) {
                        return;
                    }
                    appendCoach("coach", reply);
                    if (nextRuntimeState != null) {
                        runtimeStateRequest++;
                        showRuntimeState(nextRuntimeState);
                    }
                    if (thinking.contentEquals(status.getText())) status.setText("");
                    chatQueueProcessing = false;
                    reconcileAlarms();
                    processChatQueue();
                });
            }

            @Override
            public void onResult(String message) {
                runOnUiThread(() -> {
                    if (session != coachSession) {
                        return;
                    }
                    if (!voiceRecorder.isRecording() && !speechQueueProcessing) status.setText(message);
                    appendCoach("system", message);
                    chatQueueProcessing = false;
                    processChatQueue();
                });
            }
        });
    }

    private void appendCoach(String speaker, String message) {
        coachLog.add(new String[] {speaker, message});
        coach.addMessage(speaker, message);
    }

    private void toggleVoice() {
        if (voiceRecorder.isRecording()) {
            File file = voiceRecorder.stop();
            coach.setRecording(false);
            transcribeAndSend(file);
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, 11);
            status.setText("Allow microphone access, then tap the microphone again.");
            return;
        }

        try {
            long session = coachSession;
            voiceRecorder.start(file -> runOnUiThread(() -> {
                if (session != coachSession) {
                    deleteClip(file);
                    return;
                }
                coach.setRecording(false);
                transcribeAndSend(file);
            }));
            coach.setRecording(true);
            status.setText("Listening… Tap stop when you’re done.");
        } catch (Exception error) {
            status.setText("Voice failed: " + error.getMessage());
        }
    }

    private void transcribeAndSend(File file) {
        if (file == null) {
            status.setText("No usable audio captured. Tap the microphone to try again.");
            return;
        }
        speechQueue.add(file);
        if (speechQueueProcessing) status.setText("Transcribing");
        processSpeechQueue();
    }

    private void processSpeechQueue() {
        if (speechQueueProcessing || speechQueue.isEmpty()) {
            return;
        }
        speechQueueProcessing = true;
        long session = coachSession;
        // Keep the active clip in the queue so logout can delete it immediately.
        File file = speechQueue.element();
        int queued = speechQueue.size() - 1;
        String transcribing = queued == 0 ? "Transcribing" : "Transcribing (" + queued + " queued)";
        if (!voiceRecorder.isRecording()) status.setText(transcribing);
        new AntirotApiClient(this).transcribeAudio(file, text -> runOnUiThread(() -> {
            if (session != coachSession) {
                return;
            }
            speechQueue.remove();
            String trimmed = text == null ? "" : text.trim();
            if (trimmed.startsWith("🔴 FALLBACK:")) {
                status.setText(trimmed);
                appendCoach("system", trimmed);
                deleteClip(file);
                speechQueueProcessing = false;
                processSpeechQueue();
                return;
            }
            if (trimmed.isEmpty()) {
                status.setText("No speech detected.");
                deleteClip(file);
                speechQueueProcessing = false;
                processSpeechQueue();
                return;
            }
            appendVoiceMessage(file);
            if (transcribing.contentEquals(status.getText())) status.setText("");
            speechQueueProcessing = false;
            sendCoachMessage(trimmed, null);
            processSpeechQueue();
        }));
    }

    private void showRuntimeState(CoachState state) {
        runtimeState = state;
        coach.showState(state, this::sendCoachMessage);
    }

    private void refreshRuntimeState() {
        if (settings.getApiToken().isEmpty()) return;
        long session = coachSession;
        long request = ++runtimeStateRequest;
        new AntirotApiClient(this).fetchRuntimeState(new AntirotApiClient.RuntimeStateCallback() {
            @Override
            public void onRuntimeState(CoachState state) {
                runOnUiThread(() -> {
                    if (session != coachSession || request != runtimeStateRequest) return;
                    showRuntimeState(state == null ? CoachState.UNKNOWN : state);
                    if (status.getText().toString().startsWith("State unavailable: ")) status.setText("");
                    promptNameIfNeeded();
                });
            }

            @Override
            public void onResult(String message) {
                runOnUiThread(() -> {
                    if (session != coachSession || request != runtimeStateRequest) return;
                    if (!chatQueueProcessing && !speechQueueProcessing && !voiceRecorder.isRecording()) {
                        status.setText("State unavailable: " + message);
                    }
                });
            }
        });
    }

    private void promptNameIfNeeded() {
        if (namePromptSent || (namePrompt != null && namePrompt.isShowing())
                || (!"onboarding".equals(runtimeState.name) && !"unknown".equals(runtimeState.name))) {
            return;
        }
        long session = coachSession;
        EditText input = input("Name", onboardingName);
        namePrompt = new AlertDialog.Builder(this, getResources().getBoolean(R.bool.antirot_light_bars)
                ? android.R.style.Theme_Material_Light_Dialog_Alert : android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Your name")
                .setMessage("The rest can be handled by voice.")
                .setView(input)
                .setPositiveButton("Continue", null)
                .show();
        namePrompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (session != coachSession) {
                return;
            }
            String name = input.getText().toString().trim();
            if (name.isEmpty()) {
                input.setError("Enter your name.");
                return;
            }
            namePrompt.dismiss();
            onboardingName = name;
            namePromptSent = true;
            new AntirotApiClient(this).saveOnboardingProfile(name, reply -> runOnUiThread(() -> {
                if (session != coachSession) {
                    return;
                }
                if (reply.startsWith("🔴 FALLBACK:")) {
                    namePromptSent = false;
                    status.setText(reply);
                    return;
                }
                appendCoach("coach", reply);
                status.setText("");
            }));
        });
    }

    private void appendVoiceMessage(File file) {
        voiceMessages.put(coachLog.size(), file);
        appendCoach("you", "Voice message");
        if (root == null) {
            return;
        }
        Button playButton = button("Play voice message", () -> playVoiceMessage(file));
        coach.addPlayback(playButton);
    }

    private void playVoiceMessage(File file) {
        releaseVoicePlayer();
        try {
            voicePlayer = new MediaPlayer();
            voicePlayer.setDataSource(file.getAbsolutePath());
            voicePlayer.setOnCompletionListener(player -> {
                if (player == voicePlayer) {
                    releaseVoicePlayer();
                }
            });
            voicePlayer.prepare();
            voicePlayer.start();
        } catch (Exception error) {
            releaseVoicePlayer();
            status.setText("Could not play voice message: " + error.getMessage());
        }
    }

    private void releaseVoicePlayer() {
        if (voicePlayer != null) {
            voicePlayer.release();
            voicePlayer = null;
        }
    }

    private static final class QueuedChatMessage {
        final String message;
        final String visibleMessage;
        final String requestId;

        QueuedChatMessage(String message, String visibleMessage, String requestId) {
            this.message = message;
            this.visibleMessage = visibleMessage;
            this.requestId = requestId;
        }
    }

    private void saveSettings() {
        if (serverUrl == null || apiToken == null) return;
        String url = SettingsStore.normalizeServerUrl(serverUrl.getText().toString());
        String token = apiToken.getText().toString().trim();
        boolean changedServer = !url.replaceAll("/+$", "").equals(settings.getServerUrl().replaceAll("/+$", ""));
        if (changedServer || !token.equals(settings.getApiToken())) {
            if (changedServer && token.equals(settings.getApiToken())) token = "";
            // A development token may already be bound to the displayed device ID.
            replaceSession(url, token, changedServer ? UUID.randomUUID().toString() : settings.getDeviceId(), null);
        }
        status.setText("Settings saved. Device: " + settings.getDeviceId());
    }

    private void replaceSession(String url, String token, String deviceId, AntirotApiClient.GoogleLogin login) {
        clearCoachSession();
        new AlarmScheduler(this).replaceSession(settings, url, token, deviceId, login);
        serverUrl = null;
        apiToken = null;
        setContentView(buildView());
        if (!token.isEmpty()) {
            AlarmSyncWorker.schedule(this);
            reconcileAlarms();
            refreshRuntimeState();
        }
    }

    private AntirotApiClient.GoogleCallback googleCallback(AntirotApiClient api) {
        long session = coachSession;
        return new AntirotApiClient.GoogleCallback() {
            @Override
            public void onSignedIn(AntirotApiClient.GoogleLogin login) {
                runOnUiThread(() -> {
                    if (session != coachSession) return;
                    googleLoginPending = false;
                    if (!api.isCurrentSession(MainActivity.this)) return;
                    replaceSession(settings.getServerUrl(), login.deviceToken, login.deviceId, login);
                    status.setText("Signed in with Google");
                });
            }

            @Override
            public void onResult(String message) {
                runOnUiThread(() -> {
                    if (session != coachSession) return;
                    googleLoginPending = false;
                    if (api.isCurrentSession(MainActivity.this)) status.setText(message);
                });
            }
        };
    }

    private void signInWithGoogle() {
        if (googleLoginPending) return;
        if (BuildConfig.GOOGLE_WEB_CLIENT_ID.trim().isEmpty()) {
            status.setText("Google sign-in is not configured in this build.");
            return;
        }
        GoogleSignInOptions options = new GoogleSignInOptions.Builder(
                GoogleSignInOptions.DEFAULT_SIGN_IN
        )
                .requestId()
                .requestEmail()
                .requestIdToken(BuildConfig.GOOGLE_WEB_CLIENT_ID)
                .build();
        GoogleSignInClient client = GoogleSignIn.getClient(this, options);
        startActivityForResult(client.getSignInIntent(), GOOGLE_SIGN_IN_REQUEST);
    }

    private void finishGoogleSignIn(Intent data) {
        try {
            GoogleSignInAccount account = GoogleSignIn
                    .getSignedInAccountFromIntent(data)
                    .getResult(ApiException.class);
            String idToken = account.getIdToken();
            if (idToken == null || idToken.trim().isEmpty()) {
                status.setText("Google returned no ID token.");
                return;
            }
            status.setText("Completing Google sign-in...");
            if (googleLoginPending) return;
            String googleId = account.getId();
            String userId = settings.googleUserId();
            boolean renew = AntirotApiClient.GoogleLogin.canRenew(settings.isRegistered(),
                    settings.getApiToken(), userId, settings.googleAccountId(), googleId);
            boolean firstLogin = settings.getApiToken().isEmpty() && !settings.isRegistered();
            String loginDeviceId = renew || firstLogin ? settings.getDeviceId() : UUID.randomUUID().toString();
            AntirotApiClient api = new AntirotApiClient(this);
            googleLoginPending = true;
            api.signInWithGoogle(idToken, loginDeviceId, googleId, renew ? userId : null, googleCallback(api));
        } catch (ApiException error) {
            status.setText("Google sign-in failed: " + error.getStatusCode());
        }
    }

    private void scheduleTest(String severity) {
        AlarmScheduler.ScheduleResult result = new AlarmScheduler(this).schedule(AlarmJob.test(severity));
        status.setText(result.message);
    }

    private void openExactAlarmPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM));
        } else {
            status.setText("Exact alarm permission is already available on this Android version.");
        }
    }

    private void chooseAlarmSound() {
        Intent intent = new Intent(RingtoneManager.ACTION_RINGTONE_PICKER);
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM);
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Choose Antirot alarm sound");
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false);
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true);
        String existing = settings.getAlarmSoundUri();
        Uri current = existing.isEmpty() ? RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) : Uri.parse(existing);
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, current);
        startActivityForResult(intent, PICK_ALARM_SOUND_REQUEST);
    }

    private void clearAlarmSound() {
        setAlarmSoundMode(SettingsStore.SOUND_AUTO);
    }

    private void setAlarmSoundMode(String mode) {
        settings.setAlarmSoundMode(mode);
        coach.showSound(mode);
        if (!SettingsStore.SOUND_CUSTOM.equals(mode)) {
            settings.setAlarmSoundUri("");
        }
        status.setText("Alarm sound updated.");
    }

    private void pollPending() {
        if (settings.getApiToken().isEmpty()) {
            status.setText("Sign in to sync alarms.");
            return;
        }
        reconcileAlarms();
        status.setText("Alarm sync requested.");
    }

    private void reconcileAlarms() {
        AlarmSyncWorker.runNow(this);
    }

    private void showUsage() {
        UsageSummary summary = new UsageStatsHelper(this).lastThirtyMinutes();
        status.setText(summary.format());
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, 10);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AlarmManager manager = getSystemService(AlarmManager.class);
            if (manager != null && !manager.canScheduleExactAlarms()) {
                statusMessageLater("Exact alarm permission may be needed for reliable alarms.");
            }
        }
    }

    private void toggleDeveloperSettings() {
        showDeveloperSettings = !showDeveloperSettings;
        serverUrl = null;
        apiToken = null;
        setContentView(buildView());
        coach.toggleSettings();
    }

    private void renderDeveloperSettings() {
        if (!BuildConfig.DEBUG) {
            showDeveloperSettings = false;
            return;
        }
        if (root == null) {
            return;
        }
        if (!showDeveloperSettings) {
            return;
        }
        if (serverUrl != null || apiToken != null) {
            return;
        }

        coach.settingsGroup("Backend");

        serverUrl = input("Antirot backend URL", settings.getServerUrl());
        apiToken = input("Development API token", settings.getApiToken());
        apiToken.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(serverUrl);
        root.addView(apiToken);
        root.addView(button("Save developer settings", this::saveSettings));
        root.addView(button("Reset backend to api.antirot.org", this::resetBackendUrl));
        root.addView(button("Reset backend session", this::resetBackendSession));
    }

    private void resetBackendUrl() {
        if (!SettingsStore.DEFAULT_SERVER_URL.equals(settings.getServerUrl().replaceAll("/+$", ""))) {
            resetBackendSession();
            return;
        }
        if (serverUrl != null) {
            serverUrl.setText(SettingsStore.DEFAULT_SERVER_URL);
        }
        status.setText("Backend reset. " + statusText());
    }

    private void resetBackendSession() {
        clearCoachSession();
        new AlarmScheduler(this).resetBackendSession(settings);
        serverUrl = null;
        apiToken = null;
        setContentView(buildView());
        status.setText("Backend session reset. Sign in with Google again.");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == GOOGLE_SIGN_IN_REQUEST) {
            finishGoogleSignIn(data);
            return;
        }
        if (requestCode != PICK_ALARM_SOUND_REQUEST || resultCode != RESULT_OK || data == null) {
            return;
        }
        Uri picked = data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
        if (picked == null) {
            status.setText("No alarm sound selected.");
            return;
        }
        settings.setAlarmSoundUri(picked.toString());
        settings.setAlarmSoundMode(SettingsStore.SOUND_CUSTOM);
        coach.showSound(SettingsStore.SOUND_CUSTOM);
        status.setText("Custom alarm sound selected.");
    }

    private String statusText() {
        String sound = NotificationHelper.soundLabel(this);
        return "Device: " + settings.getDeviceId() + "\nAlarm sound: " + sound;
    }

    private void statusMessageLater(String message) {
        getWindow().getDecorView().postDelayed(() -> {
            if (status != null) {
                status.setText(message);
            }
        }, 300);
    }
}
