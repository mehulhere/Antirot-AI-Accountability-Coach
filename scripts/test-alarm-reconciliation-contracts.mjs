import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";

const read = (path) => readFile(new URL(`../${path}`, import.meta.url), "utf8");

const [swiftModels, swiftApi, swiftCenter, swiftCoach, androidJob, androidApi, androidScheduler, androidMain] = await Promise.all([
    read("apps/ios/AntirotAlarm/Sources/Models.swift"),
    read("apps/ios/AntirotAlarm/Sources/APIClient.swift"),
    read("apps/ios/AntirotAlarm/Sources/AlarmCenter.swift"),
    read("apps/ios/AntirotAlarm/Sources/CoachViewModel.swift"),
    read("apps/android/app/src/main/java/com/mehulhere/antirot/AlarmJob.java"),
    read("apps/android/app/src/main/java/com/mehulhere/antirot/AntirotApiClient.java"),
    read("apps/android/app/src/main/java/com/mehulhere/antirot/AlarmScheduler.java"),
    read("apps/android/app/src/main/java/com/mehulhere/antirot/MainActivity.java"),
]);
const [backendAlarmModule, backendRoutes, backendLlm] = await Promise.all([
    read("apps/backend/src/alarm.rs"),
    read("apps/backend/src/routes.rs"),
    read("apps/backend/src/llm.rs"),
]);
const [swiftNotificationActions, swiftAlarmKit, androidAlarmActivity] = await Promise.all([
    read("apps/ios/AntirotAlarm/Sources/AlarmNotificationActions.swift"),
    read("apps/ios/AntirotAlarm/Sources/AlarmKitCenter.swift"),
    read("apps/android/app/src/main/java/com/mehulhere/antirot/AlarmActivity.java"),
]);

function scope(source, start) {
    const index = source.indexOf(start);
    assert.ok(index >= 0, "Missing " + start);
    const indent = source.slice(source.lastIndexOf("\n", index) + 1, index).match(/^ */u)[0];
    const end = source.indexOf("\n" + indent + "}", index);
    assert.ok(end > index, "Unclosed " + start);
    return source.slice(index, end);
}

const action = scope(backendRoutes, "async fn record_alarm_action(");
assert.match(scope(backendRoutes, "async fn create_alarm("), /persist_alarm\(/, "explicit alarms must use the shared persistence path");
assert.match(backendLlm, /persist_alarm\(/, "runtime alarm series must use the shared persistence path");
assert.doesNotMatch(backendRoutes, /INSERT INTO alarms\s*\(/, "routes must not own alarm insert SQL");
assert.doesNotMatch(backendLlm, /INSERT INTO alarms\s*\(/, "LLM runtime events must not own alarm insert SQL");
assert.match(backendAlarmModule, /INSERT INTO alarms/, "the shared alarm module owns canonical persistence");
assert.match(action, /snooze_action_replay_query\(\)[\s\S]*validate_snooze_replay\([\s\S]*replacement_alarm = Some\(alarm_from_row/u);
assert.match(action, /persist_alarm\([\s\S]*replacement_alarm = Some\(alarm_from_row[\s\S]*persist_snooze_action_replay_query\(\)/u);
assert.match(action, /cancelled_series_ids:[\s\S]*\n {8}replacement_alarm,\s*\}\)\)/u);
assert.match(scope(backendRoutes, "fn snooze_action_replay_query("), /FROM alarm_action_replays/u);
assert.match(scope(backendRoutes, "fn persist_snooze_action_replay_query("), /INSERT INTO alarm_action_replays/u);

for (const kind of ["session_alarm", "break_alarm", "wake_alarm", "idle_alarm"]) {
    assert.match(swiftModels, new RegExp(kind), `Swift must accept ${kind}`);
}
assert.match(swiftModels, /case unknown\(String\)/, "Swift must preserve unknown future kinds");
const swiftJob = scope(swiftModels, "struct AlarmJob:");
assert.match(swiftJob, /var seriesId: String/, "Swift alarm jobs need a series identity");
assert.match(swiftJob, /var generation: Int/, "Swift alarm jobs need a generation");
assert.match(swiftApi, /\/alarms\/reconcile/, "iOS must confirm local scheduling and cancellation reconciliation");
assert.match(swiftApi, /reconcile[^\n]*true/, "iOS pending fetch must opt into the reconciliation envelope");
assert.match(swiftApi, /limit[^\n]*200/, "iOS must drain a 61-alarm generation in one fetch");
assert.match(swiftCenter, /if !\(await cancelLocalAlarm\(localAlarmId\)\) \{\s*succeeded = false[^{}]*\}\s*\}\s*if succeeded \{[^{}]*confirmedSeriesIds\.append\(tombstone\.seriesId\)/u, "iOS must confirm only successfully cancelled tombstones");
assert.match(swiftCenter, /cancel[\s\S]{0,200}Bool/, "iOS cancellation must expose adapter success");
assert.match(swiftNotificationActions, /AlarmActionReconciler\.reconcile/, "iOS notification actions must immediately reconcile snooze replacement");
for (const name of ["StopAntirotAlarmIntent", "SnoozeAntirotAlarmIntent"]) {
    assert.match(scope(swiftAlarmKit, "struct " + name), /await AlarmActionReconciler\.reconcile\(\)/u);
}
assert.match(swiftCenter, /cancelObsoleteSeries/, "iOS must cancel obsolete local siblings");
assert.match(scope(swiftCoach, "private func processChatQueue("), /applyRuntimeState\(from: response\)\s*if let reconcileAlarms \{\s*await reconcileAlarms\(\)/u, "iOS must reconcile immediately after state-changing chat");

assert.match(androidJob, /seriesId/, "Android alarm jobs need a series identity");
assert.match(androidJob, /generation/, "Android alarm jobs need a generation");
assert.match(androidJob, /KNOWN_KINDS/, "Android must define the canonical kinds while tolerating unknown values");
assert.match(androidApi, /"\/v1\/state"/, "Android must use the production runtime-state endpoint");
assert.doesNotMatch(androidApi, /\/v1\/test\/state/, "Android must not depend on an admin test endpoint");
assert.match(androidApi, /CHAT_READ_TIMEOUT_MS/, "Android chat must have an endpoint-specific timeout");
assert.match(androidApi, /\/alarms\/reconcile/, "Android must confirm scheduling and cancellations");
assert.match(androidApi, /reconcile=true/, "Android pending fetch must opt into the reconciliation envelope");
assert.match(androidApi, /limit=200/, "Android must drain a 61-alarm generation in one fetch");
const androidWorker = await read("apps/android/app/src/main/java/com/mehulhere/antirot/AlarmSyncWorker.java");
for (const client of [swiftApi, androidApi]) {
    assert.match(client, /cancellationsOnly/, "clients must be able to cancel without leasing jobs when permission is missing");
}
assert.match(scope(androidWorker, "synchronized (SYNC_LOCK)"), /fetchPendingAlarms\(scheduler\.canScheduleAlarms\(\)\)[\s\S]*scheduler\.schedule\(alarm\)[\s\S]*api\.reconcileAlarms\(scheduled, batch\.cancelledSeriesIds\)/u,
    "periodic and immediate polls must serialize scheduling through confirmation");
assert.match(androidScheduler, /cancelSeries/, "Android must cancel obsolete local siblings");
assert.match(scope(androidMain, "public void onChat("), /reconcileAlarms\(\);/u, "Android must reconcile after coach chat");
assert.match(androidAlarmActivity, /reconcileAfterAction/, "Android alarm actions must immediately reconcile snooze replacement");

console.log("Alarm reconciliation source contracts passed.");
