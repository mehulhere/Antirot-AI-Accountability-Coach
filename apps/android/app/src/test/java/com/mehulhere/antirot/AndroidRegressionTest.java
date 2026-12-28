package com.mehulhere.antirot;

import com.mehulhere.antirot.AntirotApiClient.AlarmActionResult;
import com.mehulhere.antirot.AntirotApiClient.GoogleLogin;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Offline JVM checks. Run main with the app classes and an Android org.json implementation. */
public final class AndroidRegressionTest {
    private static void check(boolean passed, String description) {
        if (!passed) throw new AssertionError(description);
    }

    private static void reject(JSONObject input) throws Exception {
        try {
            AlarmJob.fromJson(input);
            throw new AssertionError("Invalid alarm accepted");
        } catch (JSONException expected) {
            // A malformed delivery must never acquire a synthetic time or local authority.
        }
    }

    private static void googleReauthentication() throws Exception {
        check(GoogleLogin.canRenew(true, "old", "owner", "subject", "subject"), "same Google candidate");
        check(!GoogleLogin.canRenew(true, "old", "owner", "subject", "other"), "switch account");
        check(!GoogleLogin.canRenew(true, "old", "owner", "subject", null), "missing SDK ID");
        check(!GoogleLogin.canRenew(true, "old", "", "", "subject"), "legacy registration");
        check(!GoogleLogin.canRenew(false, "old", "owner", "subject", "subject"), "manual token");
        check(!GoogleLogin.canRenew(true, "", "owner", "subject", "subject"), "missing token");

        JSONObject response = new JSONObject().put("ok", true).put("deviceId", "device")
                .put("deviceToken", "new").put("userId", "owner");
        GoogleLogin renewed = new GoogleLogin(response, "device", "subject", "owner", "old");
        check(renewed.renewal && renewed.deviceToken.equals("new"), "verified rotation keeps alarms");
        check(!new GoogleLogin(response, "device", "subject", null, "old").renewal, "fresh login clears alarms");
        for (Object[] change : new Object[][]{
                {"ok", "true"}, {"userId", "other"}, {"userId", JSONObject.NULL},
                {"deviceId", "other"}, {"deviceToken", "old"}, {"deviceToken", " "},
                {"deviceToken", JSONObject.NULL}, {"deviceToken", 1}
        }) {
            JSONObject invalid = new JSONObject(response.toString()).put((String) change[0], change[1]);
            try {
                new GoogleLogin(invalid, "device", "subject", "owner", "old");
                throw new AssertionError("Accepted invalid renewal " + change[0]);
            } catch (IllegalStateException expected) {
                // No session or alarm changes on a rejected response.
            }
        }
    }

    private static void alarmAcknowledgement() throws Exception {
        for (String kind : new String[]{"session_alarm", "session_overdue", "wake_alarm", "break_alarm", "idle_alarm"}) {
            AlarmJob alarm = new AlarmJob("ring", kind, "series", 7L, null, "loud", "Alarm", "", 1L, true);
            boolean work = kind.startsWith("session_");
            check(alarm.isWorkReminder() == work, "work controls for " + kind);
            JSONObject response = new JSONObject().put("ok", true).put("status", "acknowledged").put("alarmId", alarm.id);
            check(AlarmActionResult.parse(alarm, response.toString()) ==
                    (work ? AlarmActionResult.CURRENT_ONLY : AlarmActionResult.GENERATION), "legacy response for " + kind);
            JSONArray cancelled = new JSONArray();
            response.put("cancelledSeriesIds", cancelled);
            check(AlarmActionResult.parse(alarm, response.toString()) == AlarmActionResult.CURRENT_ONLY, "empty cancellations");
            cancelled.put("unrelated");
            check(AlarmActionResult.parse(alarm, response.toString()) == AlarmActionResult.CURRENT_ONLY, "unrelated series");
            cancelled.put(alarm.seriesId);
            check(AlarmActionResult.parse(alarm, response.toString()) == AlarmActionResult.GENERATION, "cancelled generation");
            response.put("status", "pending");
            check(AlarmActionResult.parse(alarm, response.toString()) == AlarmActionResult.GENERATION, "snooze replacement");
            for (Object[] invalid : new Object[][]{{"ok", false}, {"alarmId", "other"}, {"cancelledSeriesIds", "private"}}) {
                try {
                    AlarmActionResult.parse(alarm, new JSONObject(response.toString())
                            .put((String) invalid[0], invalid[1]).toString());
                    throw new AssertionError("Accepted invalid action response: " + invalid[0]);
                } catch (IllegalStateException expected) {
                    check(!expected.getMessage().contains("private"), "private response in UI error");
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        googleReauthentication();
        alarmAcknowledgement();
        JSONObject wire = new JSONObject().put("id", "local-test-server")
                .put("kind", "test").put("seriesId", "explicit-local-test-server")
                .put("generation", 2).put("requiresAcknowledgement", false);
        reject(wire);
        reject(wire.put("fireAt", "bad"));
        wire.put("fireAt", "2026-11-10T14:00:00Z");
        reject(wire.put("expiresAt", "bad"));
        AlarmJob alarm = AlarmJob.fromJson(wire.put("expiresAt", JSONObject.NULL));
        check(!alarm.isLocalTest() && alarm.expiresAtMillis == Long.MAX_VALUE, "server test, optional expiry");
        check(!alarm.isDue(alarm.fireAtMillis - 1) && alarm.isDue(alarm.fireAtMillis), "Show before fire");
        check(!alarm.isDue(alarm.expiresAtMillis), "expiry boundary");
        reject(wire.put("seriesId", "local-test"));
        AlarmJob saved = AlarmJob.fromLocalJson(new JSONObject(alarm.toLocalJson().toString()));
        check(alarm.sameSchedule(saved) && !saved.requiresAcknowledgement, "record round trip");
        for (String key : new String[]{"generation", "fireAtMillis", "expiresAtMillis", "seriesId", "id"}) {
            JSONObject changed = alarm.toLocalJson();
            changed.put(key, key.equals("seriesId") || key.equals("id") ? "other" : 3L);
            check(!alarm.sameSchedule(AlarmJob.fromLocalJson(changed)), "stale " + key);
        }
        check(AlarmJob.fromLocalJson(AlarmJob.test("normal").toLocalJson()).isLocalTest(), "legacy local test");

        try {
            AntirotApiClient.readResponse(new java.net.HttpURLConnection(null) {
                @Override public void connect() { throw new AssertionError("No network"); }
                @Override public void disconnect() {}
                @Override public boolean usingProxy() { return false; }
                @Override public int getResponseCode() { return 503; }
            });
            throw new AssertionError("Empty failure body accepted");
        } catch (AntirotApiClient.HttpError error) {
            check(error.code == 503, "empty error stream preserves status");
        }
        check(conflict("alarm is no longer active"), "inactive snooze");
        check(conflict("snooze was already applied with different parameters"), "snooze replay");
        check(!conflict("snooze replay identity was claimed concurrently; retry"), "retryable conflict");
        check(!new AntirotApiClient.HttpError(409, "").isTerminalAlarmAction("snooze"), "empty conflict");
        check(!new AntirotApiClient.HttpError(503, "").isTerminalAlarmAction("ack"), "temporary failure");

        CoachState state = CoachState.parse(new JSONObject().put("state", "working")
                .put("metadata", "{\"estimated_minutes\":1455}"));
        check(state.minutes == 1455, "extended session");

        UsageStatsHelper.Window usage = new UsageStatsHelper.Window(100);
        usage.record("earlier", 1, 10);
        usage.record("earlier", 2, 50);
        usage.record("app", 1, 80);
        usage.record("app", 2, 120);
        usage.record("app", 1, 170);
        UsageSummary summary = usage.finish(200);
        check(summary.appCount == 1 && summary.totalForegroundMillis == 50, "clipped foreground intervals");
    }

    private static boolean conflict(String reason) throws Exception {
        return new AntirotApiClient.HttpError(409, new JSONObject().put("error", reason).toString())
                .isTerminalAlarmAction("snooze");
    }
}
