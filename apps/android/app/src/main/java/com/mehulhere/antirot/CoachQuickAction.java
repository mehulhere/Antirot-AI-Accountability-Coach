package com.mehulhere.antirot;

import java.util.Collections;
import java.util.List;

public class CoachQuickAction {
    private static final CoachQuickAction START = new CoachQuickAction(
            "Start a work block",
            "I am ready to work. Start the next serious work block."
    );
    private static final CoachQuickAction DONE = new CoachQuickAction(
            "Finish work block",
            "I want to finish this work block. Ask me what I did and for how many minutes before logging it."
    );

    public final String title;
    public final String message;

    private CoachQuickAction(String title, String message) {
        this.title = title;
        this.message = message;
    }

    public static List<CoachQuickAction> forState(String runtimeState) {
        String state = runtimeState == null ? "unknown" : runtimeState.toLowerCase();
        switch (state) {
            case "idle":
                return Collections.singletonList(START);
            case "working":
                return Collections.singletonList(DONE);
            default:
                return Collections.emptyList();
        }
    }
}
