package com.mehulhere.antirot;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class AlarmSyncWorker extends Worker {
    private static final String PERIODIC_WORK = "antirot-alarm-sync";
    private static final String IMMEDIATE_WORK = "antirot-alarm-sync-now";

    public AlarmSyncWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    public static void schedule(Context context) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                AlarmSyncWorker.class,
                15,
                TimeUnit.MINUTES
        ).setConstraints(constraints).build();
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
        );
    }

    public static void runNow(Context context) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(AlarmSyncWorker.class)
                .setConstraints(constraints)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK,
                ExistingWorkPolicy.REPLACE,
                request
        );
    }

    // Periodic and immediate work have separate WorkManager identities. Keep the
    // network round trip out of AlarmScheduler's lock so logout can still proceed.
    private static boolean restored;
    private static final Object SYNC_LOCK = new Object();

    @NonNull
    @Override
    public Result doWork() {
        synchronized (SYNC_LOCK) {
            Context context = getApplicationContext();
            if (isStopped() || new SettingsStore(context).getApiToken().isEmpty()) {
                return Result.success();
            }
            AntirotApiClient api = new AntirotApiClient(context);
            AlarmScheduler scheduler = new AlarmScheduler(context);
            try {
                AntirotApiClient.AlarmBatch batch = api.fetchPendingAlarms(scheduler.canScheduleAlarms());
                List<AlarmJob> scheduled = new ArrayList<>();
                // Even a replaced worker can hold leases. Finish them for the same account.
                boolean applied = scheduler.runInCurrentSession(api, () -> {
                    scheduler.cancelSeries(batch.cancelledSeriesIds);
                    for (String id : batch.cancelledAlarmIds) scheduler.cancelAlarm(id);
                    // Confirmed jobs are absent from the lease response. Reinstall future
                    // schedules once per process, after applying server cancellations.
                    if (!restored && scheduler.canScheduleAlarms()) {
                        scheduler.restoreStoredAlarms();
                        restored = true;
                    }
                    for (AlarmJob alarm : batch.alarms) {
                        AlarmScheduler.ScheduleResult result = scheduler.schedule(alarm);
                        if (result.scheduled) scheduled.add(alarm);
                        else android.util.Log.w("AntirotAlarms", "Alarm scheduling pending: " + result.message);
                    }
                });
                if (!applied) return Result.success();
                if (!scheduler.cancellationsSaved()) {
                    if (!scheduled.isEmpty()) api.reconcileAlarms(scheduled, java.util.Collections.emptyList());
                    return Result.retry();
                }
                api.reconcileAlarms(scheduled, batch.cancelledSeriesIds);
                if (!isStopped() && scheduler.hasLegacyAlarms() && api.isCurrentSession(context)) {
                    scheduler.restoreLegacyAlarms(api, api.fetchAlarmPreview());
                }
                return Result.success();
            } catch (Exception error) {
                android.util.Log.w("AntirotAlarms", "🔴 FALLBACK: alarm sync failed - Reason: "
                        + error.getClass().getSimpleName() + " - Impact: reconciliation will retry");
                return Result.retry();
            }
        }
    }
}
