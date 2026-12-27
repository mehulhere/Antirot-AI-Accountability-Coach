package com.mehulhere.antirot;

/** Local illustrations only. The server still owns coaching and the work session. */
enum CoachTheme {
    MIRA("Mira", R.drawable.theme_mira_start, R.drawable.theme_mira_work,
            R.drawable.theme_mira_help, R.drawable.theme_mira_done, R.drawable.theme_mira_rest),
    DEV("Dev", R.drawable.theme_dev_start, R.drawable.theme_dev_work,
            R.drawable.theme_dev_help, R.drawable.theme_dev_done, R.drawable.theme_dev_rest),
    PIP("Pip", R.drawable.theme_pip_start, R.drawable.theme_pip_work,
            R.drawable.theme_pip_help, R.drawable.theme_pip_done, R.drawable.theme_pip_rest),
    TICK("Tick", R.drawable.theme_tick_start, R.drawable.theme_tick_work,
            R.drawable.theme_tick_help, R.drawable.theme_tick_done, R.drawable.theme_tick_rest),
    MAX("Max", R.drawable.theme_max_start, R.drawable.theme_max_work,
            R.drawable.theme_max_help, R.drawable.theme_max_done, R.drawable.theme_max_rest),
    JINX("Jinx", R.drawable.theme_jinx_start, R.drawable.theme_jinx_work,
            R.drawable.theme_jinx_help, R.drawable.theme_jinx_done, R.drawable.theme_jinx_rest);

    final String label;
    final int welcome, working, listening, finished, resting;

    CoachTheme(String label, int welcome, int working, int listening, int finished, int resting) {
        this.label = label;
        this.welcome = welcome;
        this.working = working;
        this.listening = listening;
        this.finished = finished;
        this.resting = resting;
    }

    static CoachTheme fromPreference(String key) {
        for (CoachTheme theme : values()) if (theme.name().equals(key)) return theme;
        return MIRA;
    }
}
