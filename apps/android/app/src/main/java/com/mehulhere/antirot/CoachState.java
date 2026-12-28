package com.mehulhere.antirot;

import org.json.JSONException;
import org.json.JSONObject;

/** A read-only projection of the server's current session. Never schedules alarms. */
final class CoachState {
    static final CoachState UNKNOWN = new CoachState("unknown", "", 0, 0);
    final String name;
    final String task;
    final long deadline;
    final int minutes;

    private CoachState(String name, String task, long deadline, int minutes) {
        this.name = name;
        this.task = task;
        this.deadline = deadline;
        this.minutes = minutes;
    }

    static CoachState parse(JSONObject state) {
        if (state == null) return null;
        String name = state.optString("state", "").trim();
        if (name.isEmpty()) return null;
        // Older sessions may have an estimate but no deadline. Never restart a timer
        // from the estimate on resume, retry or refresh.
        if ("working".equalsIgnoreCase(name) && !state.isNull("metadata")) {
            try {
                JSONObject data = new JSONObject(state.optString("metadata"));
                long end = IsoDates.parse(data.optString("ends_at"), 0);
                long minutes = data.optLong("estimated_minutes");
                String task = data.optString("task_id", "").trim();
                return new CoachState(name, task, end, minutes > 0 && minutes <= Integer.MAX_VALUE ? (int) minutes : 0);
            } catch (JSONException ignored) {
                // Keep the server's action available even without timing information.
            }
        }
        return new CoachState(name, "", 0, 0);
    }
}
