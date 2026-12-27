package com.mehulhere.antirot;

import android.app.NotificationManager;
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
    private static final Set<String> OPEN_ALARM_IDS = new HashSet<>();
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
        if (!new AlarmScheduler(this).isTracked(alarm) || !OPEN_ALARM_IDS.add(alarm.id)) {
            finish();
            return;
        }
        ownsAlarm = true;
        setContentView(buildView());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!ownsAlarm || !new AlarmScheduler(this).isTracked(alarm)) {
            finish();
            return;
        }
        resumed = true;
        if (!actionInProgress) startSound();
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopSound();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopSound();
        if (ownsAlarm) OPEN_ALARM_IDS.remove(alarm.id);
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
        AlarmScheduler scheduler = new AlarmScheduler(this);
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
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.cancel(alarm.id.hashCode());
        }
        AntirotApiClient api = new AntirotApiClient(this);
        api.acknowledge(alarm.id, action, minutes, message -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || !api.isCurrentSession(this) || !scheduler.isTracked(alarm)) {
                finish();
                return;
            }
            if (message.startsWith("🔴 FALLBACK:")) {
                Toast.makeText(this, "Alarm action failed; tap again to retry. " + message, Toast.LENGTH_LONG).show();
                actionInProgress = false;
                startSound();
                return;
            }
            scheduler.runInCurrentSession(api, () -> scheduler.cancelSeries(java.util.Collections.singleton(alarm.seriesId)));
            reconcileAfterAction();
        }));
    }

    private void reconcileAfterAction() {
        AlarmSyncWorker.runNow(this);
        finish();
    }

    private void startSound() {
        if (!resumed || player != null) return;
        try {
            player = MediaPlayer.create(this, NotificationHelper.alarmSound(this, alarm.severity));
            if (player != null) {
                player.setLooping(!"normal".equals(alarm.severity));
                player.start();
            }
        } catch (Exception error) {
            System.err.println("🔴 FALLBACK: alarm playback failed - Reason: " + error.getMessage() + " - Impact: visual alarm only");
        }
    }

    private void stopSound() {
        if (player != null) {
            player.stop();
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
