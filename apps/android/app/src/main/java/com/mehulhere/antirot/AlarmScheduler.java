package com.mehulhere.antirot;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;
import java.util.Map;

public class AlarmScheduler {
    private static final String TAG = "AntirotAlarms";
    private static final String ALARM_KEY = "alarm:";
    private static final Object LOCK = new Object();

    public static final class ScheduleResult {
        public final boolean scheduled;
        public final String message;

        ScheduleResult(boolean scheduled, String message) {
            this.scheduled = scheduled;
            this.message = message;
        }
    }

    private final Context context;
    private final AlarmManager alarmManager;
    private final SharedPreferences scheduled;

    public AlarmScheduler(Context context) {
        this.context = context.getApplicationContext();
        this.alarmManager = this.context.getSystemService(AlarmManager.class);
        this.scheduled = this.context.getSharedPreferences("scheduled_alarms", Context.MODE_PRIVATE);
    }

    public ScheduleResult schedule(AlarmJob alarm) {
        synchronized (LOCK) {
            return scheduleLocked(alarm);
        }
    }

    boolean canScheduleAlarms() {
        return alarmManager != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || alarmManager.canScheduleExactAlarms());
    }

    private ScheduleResult scheduleLocked(AlarmJob alarm) {
        if (alarmManager == null) {
            return new ScheduleResult(false, "AlarmManager unavailable.");
        }
        if (alarm.expiresAtMillis <= System.currentTimeMillis()) {
            return new ScheduleResult(false, "Alarm has expired.");
        }
        if (!canScheduleAlarms()) {
            return new ScheduleResult(false, "Exact alarm permission is required in the foreground.");
        }

        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent receiver = PendingIntent.getBroadcast(context, alarm.id.hashCode(), AlarmReceiver.intent(context, alarm), flags);
        PendingIntent showIntent = PendingIntent.getActivity(context, alarm.id.hashCode(), AlarmActivity.intent(context, alarm), flags);
        try {
            String record = alarm.toLocalJson().toString();
            alarmManager.setAlarmClock(new AlarmManager.AlarmClockInfo(alarm.fireAtMillis, showIntent), receiver);
            String key = ALARM_KEY + alarm.id;
            if (!record.equals(scheduled.getString(key, null)) && !scheduled.edit().putString(key, record).commit()) {
                cancelAlarm(alarm.id);
                return new ScheduleResult(false, "Could not save alarm for restart.");
            }
        } catch (JSONException | SecurityException error) {
            return new ScheduleResult(false, "Could not schedule alarm: " + error.getMessage());
        }
        return new ScheduleResult(true, "Scheduled " + alarm.title);
    }

    boolean runInCurrentSession(AntirotApiClient api, Runnable action) {
        synchronized (LOCK) {
            if (!api.isCurrentSession(context)) return false;
            action.run();
            return true;
        }
    }

    public boolean isTracked(AlarmJob alarm) {
        synchronized (LOCK) {
            return alarm.id != null && alarm.expiresAtMillis > System.currentTimeMillis()
                    && scheduled.contains(ALARM_KEY + alarm.id);
        }
    }

    public void restoreStoredAlarms() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, ?> entry : scheduled.getAll().entrySet()) {
                if (!entry.getKey().startsWith(ALARM_KEY) || !(entry.getValue() instanceof String)) continue;
                String record = (String) entry.getValue();
                if (!record.startsWith("{")) continue;
                try {
                    AlarmJob alarm = AlarmJob.fromJson(new JSONObject(record));
                    if (alarm.fireAtMillis <= now || alarm.expiresAtMillis <= now) {
                        cancelAlarm(alarm.id);
                        continue;
                    }
                    ScheduleResult result = scheduleLocked(alarm);
                    if (!result.scheduled) Log.w(TAG, "Alarm restore pending: " + result.message);
                } catch (JSONException error) {
                    Log.w(TAG, "Invalid saved alarm record; restore skipped.", error);
                }
            }
        }
    }

    boolean hasLegacyAlarms() {
        return scheduled.getAll().entrySet().stream().anyMatch(entry ->
                entry.getKey().startsWith(ALARM_KEY) && entry.getValue() instanceof String
                        && !((String) entry.getValue()).startsWith("{"));
    }

    void restoreLegacyAlarms(AntirotApiClient api, Collection<AlarmJob> alarms) {
        runInCurrentSession(api, () -> {
            long now = System.currentTimeMillis();
            for (AlarmJob alarm : alarms) {
                String legacySeriesId = scheduled.getString(ALARM_KEY + alarm.id, null);
                if (alarm.seriesId.equals(legacySeriesId) && alarm.fireAtMillis > now && alarm.expiresAtMillis > now) {
                    ScheduleResult result = scheduleLocked(alarm);
                    if (!result.scheduled) Log.w(TAG, "Legacy alarm restore pending: " + result.message);
                }
            }
        });
    }

    public int cancelSeries(Collection<String> seriesIds) {
        synchronized (LOCK) {
            int count = 0;
            for (Map.Entry<String, ?> entry : scheduled.getAll().entrySet()) {
                if (!entry.getKey().startsWith(ALARM_KEY) || !(entry.getValue() instanceof String)) continue;
                String record = (String) entry.getValue();
                String seriesId = record;
                if (record.startsWith("{")) {
                    try {
                        seriesId = new JSONObject(record).getString("seriesId");
                    } catch (JSONException error) {
                        Log.w(TAG, "Could not read saved alarm series.", error);
                        continue;
                    }
                }
                if (seriesIds.contains(seriesId)) {
                    cancelAlarm(entry.getKey().substring(ALARM_KEY.length()));
                    count++;
                }
            }
            return count;
        }
    }

    void resetBackendSession(SettingsStore settings) {
        synchronized (LOCK) {
            settings.resetBackendSession();
            cancelAll();
        }
    }

    private void cancelAll() {
        for (String key : scheduled.getAll().keySet()) {
            if (key.startsWith(ALARM_KEY)) cancelAlarm(key.substring(ALARM_KEY.length()));
        }
    }

    public void cancelAlarm(String alarmId) {
        synchronized (LOCK) {
            int requestCode = alarmId.hashCode();
            int flags = PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE;
            AlarmJob reference = new AlarmJob(alarmId, "test", "normal", "", "", 0L, false);
            PendingIntent receiver = PendingIntent.getBroadcast(context, requestCode, AlarmReceiver.intent(context, reference), flags);
            if (receiver != null) {
                if (alarmManager != null) alarmManager.cancel(receiver);
                receiver.cancel();
            }
            PendingIntent activity = PendingIntent.getActivity(context, requestCode, AlarmActivity.intent(context, reference), flags);
            if (activity != null) activity.cancel();
            NotificationManager notifications = context.getSystemService(NotificationManager.class);
            if (notifications != null) notifications.cancel(requestCode);
            scheduled.edit().remove(ALARM_KEY + alarmId).commit();
        }
    }
}
