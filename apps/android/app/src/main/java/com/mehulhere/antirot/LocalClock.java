package com.mehulhere.antirot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.Gravity;
import android.widget.TextClock;

import java.util.Calendar;

/** The hands share TextClock's minute updates and the device's local time zone. */
final class LocalClock extends TextClock {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int face, ink, accent;

    LocalClock(Context context) {
        super(context);
        face = context.getColor(R.color.antirot_bubble);
        ink = context.getColor(R.color.antirot_text);
        accent = context.getColor(R.color.antirot_accent);
        setFormat12Hour("EEEE, MMMM d\nh:mm a");
        setFormat24Hour("EEEE, MMMM d\nHH:mm");
        setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        setTextColor(context.getColor(R.color.antirot_muted));
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        setTextSize(16);
        setLineSpacing(dp(3), 1);
        setMinHeight(dp(92));
        setPaddingRelative(dp(84), 0, 0, dp(24));
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Calendar now = Calendar.getInstance();
        canvas.save();
        float x = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? getWidth() - dp(34) : dp(34);
        canvas.translate(x, (getHeight() - getPaddingBottom()) / 2f);
        canvas.scale(dp(34) / 34f, dp(34) / 34f);
        paint.setColor(face);
        canvas.drawCircle(0, 0, 34, paint);
        paint.setColor(accent);
        paint.setStrokeWidth(2);
        for (int i = 0; i < 12; i++) {
            canvas.drawLine(0, -28, 0, i % 3 == 0 ? -23 : -27, paint);
            canvas.rotate(30);
        }
        float minutes = now.get(Calendar.MINUTE);
        paint.setColor(ink);
        paint.setStrokeWidth(3.5f);
        canvas.save();
        canvas.rotate(30 * now.get(Calendar.HOUR) + minutes / 2);
        canvas.drawLine(0, 0, 0, -14, paint);
        canvas.restore();
        canvas.rotate(minutes * 6);
        paint.setStrokeWidth(2.5f);
        canvas.drawLine(0, 0, 0, -21, paint);
        paint.setColor(accent);
        canvas.drawCircle(0, 0, 3, paint);
        canvas.restore();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
