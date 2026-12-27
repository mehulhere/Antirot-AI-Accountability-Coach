package com.mehulhere.antirot;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

final class CoachPanel extends LinearLayout {
    private final int ink = color(R.color.antirot_text);
    private final int muted = color(R.color.antirot_muted);
    private final int line = color(R.color.antirot_line);
    private final int primary = color(R.color.antirot_primary);
    private final int accent = color(R.color.antirot_accent);
    private final int surface = color(R.color.antirot_panel);
    private final boolean signedIn;
    private final boolean shortActions;
    private final boolean actionIcons;
    private final TextView state;
    private final TextView brand;
    private final FocusDial dial;
    private final LocalClock today;
    private final ImageView scene;
    private final ImageView avatar;
    private final Map<CoachTheme, LinearLayout> themes = new LinkedHashMap<>();
    private CoachTheme theme = CoachTheme.MIRA;
    private boolean listening;
    private boolean justFinished;
    private final TextView task;
    private final TextView prompt;
    private boolean compact;
    private boolean followLatest = true;
    private final TextView timerNote;
    private final TextView intro;
    private final LinearLayout body;
    private final LinearLayout messages;
    private final LinearLayout actions;
    private final ScrollView conversation;
    private final ImageButton settingsToggle;
    private final ImageButton back;
    private final ImageButton voice;
    private final ScrollView preferences;
    private final LinearLayout room;
    private final Map<String, Button> sounds = new LinkedHashMap<>();
    private Runnable unregisterBack;
    private CoachState current = CoachState.UNKNOWN;
    final LinearLayout settings;
    final TextView status;
    final EditText draft;

    CoachPanel(Context context, boolean signedIn, Runnable signIn, Runnable record, Runnable send) {
        super(context);
        this.signedIn = signedIn;
        setOrientation(VERTICAL);
        setBackgroundColor(color(R.color.antirot_background));
        setPadding(dp(22), dp(8), dp(22), dp(14));

        LinearLayout bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        back = icon("Back to coach", R.drawable.ic_back, false, this::toggleSettings);
        back.setVisibility(GONE);
        bar.addView(back);
        avatar = illustration(20);
        LayoutParams portrait = new LayoutParams(dp(40), dp(40));
        portrait.setMarginEnd(dp(10));
        bar.addView(avatar, portrait);
        brand = label("Antirot", 22, ink, true);
        Configuration config = getResources().getConfiguration();
        boolean narrow = config.screenWidthDp < 370;
        boolean largeText = config.fontScale > 1.12f;
        shortActions = narrow || largeText;
        actionIcons = !(narrow && largeText);
        if (shortActions) {
            brand.setMaxLines(1);
            brand.setAutoSizeTextTypeUniformWithConfiguration(14, 22, 1, TypedValue.COMPLEX_UNIT_SP);
        }
        brand.setLetterSpacing(-.025f);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_antirot, 0, 0, 0);
        brand.setCompoundDrawablePadding(dp(7));
        brand.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(brand, new LayoutParams(0, -2, 1));
        state = label("", 14, muted, true);
        state.setMaxWidth(dp(97));
        state.setPadding(0, 0, dp(3), 0);
        bar.addView(state);
        actions = column();
        bar.addView(actions);
        settingsToggle = icon("Settings", R.drawable.ic_tune, false, this::toggleSettings);
        bar.addView(settingsToggle);
        addView(bar);

        room = column();
        addView(room, new LayoutParams(-1, 0, 1));
        task = label("", 26, ink, true);
        task.setLetterSpacing(-.021f);
        task.setPadding(0, dp(24), 0, dp(4));
        room.addView(task);
        dial = new FocusDial(context);
        room.addView(dial);
        conversation = new ScrollView(context) {
            @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
                // State updates and the IME can resize the viewport after a reply arrives.
                // Follow the last message without taking focus from the editor.
                boolean stick = followLatest;
                super.onLayout(changed, l, t, r, b);
                if (stick || changed) scrollTo(0, getChildAt(0).getHeight());
            }
        };
        conversation.setOnScrollChangeListener((v, x, y, oldX, oldY) -> followLatest = !v.canScrollVertically(1));
        conversation.setFillViewport(true);
        conversation.setVerticalScrollBarEnabled(false);
        conversation.setVerticalFadingEdgeEnabled(true);
        conversation.setFadingEdgeLength(dp(22));
        room.addView(conversation, new LayoutParams(-1, 0, 1));
        body = column();
        conversation.addView(body);
        scene = illustration(18);
        scene.setAdjustViewBounds(true);
        scene.setMaxHeight(dp(258));
        scene.setMaxWidth(dp(378));
        LayoutParams panorama = new LayoutParams(-2, -2);
        panorama.gravity = Gravity.CENTER_HORIZONTAL;
        panorama.setMargins(0, dp(12), 0, dp(20));
        body.addView(scene, panorama);
        today = new LocalClock(context);
        body.addView(today);
        prompt = label("", 34, ink, true);
        prompt.setLetterSpacing(-.025f);
        prompt.setLineSpacing(0, 1.03f);
        prompt.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        body.addView(prompt);
        timerNote = label("Your work block is active without an end time. You can still check in here.", 16, muted, false);
        timerNote.setPadding(0, 0, 0, dp(12));
        body.addView(timerNote);
        intro = label(signedIn
                ? "If you’re stuck, tell me where. We can pick a first step together."
                : "Tell me about a task. We’ll find a first step and set a time to check in.", 18, muted, false);
        intro.setPadding(0, dp(4), dp(8), dp(16));
        body.addView(intro);
        messages = column();
        messages.setPadding(0, dp(12), 0, dp(12));
        body.addView(messages);
        if (!signedIn) {
            Button google = action("Sign in with Google", false, signIn);
            google.setCompoundDrawablesWithIntrinsicBounds(
                    com.google.android.gms.base.R.drawable.googleg_standard_color_18, 0, 0, 0);
            google.setGravity(Gravity.CENTER);
            google.setCompoundDrawablePadding(dp(12));
            google.setPaddingRelative(dp(20),dp(12),dp(38),dp(12));
            google.setBackground(feedback(shape(0xFFFFFFFF, 16, true)));
            google.setTextColor(0xFF202124);
            room.addView(google);
        }

        LinearLayout composer = new LinearLayout(context);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setBackground(shape(surface, 26, true));
        composer.setPadding(dp(5), dp(5), dp(5), dp(5));
        draft = new EditText(context);
        draft.setBackground(null);
        draft.setHint("Message " + theme.label + "…");
        draft.setTextSize(16);
        draft.setTextColor(ink);
        draft.setHintTextColor(muted);
        draft.setSingleLine(true);
        draft.setPaddingRelative(dp(14), 0, dp(6), 0);
        draft.setImeOptions(EditorInfo.IME_ACTION_SEND);
        draft.setOnEditorActionListener((view, id, event) -> {
            if (id != EditorInfo.IME_ACTION_SEND) return false;
            send.run();
            return true;
        });
        composer.addView(draft, new LayoutParams(0, dp(48), 1));
        voice = icon("Speak", R.drawable.ic_mic, true, record);
        voice.setColorFilter(color(R.color.antirot_on_primary));
        composer.addView(voice);
        ImageButton submit = icon("Send", R.drawable.ic_send, true, send);
        submit.setVisibility(GONE);
        draft.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable value) {
                boolean ready = android.text.TextUtils.getTrimmedLength(value) > 0;
                if (ready == (submit.getVisibility() == VISIBLE)) return;
                submit.setVisibility(ready ? VISIBLE : GONE);
                voice.setColorFilter(ready ? muted : color(R.color.antirot_on_primary));
                voice.setBackground(feedback(shape(ready ? 0 : primary, 24, false)));
            }
        });
        composer.addView(submit);
        LayoutParams composerLayout = new LayoutParams(-1, -2);
        composerLayout.topMargin = dp(8);
        if (signedIn) room.addView(composer, composerLayout);
        room.addOnLayoutChangeListener((v, left, top, right, bottom, l, t, r, b) -> {
            int height = bottom - top;
            if (height == b - t) return;
            boolean small = height < dp(454) || getResources().getConfiguration().fontScale > 1.3f;
            if (small != compact) {
                compact = small;
                dial.setCompact(small);
                refreshHeading();
            }
        });

        preferences = new ScrollView(context);
        preferences.setVisibility(GONE);
        settings = column();
        settings.setPadding(0, dp(6), 0, dp(12));
        preferences.addView(settings);
        addView(preferences, new LayoutParams(-1, 0, 1));
        status = label("", 13, muted, false);
        status.setGravity(Gravity.CENTER);
        status.setMaxLines(3);
        status.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());
        status.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(GONE);
        status.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable value) {
                status.setVisibility(value.length() == 0 ? GONE : VISIBLE);
            }
        });
        status.setPadding(0, dp(8), 0, 0);
        addView(status);
    }

    void setRecording(boolean recording) {
        listening = recording;
        refreshArtwork();
        voice.setImageResource(recording ? R.drawable.ic_stop : R.drawable.ic_mic);
        voice.setContentDescription(recording ? "Stop recording" : "Speak");
        voice.setTooltipText(voice.getContentDescription());
    }

    boolean settingsOpen() {
        return preferences.getVisibility() == VISIBLE;
    }

    void toggleSettings() {
        boolean open = !settingsOpen();
        getContext().getSystemService(InputMethodManager.class).hideSoftInputFromWindow(getWindowToken(), 0);
        preferences.setVisibility(open ? VISIBLE : GONE);
        room.setVisibility(open ? GONE : VISIBLE);
        brand.setText(open ? "Settings" : "Antirot");
        updateStateLabel();
        refreshArtwork();
        actions.setVisibility(open ? GONE : VISIBLE);
        settingsToggle.setVisibility(open ? GONE : VISIBLE);
        back.setVisibility(open ? VISIBLE : GONE);
        updateBackGesture();
    }

    // Register only while the settings pane is visible. Rebuilding the panel
    // (for example on logout) must not retain the previous activity callback.
    private void updateBackGesture() {
        if (unregisterBack != null) {
            unregisterBack.run();
            unregisterBack = null;
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 && settingsOpen() && isAttachedToWindow()) {
            android.window.OnBackInvokedDispatcher dispatcher = findOnBackInvokedDispatcher();
            if (dispatcher == null) return;
            android.window.OnBackInvokedCallback close = this::toggleSettings;
            dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, close);
            unregisterBack = () -> dispatcher.unregisterOnBackInvokedCallback(close);
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateBackGesture();
    }

    @Override protected void onDetachedFromWindow() {
        if (unregisterBack != null) {
            unregisterBack.run();
            unregisterBack = null;
        }
        super.onDetachedFromWindow();
    }

    void showState(CoachState value, BiConsumer<String, String> send) {
        if (!current.name.equalsIgnoreCase(value.name)) {
            justFinished = "working".equalsIgnoreCase(current.name) && "idle".equalsIgnoreCase(value.name);
        }
        current = value;
        switch (value.name.toLowerCase(Locale.ROOT)) {
            case "working":
            case "idle": state.setText(""); break;
            case "break": state.setText("On break"); break;
            case "sleeping": state.setText("Sleeping"); break;
            case "vacation": state.setText("Away"); break;
            default: state.setText("Check in");
        }
        updateStateLabel();
        dial.show(value);
        actions.removeAllViews();
        refreshHeading();
        if (!signedIn) return;
        for (CoachQuickAction shortcut : CoachQuickAction.forState(value.name)) {
            boolean start = "idle".equalsIgnoreCase(value.name);
            String label = (start ? "Start" : "Finish") + (shortActions ? "" : " block");
            Button button = action(label, false, () -> send.accept(shortcut.message, shortcut.title));
            button.setContentDescription(shortcut.title);
            button.setTooltipText(shortcut.title);
            button.setGravity(Gravity.CENTER);
            button.setTextSize(15);
            button.setTextColor(accent);
            button.setMinHeight(dp(48));
            button.setPadding(dp(8), 0, dp(8), 0);
            if (actionIcons) {
                button.setCompoundDrawablePadding(dp(4));
                button.setCompoundDrawablesWithIntrinsicBounds(
                        start ? R.drawable.ic_start : R.drawable.ic_check, 0, 0, 0);
            }
            actions.addView(button, new LayoutParams(-2, -2));
        }
    }

    private void updateStateLabel() {
        state.setVisibility(signedIn && !settingsOpen() && state.length() > 0 ? VISIBLE : GONE);
    }

    private void refreshHeading() {
        boolean empty = messages.getChildCount() == 0;
        boolean working = "working".equalsIgnoreCase(current.name);
        boolean timed = current.deadline > 0;
        boolean pinned = timed && !compact && current.task.length() <= 52 && !current.task.contains("\n");
        body.setGravity(empty ? Gravity.CENTER_VERTICAL : Gravity.BOTTOM);
        refreshArtwork();
        today.setVisibility(empty && !working && !compact ? VISIBLE : GONE);
        task.setVisibility(pinned ? VISIBLE : GONE);
        task.setText(current.task.isEmpty() ? "Work in progress" : current.task);
        dial.setVisibility(timed ? VISIBLE : GONE);
        timerNote.setVisibility(working && !timed ? VISIBLE : GONE);
        String question;
        switch (current.name.toLowerCase(Locale.ROOT)) {
            case "working": question = task.getText().toString(); break;
            case "break": question = "Ready to get back to it?"; break;
            case "sleeping": question = "How did you sleep?"; break;
            case "vacation": question = "When would you like to check in?"; break;
            default: question = signedIn ? "What would you like to finish today?" : "Let’s start with one thing.";
        }
        intro.setVisibility(empty && (!signedIn || "idle".equalsIgnoreCase(current.name)) ? VISIBLE : GONE);
        prompt.setText(question);
        prompt.setTextSize(working || compact ? 25 : 34);
        prompt.setPadding(0, dp(working ? 10 : 0), 0, dp(10));
        prompt.setVisibility(!pinned && (empty || working) ? VISIBLE : GONE);
    }

    void addMessage(String speaker, String message) {
        boolean mine = "you".equals(speaker);
        if (mine) justFinished = false;
        boolean system = "system".equals(speaker);
        TextView entry = label(message, mine ? 16 : 17, system ? accent : ink, false);
        LayoutParams params = new LayoutParams(-2, -2);
        params.gravity = mine ? Gravity.END : Gravity.START;
        params.setMargins(mine ? dp(42) : 0, dp(9), mine ? 0 : dp(20), dp(12));
        if (mine) {
            GradientDrawable bubble = shape(color(R.color.antirot_bubble), 18, false);
            int curve = dp(18), corner = dp(5);
            bubble.setCornerRadii(new float[] { curve, curve, curve, curve, corner, corner, curve, curve });
            entry.setBackground(bubble);
            entry.setPadding(dp(16), dp(11), dp(16), dp(11));
        } else if (!system) {
            entry.setLineSpacing(0, 1.2f);
        }
        entry.setContentDescription((mine ? "You" : system ? "System" : "Coach") + ". " + message);
        followLatest = true;
        messages.addView(entry, params);
        refreshHeading();
    }

    void addPlayback(Button button) {
        followLatest = true;
        messages.addView(button);
    }

    Button action(String text, boolean filled, Runnable listener) {
        return action(getContext(), text, filled, listener);
    }

    static Button action(Context context, String text, boolean filled, Runnable listener) {
        Button button = new Button(context);
        float density = context.getResources().getDisplayMetrics().density;
        button.setText(text);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(Math.round(density * (filled ? 54 : 50)));
        button.setTextSize(16);
        button.setTextColor(context.getColor(filled ? R.color.antirot_on_primary : R.color.antirot_text));
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        int pad = Math.round(density * 10);
        button.setPadding(pad, pad, pad, pad);
        GradientDrawable background = new GradientDrawable();
        background.setColor(filled ? context.getColor(R.color.antirot_primary) : 0);
        background.setCornerRadius(density * (filled ? 16 : 8));
        button.setBackground(feedback(background));
        if (!filled) button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setStateListAnimator(null);
        button.setOnClickListener(view -> listener.run());
        return button;
    }

    private ImageView illustration(int radius) {
        ImageView image = new ImageView(getContext());
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setBackground(shape(surface, radius, false));
        image.setClipToOutline(true);
        image.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return image;
    }

    private void refreshArtwork() {
        boolean resting = "break".equalsIgnoreCase(current.name)
                || "sleeping".equalsIgnoreCase(current.name) || "vacation".equalsIgnoreCase(current.name);
        boolean working = "working".equalsIgnoreCase(current.name);
        boolean large = !compact && !listening && !working && !resting
                && !justFinished && messages.getChildCount() == 0;
        scene.setVisibility(large ? VISIBLE : GONE);
        boolean showAvatar = !large && !settingsOpen();
        avatar.setVisibility(showAvatar ? VISIBLE : GONE);
        brand.setCompoundDrawablesWithIntrinsicBounds(
                large && !settingsOpen() ? R.drawable.ic_antirot : 0, 0, 0, 0);
        if (showAvatar) {
            int pose = listening ? theme.listening : resting ? theme.resting
                    : working ? theme.working : justFinished ? theme.finished : theme.welcome;
            avatar.setImageResource(pose);
        }
    }

    void addThemePicker(SettingsStore store) {
        settingsGroup("Coach theme");
        LinearLayout row = null;
        for (CoachTheme option : CoachTheme.values()) {
            if (themes.size() % 3 == 0) {
                row = new LinearLayout(getContext());
                settings.addView(row);
            }
            LinearLayout tile = column();
            tile.setPadding(dp(4), dp(4), dp(4), dp(6));
            tile.setGravity(Gravity.CENTER_HORIZONTAL);
            tile.setContentDescription(option.label);
            tile.setFocusable(true);
            ImageView preview = illustration(10);
            preview.setImageResource(option.welcome);
            tile.addView(preview, new LayoutParams(-1, dp(72)));
            TextView name = label(option.label, 15, ink, true);
            name.setPadding(0, dp(4), 0, 0);
            name.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            name.setGravity(Gravity.CENTER);
            tile.addView(name);
            LayoutParams cell = new LayoutParams(0, -2, 1);
            cell.setMargins(dp(3), dp(4), dp(3), dp(4));
            row.addView(tile, cell);
            themes.put(option, tile);
            tile.setOnClickListener(v -> {
                store.setCoachTheme(option);
                selectTheme(option);
            });
        }
        selectTheme(store.getCoachTheme());
    }

    private void selectTheme(CoachTheme selected) {
        theme = selected;
        draft.setHint("Message " + theme.label + "…");
        scene.setImageResource(theme.welcome);
        themes.forEach((option, tile) -> {
            boolean active = option == theme;
            tile.setSelected(active);
            GradientDrawable background = shape(active ? color(R.color.antirot_bubble) : 0, 14, false);
            if (active) background.setStroke(dp(2), accent);
            tile.setBackground(feedback(background));
        });
        refreshArtwork();
    }

    void soundOption(String mode, String title, Runnable listener) {
        Button option = action(title, false, listener);
        sounds.put(mode, option);
        settings.addView(option);
    }

    void showSound(String selected) {
        sounds.forEach((mode, button) -> {
            boolean active = mode.equals(selected);
            button.setSelected(active);
            button.setCompoundDrawablesWithIntrinsicBounds(0, 0, active ? R.drawable.ic_check : 0, 0);
        });
    }

    void settingsGroup(String heading) {
        TextView title = label(heading, 15, accent, true);
        title.setPadding(dp(10), dp(24), 0, dp(9));
        settings.addView(title);
        View rule = new View(getContext());
        rule.setBackgroundColor(line);
        settings.addView(rule, new LayoutParams(-1, dp(1)));
    }

    private ImageButton icon(String description, int image, boolean filled, Runnable action) {
        ImageButton button = new ImageButton(getContext());
        button.setLayoutParams(new LayoutParams(dp(48), dp(48)));
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setImageResource(image);
        button.setBackground(feedback(shape(filled ? primary : 0, 24, false)));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private TextView label(String text, int size, int color, boolean medium) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(0, 1.12f);
        if (medium) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(VERTICAL);
        return column;
    }

    private static RippleDrawable feedback(GradientDrawable background) {
        return new RippleDrawable(ColorStateList.valueOf(0x409E8CA6), background, null);
    }

    private GradientDrawable shape(int color, int radius, boolean border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        if (border) drawable.setStroke(dp(1), line);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private int color(int id) { return getContext().getColor(id); }
    private int dp(int value) { return Math.round(getResources().getDisplayMetrics().density * value); }
}
