package org.clipshot;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * The laptop, this phone, and what is between them: a line with the way they are connected, dots that search, or a gap.
 * It says the same as the words below it, so a screen reader skips it. It only moves while something really does.
 */
final class LinkFigure extends View {
    static final int JOINED = 0, SEARCHING = 1, APART = 2, RESTING = 3, NEW = 4;
    private static final int WIDE = 280, HIGH = 124; // in dp; everything below is drawn on this

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final Path path = new Path();
    private final ValueAnimator clock = ValueAnimator.ofFloat(0, 1);
    private final int ink, back, accent, glass, line, alert, onAlert;
    private int kind = SEARCHING, moving, icon; // moving: 1 to the laptop, -1 to the phone, 0 nothing
    private int battery = 55; // in percent; how full the phone is drawn, as in the laptop's window
    private boolean ringing;
    private Drawable badge;

    LinkFigure(Context c) {
        super(c);
        ink = c.getColor(R.color.on_good);
        back = c.getColor(R.color.page);
        accent = c.getColor(R.color.primary);
        glass = c.getColor(R.color.good);
        line = c.getColor(R.color.faint);
        alert = c.getColor(R.color.alert);
        onAlert = c.getColor(R.color.on_alert);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        clock.setDuration(1400);
        clock.setRepeatCount(ValueAnimator.INFINITE);
        clock.setInterpolator(new LinearInterpolator());
        clock.addUpdateListener(a -> invalidate());
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** {@code icon}: how they are connected, or why they aren't. */
    void show(int kind, int icon, int moving, boolean ringing) {
        if (kind == this.kind && icon == this.icon && moving == this.moving && ringing == this.ringing) return;
        if (icon != this.icon) badge = icon == 0 ? null : getContext().getDrawable(icon).mutate();
        this.kind = kind;
        this.icon = icon;
        this.moving = moving;
        this.ringing = ringing;
        animate(isShown());
        invalidate();
    }

    void battery(int percent) {
        if (percent < 0 || percent > 100 || percent == battery) return;
        battery = percent;
        invalidate();
    }

    private void animate(boolean seen) {
        boolean wanted = seen && ValueAnimator.areAnimatorsEnabled() && (kind == SEARCHING || moving != 0 || ringing);
        if (wanted && !clock.isStarted()) clock.start();
        else if (!wanted && clock.isStarted()) clock.cancel();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        animate(visible);
    }

    @Override protected void onDetachedFromWindow() {
        clock.cancel();
        super.onDetachedFromWindow();
    }

    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Math.round(HIGH * getResources().getDisplayMetrics().density));
    }

    @Override protected void onDraw(Canvas c) {
        float dp = getResources().getDisplayMetrics().density, fit = Math.min(1, getWidth() / dp / WIDE);
        c.translate(getWidth() / 2f - WIDE * dp * fit / 2, HIGH * dp * (1 - fit) / 2);
        c.scale(dp * fit, dp * fit);
        float now = clock.isStarted() ? (float) clock.getAnimatedValue() : 0.5f;
        between(c, now);
        laptop(c);
        phone(c, now);
    }

    private void round(Canvas c, float left, float top, float right, float bottom, float corner, int color) {
        box.set(left, top, right, bottom);
        fill.setColor(color);
        c.drawRoundRect(box, corner, corner, fill);
    }

    private void laptop(Canvas c) {
        round(c, 10, 22, 108, 92, 7, ink);
        round(c, 15, 27, 103, 88, 3, kind == JOINED ? glass : back);
        round(c, 0, 88, 118, 98, 5, accent);
        if (kind != JOINED) return;
        // the arrow of the app's icon
        stroke.setColor(accent);
        stroke.setStrokeWidth(5);
        path.rewind();
        path.moveTo(47, 57);
        path.lineTo(70, 57);
        path.moveTo(61, 48);
        path.lineTo(70, 57);
        path.lineTo(61, 66);
        c.drawPath(path, stroke);
    }

    private void phone(Canvas c, float now) {
        c.save();
        if (ringing) c.rotate(5 * (float) Math.sin(now * 2 * Math.PI * 4) * (now < 0.6f ? 1 : 0), 250, 62);
        round(c, 225, 18, 275, 106, 11, ink);
        round(c, 229, 22, 271, 102, 8, kind == JOINED ? glass : back);
        if (kind == JOINED) {
            c.save();
            c.clipRect(229, 102 - 80 * Math.max(battery, 5) / 100f, 271, 102);
            round(c, 229, 22, 271, 102, 8, accent);
            c.restore();
        }
        round(c, 243, 28, 257, 32, 2, kind == JOINED && battery > 90 ? glass : ink);
        c.restore();
        if (!ringing) return;
        stroke.setColor(accent);
        stroke.setStrokeWidth(4);
        for (int i = 0; i < 2; i++) {
            float r = 42 + i * 13;
            stroke.setAlpha(now * 2 > i && now < 0.85f ? 255 : 70);
            box.set(250 - r, 62 - r, 250 + r, 62 + r);
            c.drawArc(box, 200, 40, false, stroke);
        }
        stroke.setAlpha(255);
    }

    private void between(Canvas c, float now) {
        float from = 128, to = ringing ? 186 : 215, y = 62, middle = (from + to) / 2;
        if (kind == SEARCHING) {
            for (int i = 0; i < 5; i++) {
                float x = from + 6 + i * (to - from - 12) / 4, near = 1 - Math.min(1, Math.abs(now * 6 - 1 - i));
                fill.setColor(accent);
                fill.setAlpha(clock.isStarted() ? 70 + Math.round(185 * near) : 150);
                c.drawCircle(x, y, 3.5f + 1.5f * near, fill);
            }
            return;
        }
        stroke.setColor(kind == JOINED ? accent : line);
        stroke.setStrokeWidth(4);
        float gap = kind == APART || kind == NEW ? 24 : 0;
        c.drawLine(from, y, middle - gap, y, stroke);
        c.drawLine(middle + gap, y, to, y, stroke);
        if (kind == JOINED && moving != 0) {
            for (int i = 0; i < 2; i++) {
                float at = (now + i / 2f) % 1, x = moving > 0 ? to - at * (to - from) : from + at * (to - from);
                fill.setColor(accent);
                c.drawCircle(x, y, 5.5f, fill);
            }
        }
        if (badge == null) return;
        fill.setColor(kind == JOINED || kind == NEW ? glass : kind == APART ? alert : back);
        c.drawCircle(middle, y, 18, fill);
        if (kind == RESTING) {
            stroke.setStrokeWidth(2);
            c.drawCircle(middle, y, 18, stroke);
        }
        badge.setTint(kind == APART ? onAlert : ink);
        badge.setBounds(Math.round(middle - 11), Math.round(y - 11), Math.round(middle + 11), Math.round(y + 11));
        badge.draw(c);
    }
}
