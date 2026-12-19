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
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
    private static final int PICK_ALARM_SOUND_REQUEST = 42;
    private static final int GOOGLE_SIGN_IN_REQUEST = 43;
    private static final long QUICK_ACTION_REFRESH_MS = 60_000L;

    private SettingsStore settings;
    private TextView status;
    private EditText serverUrl;
    private EditText apiToken;
    private EditText coachDraft;
    private TextView coachTranscript;
    private Button voiceButton;
    private LinearLayout quickActionRow;
    private LinearLayout root;
    private boolean showDeveloperSettings = false;
    private long coachSession;
    private AlertDialog namePrompt;
    private boolean namePromptSent = false;
    private String onboardingName = "";
    private String runtimeState = "unknown";
    private final StringBuilder coachLog = new StringBuilder();
    private final ArrayDeque<QueuedChatMessage> chatQueue = new ArrayDeque<>();
    private final ArrayDeque<File> speechQueue = new ArrayDeque<>();
    private final List<File> voiceMessages = new ArrayList<>();
    private boolean chatQueueProcessing = false;
    private boolean speechQueueProcessing = false;
    private GentleVoiceRecorder voiceRecorder;
    private MediaPlayer voicePlayer;
    private final Handler quickActionRefreshHandler = new Handler(Looper.getMainLooper());
    private final Runnable quickActionRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            renderQuickActions();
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
        refreshRuntimeState();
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
        releaseVoicePlayer();
        deleteClip(voiceRecorder.stop());
        voiceMessages.forEach(MainActivity::deleteClip);
        speechQueue.forEach(MainActivity::deleteClip);
        voiceMessages.clear();
        speechQueue.clear();
        chatQueue.clear();
        chatQueueProcessing = false;
        speechQueueProcessing = false;
        coachLog.setLength(0);
        coachDraft.setText("");
        runtimeState = "unknown";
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

    private ScrollView buildView() {
        ScrollView scroll = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(36, 48, 36, 48);
        root.setBackgroundColor(0xFF101418);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Antirot");
        title.setTextColor(0xFFF5F7FA);
        title.setTextSize(32);
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Phone alarm client. The coach is on the VPS; this device makes noise.");
        subtitle.setTextColor(0xFFA7B0BA);
        subtitle.setPadding(0, 8, 0, 24);
        root.addView(subtitle);

        TextView backend = new TextView(this);
        backend.setText("Backend: api.antirot.org");
        backend.setTextColor(0xFFA7B0BA);
        backend.setPadding(0, 0, 0, 16);
        root.addView(backend);

        renderCoachSurface();

        root.addView(button("Sign in with Google", this::signInWithGoogle));
        root.addView(button("Reset local login", this::resetBackendSession));
        root.addView(button("Use auto normal/loud sounds", () -> setAlarmSoundMode(SettingsStore.SOUND_AUTO)));
        root.addView(button("Use bundled normal sound", () -> setAlarmSoundMode(SettingsStore.SOUND_NORMAL)));
        root.addView(button("Use bundled loud sound", () -> setAlarmSoundMode(SettingsStore.SOUND_LOUD)));
        root.addView(button("Choose custom alarm sound", this::chooseAlarmSound));
        root.addView(button("Grant exact alarm permission", this::openExactAlarmPermission));
        root.addView(button("Schedule normal test alarm", () -> scheduleTest("normal")));
        root.addView(button("Schedule loud test alarm", () -> scheduleTest("loud")));
        root.addView(button("Poll pending VPS alarms", this::pollPending));
        root.addView(button("Open usage access settings", () -> new UsageStatsHelper(this).openUsageAccessSettings()));
        root.addView(button("Show last 30 min usage", this::showUsage));
        if (BuildConfig.DEBUG) {
            root.addView(button("Developer settings", this::toggleDeveloperSettings));
        }

        status = new TextView(this);
        status.setTextColor(0xFFF5F7FA);
        status.setPadding(0, 24, 0, 0);
        status.setText(statusText());
        root.addView(status);
        renderDeveloperSettings();
        return scroll;
    }

    private EditText input(String hint, String value) {
        EditText editText = new EditText(this);
        editText.setHint(hint);
        editText.setText(value);
        editText.setSingleLine(true);
        editText.setTextColor(0xFFF5F7FA);
        editText.setHintTextColor(0xFFA7B0BA);
        return editText;
    }

    private Button button(String text, Runnable action) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void renderCoachSurface() {
        TextView heading = new TextView(this);
        heading.setText("Coach chat");
        heading.setTextColor(0xFFF5F7FA);
        heading.setTextSize(22);
        heading.setPadding(0, 18, 0, 8);
        root.addView(heading);

        TextView state = new TextView(this);
        state.setText("State: " + runtimeState);
        state.setTextColor(0xFFA7B0BA);
        state.setPadding(0, 0, 0, 8);
        root.addView(state);

        quickActionRow = new LinearLayout(this);
        quickActionRow.setOrientation(LinearLayout.VERTICAL);
        root.addView(quickActionRow);
        renderQuickActions();

        coachTranscript = new TextView(this);
        coachTranscript.setText(coachLog.length() == 0
                ? "Antirot is ready. Speak or send a short check-in."
                : coachLog.toString());
        coachTranscript.setTextColor(0xFFF5F7FA);
        coachTranscript.setPadding(0, 10, 0, 8);
        root.addView(coachTranscript);
        for (File file : voiceMessages) {
            root.addView(button("Play voice message", () -> playVoiceMessage(file)));
        }

        voiceButton = button("Speak", this::toggleVoice);
        root.addView(voiceButton);

        coachDraft = input("Speak or type the user's next message", "");
        root.addView(coachDraft);
        root.addView(button("Send to coach", this::sendDraftToCoach));
        root.addView(button("Refresh state options", this::refreshRuntimeState));
    }

    private void renderQuickActions() {
        if (quickActionRow == null) {
            return;
        }
        quickActionRow.removeAllViews();
        List<CoachQuickAction> actions = CoachQuickAction.forState(runtimeState);
        if (actions.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No quick actions for this state.");
            empty.setTextColor(0xFFA7B0BA);
            quickActionRow.addView(empty);
            return;
        }
        for (CoachQuickAction action : actions) {
            quickActionRow.addView(button(action.title, () -> handleQuickAction(action)));
        }
    }

    private void handleQuickAction(CoachQuickAction action) {
        if (action.fillsDraft) {
            coachDraft.setText(action.message);
            coachDraft.setSelection(coachDraft.getText().length());
            status.setText("Finish the sentence.");
            return;
        }
        sendCoachMessage(action.message);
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
        status.setText(chatQueue.isEmpty() ? "Thinking" : "Thinking (" + chatQueue.size() + " queued)");
        long session = coachSession;
        new AntirotApiClient(this).chat(message, queued.requestId, new AntirotApiClient.ChatCallback() {
            @Override
            public void onChat(String reply, String nextRuntimeState) {
                runOnUiThread(() -> {
                    if (session != coachSession) {
                        return;
                    }
                    appendCoach("coach", reply);
                    if (nextRuntimeState != null && !nextRuntimeState.trim().isEmpty()) {
                        runtimeState = nextRuntimeState.trim();
                    }
                    status.setText("Ready");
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
                    status.setText(message);
                    appendCoach("system", message);
                    chatQueueProcessing = false;
                    processChatQueue();
                });
            }
        });
    }

    private void appendCoach(String speaker, String message) {
        coachLog.append(speaker).append(": ").append(message).append("\n\n");
        if (coachTranscript != null) {
            coachTranscript.setText(coachLog.toString());
        }
    }

    private void toggleVoice() {
        if (voiceRecorder.isRecording()) {
            File file = voiceRecorder.stop();
            voiceButton.setText("Speak");
            if (file != null) {
                transcribeAndSend(file);
            }
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, 11);
            status.setText("Grant microphone permission, then tap Speak again.");
            return;
        }

        try {
            long session = coachSession;
            voiceRecorder.start(file -> runOnUiThread(() -> {
                if (session != coachSession) {
                    deleteClip(file);
                    return;
                }
                voiceButton.setText("Speak");
                transcribeAndSend(file);
            }));
            voiceButton.setText("Stop");
            status.setText("Listening: 10s minimum, gentle silence cutoff.");
        } catch (Exception error) {
            status.setText("Voice failed: " + error.getMessage());
        }
    }

    private void transcribeAndSend(File file) {
        speechQueue.add(file);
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
        status.setText(queued == 0 ? "Transcribing" : "Transcribing (" + queued + " queued)");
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
            sendCoachMessage(trimmed, null);
            speechQueueProcessing = false;
            processSpeechQueue();
        }));
    }

    private void refreshRuntimeState() {
        long session = coachSession;
        new AntirotApiClient(this).fetchRuntimeState(new AntirotApiClient.RuntimeStateCallback() {
            @Override
            public void onRuntimeState(String state) {
                runOnUiThread(() -> {
                    if (session != coachSession) {
                        return;
                    }
                    runtimeState = state == null || state.trim().isEmpty() ? "unknown" : state.trim();
                    setContentView(buildView());
                    status.setText("State refreshed: " + runtimeState);
                    promptNameIfNeeded();
                });
            }

            @Override
            public void onResult(String message) {
                runOnUiThread(() -> {
                    if (session != coachSession) {
                        return;
                    }
                    runtimeState = "unknown";
                    renderQuickActions();
                    if (status != null) {
                        status.setText("State unavailable: " + message);
                    }
                });
            }
        });
    }

    private void promptNameIfNeeded() {
        if (namePromptSent || (!"onboarding".equals(runtimeState) && !"unknown".equals(runtimeState))) {
            return;
        }
        long session = coachSession;
        EditText input = input("Name", onboardingName);
        namePrompt = new AlertDialog.Builder(this)
                .setTitle("Your name")
                .setMessage("The rest can be handled by voice.")
                .setView(input)
                .setPositiveButton("Continue", (dialog, which) -> {
                    if (session != coachSession) {
                        return;
                    }
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        status.setText("Add the user's name first.");
                        promptNameIfNeeded();
                        return;
                    }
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
                        status.setText("Ready");
                    }));
                })
                .show();
    }

    private void appendVoiceMessage(File file) {
        voiceMessages.add(file);
        appendCoach("you", "Voice message");
        if (root == null) {
            return;
        }
        Button playButton = button("Play voice message", () -> playVoiceMessage(file));
        root.addView(playButton);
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
        if (serverUrl != null) {
            settings.setServerUrl(serverUrl.getText().toString());
        }
        if (apiToken != null) {
            settings.setApiToken(apiToken.getText().toString());
        }
        status.setText("Settings saved. Device: " + settings.getDeviceId());
    }

    private void registerDevice() {
        saveSettings();
        new AntirotApiClient(this).registerDevice(registrationCallback(false));
    }

    private AntirotApiClient.RegistrationCallback registrationCallback(boolean googleSignIn) {
        long session = coachSession;
        return new AntirotApiClient.RegistrationCallback() {
            @Override
            public void onRegistered(String deviceToken) {
                runOnUiThread(() -> {
                    if (session != coachSession) {
                        return;
                    }
                    if (!deviceToken.isEmpty()) {
                        settings.setApiToken(deviceToken);
                    }
                    settings.setRegistered(true);
                    if (googleSignIn) {
                        clearCoachSession();
                        serverUrl = null;
                        apiToken = null;
                        setContentView(buildView());
                        AlarmSyncWorker.schedule(MainActivity.this);
                        AlarmSyncWorker.runNow(MainActivity.this);
                        refreshRuntimeState();
                    }
                    status.setText(googleSignIn ? "Signed in with Google" : "Registered device");
                });
            }

            @Override
            public void onResult(String message) {
                runOnUiThread(() -> {
                    if (session == coachSession) {
                        status.setText(message);
                    }
                });
            }
        };
    }

    private void signInWithGoogle() {
        if (BuildConfig.GOOGLE_WEB_CLIENT_ID.trim().isEmpty()) {
            status.setText("Google sign-in is not configured in this build.");
            return;
        }
        GoogleSignInOptions options = new GoogleSignInOptions.Builder(
                GoogleSignInOptions.DEFAULT_SIGN_IN
        )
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
            new AntirotApiClient(this).signInWithGoogle(idToken, registrationCallback(true));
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
        if (!SettingsStore.SOUND_CUSTOM.equals(mode)) {
            settings.setAlarmSoundUri("");
        }
        status.setText("Alarm sound changed. " + statusText());
    }

    private void pollPending() {
        saveSettings();
        reconcileAlarms();
    }

    private void reconcileAlarms() {
        AntirotApiClient api = new AntirotApiClient(this);
        api.fetchPendingAlarms(new AntirotApiClient.AlarmCallback() {
            @Override
            public void onAlarms(List<AlarmJob> alarms, List<String> cancelledSeriesIds, List<String> cancelledAlarmIds) {
                AlarmScheduler scheduler = new AlarmScheduler(MainActivity.this);
                scheduler.cancelSeries(cancelledSeriesIds);
                for (String alarmId : cancelledAlarmIds) {
                    scheduler.cancelAlarm(alarmId);
                }
                List<AlarmJob> scheduled = new java.util.ArrayList<>();
                for (AlarmJob alarm : alarms) {
                    AlarmScheduler.ScheduleResult result = scheduler.schedule(alarm);
                    if (result.scheduled) {
                        scheduled.add(alarm);
                    } else {
                        runOnUiThread(() -> status.setText("Alarm scheduling will retry: " + result.message));
                    }
                }
                api.reconcileAlarms(scheduled, cancelledSeriesIds, message -> runOnUiThread(() -> {
                    if (message.startsWith("🔴 FALLBACK:")) {
                        status.setText("Alarm reconciliation will retry: " + message);
                    } else {
                        status.setText("Scheduled " + scheduled.size() + " alarm(s); cancelled obsolete series.");
                    }
                }));
            }

            @Override
            public void onResult(String message) {
                runOnUiThread(() -> status.setText(message));
            }
        });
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

        TextView heading = new TextView(this);
        heading.setText("Developer settings");
        heading.setTextColor(0xFFF5F7FA);
        heading.setPadding(0, 28, 0, 8);
        root.addView(heading);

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
        settings.setServerUrl(SettingsStore.DEFAULT_SERVER_URL);
        if (serverUrl != null) {
            serverUrl.setText(SettingsStore.DEFAULT_SERVER_URL);
        }
        status.setText("Backend reset. " + statusText());
    }

    private void resetBackendSession() {
        clearCoachSession();
        settings.resetBackendSession();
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
        status.setText("Selected alarm sound. " + statusText());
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
