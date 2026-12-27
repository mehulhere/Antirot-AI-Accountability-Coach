package com.mehulhere.antirot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Date;
import java.util.Locale;

/** A read-only session timer. Only the server can start or finish a work block. */
final class FocusDial extends LinearLayout {
    private final TextView remaining;
    private final TextView end;
    private final MinuteScale scale;
    private final Runnable tick = this::updateTime;
    private CoachState session = CoachState.UNKNOWN;

    FocusDial(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        remaining = new TextView(context);
        remaining.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        remaining.setTextColor(context.getColor(R.color.antirot_text));
        remaining.setLetterSpacing(-.035f);
        remaining.setFontFeatureSettings("tnum");
        remaining.setIncludeFontPadding(false);
        remaining.setMaxLines(1);
        remaining.setAutoSizeTextTypeUniformWithConfiguration(18, 58, 1, TypedValue.COMPLEX_UNIT_SP);
        remaining.setGravity(Gravity.CENTER_VERTICAL);
        remaining.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(remaining, new LayoutParams(0, dp(76), 1));
        end = new TextView(context);
        end.setGravity(Gravity.END);
        end.setTextSize(15);
        end.setLineSpacing(dp(3), 1);
        end.setTextColor(context.getColor(R.color.antirot_muted));
        row.addView(end);
        addView(row);
        scale = new MinuteScale(context);
        addView(scale, new LayoutParams(-1, dp(36)));
    }

    void setCompact(boolean compact) {
        remaining.getLayoutParams().height = dp(compact ? 44 : 76);
        scale.getLayoutParams().height = dp(compact ? 0 : 36);
        end.setTextSize(compact ? 13 : 15);
        requestLayout();
    }

    void show(CoachState state) {
        session = state;
        scale.setVisibility(state.minutes > 0 ? VISIBLE : GONE);
        if (state.deadline > 0) {
            String time = DateFormat.getTimeFormat(getContext()).format(new Date(state.deadline));
            end.setText((state.minutes > 0 ? state.minutes + " min block\n" : "") + "Ends at " + time);
        }
        updateTime();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible) updateTime();
        else removeCallbacks(tick);
    }

    private long millisecondsLeft() {
        return Math.max(0, session.deadline - System.currentTimeMillis());
    }

    private void updateTime() {
        removeCallbacks(tick);
        if (session.deadline <= 0 || !isShown()) return;
        long left = millisecondsLeft();
        long seconds = (left + 999) / 1000;
        String value = seconds == 0 ? "Time’s up" : seconds < 3600
                ? String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        remaining.setText(value);
        if (left == 0) end.setText("Check in with\nyour coach");
        if (session.minutes > 0) {
            scale.elapsed = 1 - Math.min(1f, left / (session.minutes * 60_000f));
            scale.invalidate();
        }
        if (left > 0) postDelayed(tick, (left - 1) % 1000 + 1);
    }

    @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        long seconds = (millisecondsLeft() + 999) / 1000;
        info.setContentDescription(seconds == 0 ? "Time’s up. Check in."
                : seconds / 60 + " minutes " + seconds % 60 + " seconds remaining");
    }

    /** The marker moves across a fixed scale, even on very long sessions. */
    private static final class MinuteScale extends View {
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int elapsedColor, futureColor;
        private float elapsed;

        MinuteScale(Context context) {
            super(context);
            elapsedColor = context.getColor(R.color.antirot_accent);
            futureColor = context.getColor(R.color.antirot_ticks);
            ink.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            float unit = getResources().getDisplayMetrics().density;
            float start = unit * 3, width = getWidth() - 2 * start;
            float marker = start + width * elapsed;
            int groups = Math.max(1, Math.min(12, (int) (width / (32 * unit))));
            for (int i = 0; i <= groups * 5; i++) {
                float fraction = (float) i / (groups * 5);
                float x = start + width * fraction;
                if (Math.abs(x - marker) < 4 * unit) continue;
                float h = unit * (i % 5 == 0 ? 9 : 5);
                ink.setColor(fraction <= elapsed ? elapsedColor : futureColor);
                ink.setStrokeWidth(unit * 2);
                canvas.drawLine(x, getHeight() / 2f - h, x, getHeight() / 2f + h, ink);
            }
            ink.setColor(elapsedColor);
            ink.setStrokeWidth(unit * 4);
            canvas.drawLine(marker, 5 * unit, marker, getHeight() - 5 * unit, ink);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
