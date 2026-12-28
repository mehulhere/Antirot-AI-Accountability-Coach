package com.mehulhere.antirot;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.provider.Settings;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class UsageStatsHelper {
    private final Context context;

    public UsageStatsHelper(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean hasUsageAccess() {
        AppOpsManager appOps = context.getSystemService(AppOpsManager.class);
        if (appOps == null) {
            return false;
        }
        int mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.getPackageName()
        );
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    public void openUsageAccessSettings() {
        Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    public UsageSummary lastThirtyMinutes() {
        if (!hasUsageAccess()) {
            return new UsageSummary(0, 0, false);
        }
        UsageStatsManager manager = context.getSystemService(UsageStatsManager.class);
        if (manager == null) return UsageSummary.unavailable();
        long end = System.currentTimeMillis();
        long start = end - 30 * 60_000L;
        // Include preceding transitions for apps already in the foreground at the boundary.
        UsageEvents events;
        try {
            events = manager.queryEvents(start - 24 * 60 * 60_000L, end);
        } catch (SecurityException denied) {
            return UsageSummary.unavailable();
        }
        if (events == null) return UsageSummary.unavailable();
        Window usage = new Window(start);
        UsageEvents.Event event = new UsageEvents.Event();
        while (events.hasNextEvent() && events.getNextEvent(event)) {
            usage.record(event.getPackageName(), event.getEventType(), event.getTimeStamp());
        }
        return usage.finish(end);
    }

    static final class Window {
        private final long start;
        private final Map<String, Long> active = new HashMap<>();
        private final Set<String> used = new HashSet<>();
        private long total;

        Window(long start) {
            this.start = start;
        }

        void record(String app, int type, long time) {
            if (type == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                active.putIfAbsent(app, Math.max(start, time));
            } else if (type == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                close(app, time);
            } else if (type == UsageEvents.Event.DEVICE_SHUTDOWN) {
                closeAll(time);
            }
        }

        private void close(String app, long time) {
            Long since = active.remove(app);
            if (since != null && time > since) {
                used.add(app);
                total += time - since;
            }
        }

        private void closeAll(long time) {
            for (String app : new HashSet<>(active.keySet())) close(app, time);
        }

        UsageSummary finish(long end) {
            closeAll(end);
            return new UsageSummary(total, used.size(), true);
        }
    }
}
