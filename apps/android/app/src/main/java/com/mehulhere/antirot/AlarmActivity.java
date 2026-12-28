package com.mehulhere.antirot;

import android.os.Handler;
import android.os.Looper;
import android.content.Context;
import android.content.Intent;
import android.media.MediaPlayer;
import android.graphics.Typeface;
import android.widget.ScrollView;
import android.widget.ImageView;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashSet;
import java.util.Set;

public class AlarmActivity extends android.app.Activity {
    private static final Set<AlarmJob> OPEN_ALARMS = new HashSet<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable checkAlarm = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (!scheduler.isTracked(alarm)) {
                stopSound();
                finish();
                return;
            }
            handler.postDelayed(this, Math.max(1L, Math.min(1000L, alarm.expiresAtMillis - System.currentTimeMillis())));
        }
    };
    private AlarmScheduler scheduler;
    private MediaPlayer player;
    private AlarmJob alarm;
    private boolean actionInProgress;
    private boolean ownsAlarm;
    private boolean resumed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON |
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );
        alarm = AlarmReceiver.fromIntent(getIntent());
        scheduler = new AlarmScheduler(this);
        if (!scheduler.isTracked(alarm) || OPEN_ALARMS.stream().anyMatch(alarm::sameSchedule)) {
            finish();
            return;
        }
        OPEN_ALARMS.add(alarm);
        ownsAlarm = true;
        setContentView(buildView());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!ownsAlarm || !scheduler.isTracked(alarm)) {
            finish();
            return;
        }
        resumed = true;
        handler.post(checkAlarm);
        if (!actionInProgress) startSound();
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(checkAlarm);
        stopSound();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopSound();
        if (ownsAlarm) OPEN_ALARMS.remove(alarm);
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private ScrollView buildView() {
        ScrollView screen = new ScrollView(this);
        screen.setFillViewport(true);
        screen.setFitsSystemWindows(true);
        screen.setBackgroundColor(getColor(R.color.antirot_background));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(dp(24), dp(32), dp(24), dp(32));
        screen.addView(root);

        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_antirot);
        mark.setContentDescription("Antirot");
        root.addView(mark, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView title = new TextView(this);
        title.setText(alarm.title == null ? "Antirot" : alarm.title);
        title.setTextColor(getColor(R.color.antirot_text));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(0, dp(16), 0, 0);
        title.setTextSize(30);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView message = new TextView(this);
        message.setText(alarm.message == null ? "Come back." : alarm.message);
        message.setTextColor(getColor(R.color.antirot_muted));
        message.setTextSize(18);
        message.setGravity(Gravity.CENTER);
        message.setPadding(0, dp(12), 0, dp(40));
        root.addView(message);

        root.addView(CoachPanel.action(this, "I'm awake", true, () -> finishWithAction("ack", 0)));
        root.addView(snoozeButton("Snooze · 9 min", 9));
        root.addView(snoozeButton("Need more time · 15 min", 15));
        return screen;
    }

    private Button snoozeButton(String label, int minutes) {
        Button button = CoachPanel.action(this, label, false, () -> finishWithAction("snooze", minutes));
        button.setGravity(Gravity.CENTER);
        return button;
    }

    private void finishWithAction(String action, int minutes) {
        if (actionInProgress) return;
        if (!scheduler.isTracked(alarm)) {
            finish();
            return;
        }
        actionInProgress = true;
        stopSound();
        if (alarm.isLocalTest()) {
            if (minutes > 0) {
                AlarmScheduler.ScheduleResult result = scheduler.schedule(alarm.localSnooze(minutes));
                if (!result.scheduled) {
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                    actionInProgress = false;
                    startSound();
                    return;
                }
            }
            scheduler.cancelAlarm(alarm.id);
            finish();
            return;
        }
        AntirotApiClient api = new AntirotApiClient(this);
        api.acknowledge(alarm.id, action, minutes, (inactive, failure) -> runOnUiThread(() -> {
            if (failure == null) {
                scheduler.runInCurrentSession(api, () -> {
                    if (inactive) {
                        if (scheduler.isTracked(alarm)) scheduler.cancelAlarm(alarm.id);
                    } else {
                        scheduler.cancelGeneration(alarm);
                    }
                    reconcileAfterAction();
                });
                if (!isDestroyed() && !isFinishing()) {
                    if (inactive) Toast.makeText(this, "Alarm no longer active", Toast.LENGTH_SHORT).show();
                    finish();
                }
                return;
            }
            if (isFinishing() || isDestroyed()) return;
            if (!api.isCurrentSession(this) || !scheduler.isTracked(alarm)) {
                finish();
                return;
            }
            Toast.makeText(this, "Alarm action failed; tap again to retry. " + failure, Toast.LENGTH_LONG).show();
            actionInProgress = false;
            startSound();
        }));
    }

    private void reconcileAfterAction() {
        AlarmSyncWorker.runNow(getApplicationContext());
    }

    private void startSound() {
        if (!resumed || player != null) return;
        try {
            play(NotificationHelper.alarmSound(this, alarm.severity));
        } catch (RuntimeException error) {
            stopSound();
            try {
                play(NotificationHelper.bundledAlarmSound(this, alarm.severity));
                Toast.makeText(this, "Selected alarm sound unavailable. Playing bundled sound.", Toast.LENGTH_LONG).show();
            } catch (RuntimeException fallback) {
                stopSound();
                Toast.makeText(this, "Alarm audio unavailable. Visual alarm only.", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void play(android.net.Uri sound) {
        player = MediaPlayer.create(this, sound);
        if (player == null) throw new IllegalStateException("Alarm audio unavailable");
        player.setLooping(!"normal".equals(alarm.severity));
        player.start();
    }

    private void stopSound() {
        if (player != null) {
            player.release();
            player = null;
        }
    }

    public static Intent intent(Context context, AlarmJob alarm) {
        Intent intent = new Intent(context, AlarmActivity.class);
        AlarmReceiver.putAlarm(intent, alarm);
        return intent;
    }
}
