package com.mehulhere.antirot;

public class UsageSummary {
    public final long totalForegroundMillis;
    public final int appCount;
    public final boolean permissionGranted;

    public UsageSummary(long totalForegroundMillis, int appCount, boolean permissionGranted) {
        this.totalForegroundMillis = totalForegroundMillis;
        this.appCount = appCount;
        this.permissionGranted = permissionGranted;
    }

    static UsageSummary unavailable() {
        return new UsageSummary(0, -1, true);
    }

    public String format() {
        if (appCount < 0) return "Usage statistics are unavailable.";
        if (!permissionGranted) {
            return "Usage access is not granted.";
        }
        long minutes = Math.round(totalForegroundMillis / 60_000.0);
        return "Last 30 min: about " + minutes + " min foreground usage across " + appCount + " app(s).";
    }
}
