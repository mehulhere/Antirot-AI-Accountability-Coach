package com.mehulhere.antirot;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public class AlarmJob {
    public static final Set<String> KNOWN_KINDS = new HashSet<>(Arrays.asList(
            "normal_wake", "loud_wake", "routine_overdue", "session_overdue",
            "non_response", "session_alarm", "break_alarm", "wake_alarm", "idle_alarm", "test"
    ));
    public final String id;
    public final String kind;
    public final String seriesId;
    public final long generation;
    public final String deliveryToken;
    public final String severity;
    public final String title;
    public final String message;
    public final long fireAtMillis;
    public final long expiresAtMillis;
    public final boolean requiresAcknowledgement;

    public AlarmJob(
            String id,
            String kind,
            String seriesId,
            long generation,
            String deliveryToken,
            String severity,
            String title,
            String message,
            long fireAtMillis,
            boolean requiresAcknowledgement
    ) {
        this(id, kind, seriesId, generation, deliveryToken, severity, title, message,
                fireAtMillis, requiresAcknowledgement, Long.MAX_VALUE);
    }

    public AlarmJob(
            String id, String kind, String seriesId, long generation, String deliveryToken,
            String severity, String title, String message, long fireAtMillis,
            boolean requiresAcknowledgement, long expiresAtMillis
    ) {
        this.id = id;
        this.kind = kind;
        this.seriesId = seriesId;
        this.generation = generation;
        this.deliveryToken = deliveryToken;
        this.severity = severity;
        this.title = title;
        this.message = message;
        this.fireAtMillis = fireAtMillis;
        this.expiresAtMillis = expiresAtMillis;
        this.requiresAcknowledgement = requiresAcknowledgement;
    }

    public AlarmJob(
            String id,
            String kind,
            String severity,
            String title,
            String message,
            long fireAtMillis,
            boolean requiresAcknowledgement
    ) {
        this(id, kind, id, 1L, null, severity, title, message, fireAtMillis, requiresAcknowledgement);
    }

    public static AlarmJob test(String severity) {
        boolean loud = "loud".equals(severity) || "urgent".equals(severity);
        long fireAt = System.currentTimeMillis() + 5_000L;
        return new AlarmJob(
                "local-test-" + UUID.randomUUID(),
                "test",
                "local-test",
                1L,
                null,
                severity,
                loud ? "Antirot loud test" : "Antirot test",
                loud ? "Loud test. Enough disappearing." : "Normal alarm test. Wake up, champ.",
                fireAt,
                true,
                fireAt + 5 * 60_000L
        );
    }

    boolean isWorkReminder() {
        return "session_alarm".equals(kind) || "session_overdue".equals(kind);
    }

    public boolean isLocalTest() {
        return "test".equals(kind) && id != null && id.startsWith("local-test-")
                && "local-test".equals(seriesId);
    }

    public AlarmJob localSnooze(int minutes) {
        long fireAt = System.currentTimeMillis() + minutes * 60_000L;
        return new AlarmJob("local-test-" + UUID.randomUUID(), kind, seriesId, generation + 1L,
                null, severity, title, message, fireAt, requiresAcknowledgement, fireAt + 5 * 60_000L);
    }

    public JSONObject toLocalJson() throws JSONException {
        return new JSONObject()
                .put("id", id)
                .put("kind", kind)
                .put("seriesId", seriesId)
                .put("generation", generation)
                .put("severity", severity)
                .put("title", title)
                .put("message", message)
                .put("fireAtMillis", fireAtMillis)
                .put("expiresAtMillis", expiresAtMillis)
                .put("requiresAcknowledgement", requiresAcknowledgement);
    }

    boolean isDue(long now) {
        return fireAtMillis != Long.MIN_VALUE && fireAtMillis <= now && now < expiresAtMillis;
    }

    boolean sameSchedule(AlarmJob other) {
        return id.equals(other.id) && seriesId.equals(other.seriesId)
                && generation == other.generation && fireAtMillis == other.fireAtMillis
                && expiresAtMillis == other.expiresAtMillis;
    }

    private static long time(JSONObject json, String key, boolean optional) throws JSONException {
        String millis = key + "Millis";
        if (json.has(millis)) {
            Object value = json.opt(millis);
            if (value instanceof Long || value instanceof Integer) return ((Number) value).longValue();
        } else {
            if (optional && json.isNull(key)) return Long.MAX_VALUE;
            long parsed = IsoDates.parse(json.optString(key), Long.MIN_VALUE);
            if (parsed != Long.MIN_VALUE) return parsed;
        }
        throw new JSONException("Invalid alarm " + key);
    }

    public static AlarmJob fromJson(JSONObject json) throws JSONException {
        // The backend creates explicit-<id> series even for admin-supplied test IDs.
        if ("local-test".equals(json.optString("seriesId"))) throw new JSONException("Reserved local series");
        return parse(json);
    }

    static AlarmJob fromLocalJson(JSONObject json) throws JSONException {
        if (!json.has("seriesId") || !json.has("generation")
                || !json.has("fireAtMillis") || !json.has("expiresAtMillis")) {
            throw new JSONException("Incomplete saved alarm");
        }
        return parse(json);
    }

    private static AlarmJob parse(JSONObject json) throws JSONException {
        if (!(json.opt("id") instanceof String) || json.getString("id").trim().isEmpty()
                || (json.has("seriesId") && (!(json.opt("seriesId") instanceof String)
                || json.getString("seriesId").trim().isEmpty()))) {
            throw new JSONException("Invalid alarm identity");
        }
        if (json.has("generation") && !(json.opt("generation") instanceof Long)
                && !(json.opt("generation") instanceof Integer)) {
            throw new JSONException("Invalid alarm generation");
        }
        return new AlarmJob(
                json.getString("id"),
                json.optString("kind", "test"),
                json.optString("seriesId", json.getString("id")),
                json.optLong("generation", 1L),
                json.isNull("deliveryToken") ? null : json.getString("deliveryToken"),
                json.optString("severity", "normal"),
                json.optString("title", "Antirot"),
                json.optString("message", "Come back. Enough vanishing."),
                time(json, "fireAt", false),
                json.optBoolean("requiresAcknowledgement", true),
                time(json, "expiresAt", true)
        );
    }
}
