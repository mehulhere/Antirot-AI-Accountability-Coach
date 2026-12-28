package com.mehulhere.antirot;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;

public class AlarmScheduler {
    private static final String TAG = "AntirotAlarms";
    private static final String ALARM_KEY = "alarm:";
    private static boolean removalPending;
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

        AlarmJob previous = storedAlarm(alarm.id);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent receiver = PendingIntent.getBroadcast(context, alarm.id.hashCode(), AlarmReceiver.intent(context, alarm), flags);
        Intent show = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent showIntent = PendingIntent.getActivity(context, 0, show, flags);
        try {
            String record = alarm.toLocalJson().toString();
            alarmManager.setAlarmClock(new AlarmManager.AlarmClockInfo(alarm.fireAtMillis, showIntent), receiver);
            cancelReceiver(PendingIntent.getBroadcast(context, alarm.id.hashCode(),
                    new Intent(context, AlarmReceiver.class), PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE));
            if (previous != null && !previous.sameSchedule(alarm)) cancelPresentation(alarm.id);
            String key = ALARM_KEY + alarm.id;
            if (!record.equals(scheduled.getString(key, null)) && !scheduled.edit().putString(key, record).commit()) {
                cancelAlarm(alarm.id);
                return new ScheduleResult(false, "Could not save alarm for restart.");
            }
        } catch (JSONException | SecurityException | IllegalStateException error) {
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

    private AlarmJob storedAlarm(String id) {
        String key = ALARM_KEY + id;
        if (!scheduled.contains(key)) return null;
        try {
            String value = scheduled.getString(key, "");
            if (!value.trim().startsWith("{") && !value.trim().isEmpty()) return null; // Legacy series-only record.
            JSONObject record = new JSONObject(value);
            AlarmJob saved = AlarmJob.fromLocalJson(record);
            if (id.equals(saved.id)) return saved;
        } catch (JSONException | ClassCastException ignored) {
            // Never use a mismatched or unreadable payload to choose the cancellation target.
        }
        Log.w(TAG, "Invalid saved alarm; removing its local schedule.");
        cancelAlarm(id);
        return null;
    }

    public boolean isTracked(AlarmJob alarm) {
        synchronized (LOCK) {
            if (alarm.id == null || alarm.seriesId == null) return false;
            long now = System.currentTimeMillis();
            AlarmJob saved = storedAlarm(alarm.id);
            if (saved != null) {
                if (saved.expiresAtMillis <= now) {
                    cancelAlarm(saved.id);
                    return false;
                }
                return saved.sameSchedule(alarm) && saved.isDue(now);
            }
            return alarm.isDue(now)
                    && alarm.seriesId.equals(scheduled.getString(ALARM_KEY + alarm.id, null));
        }
    }

    void presentIfDue(AlarmJob alarm, Runnable present) {
        synchronized (LOCK) {
            if (isTracked(alarm)) present.run();
        }
    }

    public void restoreStoredAlarms() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            for (String key : scheduled.getAll().keySet()) {
                if (!key.startsWith(ALARM_KEY)) continue;
                AlarmJob alarm = storedAlarm(key.substring(ALARM_KEY.length()));
                if (alarm == null) continue;
                if (alarm.expiresAtMillis <= now) {
                    cancelAlarm(alarm.id);
                } else if (alarm.fireAtMillis > now) {
                    ScheduleResult result = scheduleLocked(alarm);
                    if (!result.scheduled) Log.w(TAG, "Alarm restore pending: " + result.message);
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

    public void cancelSeries(Collection<String> seriesIds) {
        cancelSeries(seriesIds, null);
    }

    void applyAction(AlarmJob alarm, AntirotApiClient.AlarmActionResult result) {
        synchronized (LOCK) {
            if (result == AntirotApiClient.AlarmActionResult.GENERATION) {
                AlarmJob current = storedAlarm(alarm.id);
                if (current != null && !current.sameSchedule(alarm)) return;
                cancelSeries(java.util.Collections.singleton(alarm.seriesId), alarm.generation);
            } else if (isTracked(alarm)) {
                cancelAlarm(alarm.id);
            }
        }
    }

    private void cancelSeries(Collection<String> seriesIds, Long generation) {
        synchronized (LOCK) {
            for (String key : scheduled.getAll().keySet()) {
                if (!key.startsWith(ALARM_KEY)) continue;
                String id = key.substring(ALARM_KEY.length());
                AlarmJob saved = storedAlarm(id);
                if (saved == null) {
                    String legacy = scheduled.getString(key, null);
                    if (legacy != null && seriesIds.contains(legacy)) cancelAlarm(id);
                } else if (saved.expiresAtMillis <= System.currentTimeMillis()
                        || (seriesIds.contains(saved.seriesId)
                        && (generation == null || generation == saved.generation))) {
                    cancelAlarm(id);
                }
            }
        }
    }

    void resetBackendSession(SettingsStore settings) {
        synchronized (LOCK) {
            settings.resetBackendSession();
            cancelAll();
        }
    }

    void replaceSession(SettingsStore settings, String url, String token, String deviceId, AntirotApiClient.GoogleLogin login) {
        synchronized (LOCK) {
            if (login == null || !login.renewal) cancelAll();
            settings.replaceSession(url, token, deviceId, login);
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
            Intent intent = new Intent(context, AlarmReceiver.class);
            // Also retire pre-upgrade intents, whose identity had no data URI.
            cancelReceiver(PendingIntent.getBroadcast(context, requestCode, intent, flags));
            intent.setData(android.net.Uri.fromParts("antirot-alarm", alarmId, null));
            cancelReceiver(PendingIntent.getBroadcast(context, requestCode, intent, flags));
            cancelPresentation(alarmId);
            if (!scheduled.edit().remove(ALARM_KEY + alarmId).commit()) {
                removalPending = true;
                Log.w(TAG, "Could not persist alarm cancellation; sync must retry.");
            }
        }
    }

    boolean cancellationsSaved() {
        synchronized (LOCK) {
            // A failed commit still changes the in-memory map. Flush it before a later confirmation.
            if (!removalPending) return true;
            removalPending = !scheduled.edit().commit();
            return false;
        }
    }

    private void cancelReceiver(PendingIntent receiver) {
        if (receiver == null) return;
        if (alarmManager != null) alarmManager.cancel(receiver);
        receiver.cancel();
    }

    private void cancelPresentation(String id) {
        int flags = PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE;
        Intent intent = new Intent(context, AlarmActivity.class);
        PendingIntent legacy = PendingIntent.getActivity(context, id.hashCode(), intent, flags);
        if (legacy != null) legacy.cancel();
        intent.setData(android.net.Uri.fromParts("antirot-alarm", id, null));
        PendingIntent current = PendingIntent.getActivity(context, id.hashCode(), intent, flags);
        if (current != null) current.cancel();
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        if (notifications != null) {
            notifications.cancel(id.hashCode());
            notifications.cancel(id, 0);
        }
    }
}
