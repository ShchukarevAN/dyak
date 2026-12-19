package io.github.dyak;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** A small touchable microphone indicator shown while Android dictation is recording. */
final class RecordingOverlayView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arc = new RectF();
    private final float density;
    private float level;

    RecordingOverlayView(Context context, OnClickListener stopListener) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setClickable(true);
        setFocusable(false);
        setContentDescription("Остановить запись Дьяка");
        setOnClickListener(stopListener);
        setLayerType(View.LAYER_TYPE_SOFTWARE, null);
    }

    void setLevel(float level) {
        this.level = Math.max(0.0f, Math.min(1.0f, level));
        setContentDescription(String.format(
                java.util.Locale.US, "Остановить запись Дьяка, уровень %.0f процентов", this.level * 100));
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2.0f;
        float cy = getHeight() / 2.0f;
        float radius = Math.min(getWidth(), getHeight()) * 0.36f;

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.argb(232, 28, 34, 48));
        paint.setShadowLayer(dp(8), 0, dp(3), Color.argb(120, 0, 0, 0));
        canvas.drawCircle(cx, cy, radius, paint);
        paint.clearShadowLayer();

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(4));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(levelColor());
        arc.set(cx - radius - dp(4), cy - radius - dp(4),
                cx + radius + dp(4), cy + radius + dp(4));
        canvas.drawArc(arc, -135, 270 * level, false, paint);

        paint.setColor(Color.WHITE);
        paint.setStrokeWidth(dp(3));
        paint.setStrokeCap(Paint.Cap.ROUND);
        RectF microphone = new RectF(
                cx - dp(7), cy - dp(15), cx + dp(7), cy + dp(7));
        canvas.drawRoundRect(microphone, dp(7), dp(7), paint);
        arc.set(cx - dp(13), cy - dp(7), cx + dp(13), cy + dp(15));
        canvas.drawArc(arc, 0, 180, false, paint);
        canvas.drawLine(cx, cy + dp(15), cx, cy + dp(20), paint);
        canvas.drawLine(cx - dp(7), cy + dp(20), cx + dp(7), cy + dp(20), paint);
    }

    private int levelColor() {
        if (level > 0.85f) return Color.rgb(244, 92, 92);
        if (level > 0.55f) return Color.rgb(255, 193, 7);
        return Color.rgb(76, 210, 130);
    }

    private float dp(float value) {
        return value * density;
    }
}
