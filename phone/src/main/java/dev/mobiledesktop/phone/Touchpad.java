package dev.mobiledesktop.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import dev.mobiledesktop.link.Wire;

/** Relative pointer with a separate recognizer for desktop gestures. */
final class Touchpad extends View {
    interface Sink {
        void pointer(int action, int x, int y);
        void desktop(int action, int argument);
    }

    private final Sink sink;
    private static final int TAP_CHAIN_MS = 175;
    private static final int FINGER_JOIN_MS = 95;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int slop, doubleSlop, swipe;
    private final float[] startX = new float[4], startY = new float[4];
    private static final int UNDECIDED = 0, VERTICAL = 1, HORIZONTAL = 2, PINCH = 3;
    private float remainderX, remainderY, singleX, singleY, lastX, lastY;
    private float dx, dy, baseSpan, scrollOffset, lastTapX, lastTapY;
    private long started, secondFingerAt, lastTap;
    private int fingers, twoFinger;
    private boolean moved, dragging, dragArmed, multiMoved, lifted;
    private boolean dark;

    Touchpad(Context context, Sink sink) {
        super(context);
        this.sink = sink;
        var configuration = ViewConfiguration.get(context);
        slop = configuration.getScaledTouchSlop();
        doubleSlop = configuration.getScaledDoubleTapSlop();
        swipe = Math.max(slop * 4, dp(48));
        setContentDescription("电视触摸板");
        setClickable(true);
    }

    void cancel() {
        lastTap = 0;
        if (dragging || twoFinger != UNDECIDED) sink.pointer(Wire.PAD_CANCEL, 0, 0);
        dragging = false;
        fingers = twoFinger = 0;
    }

    void dark(boolean enabled) { dark = enabled; invalidate(); }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                getParent().requestDisallowInterceptTouchEvent(true);
                fingers = 1;
                twoFinger = UNDECIDED;
                lifted = dragging = moved = multiMoved = false;
                remainderX = remainderY = 0;
                dx = dy = 0;
                started = event.getEventTime();
                singleX = lastX = event.getX();
                singleY = lastY = event.getY();
                dragArmed = lastTap != 0 && started - lastTap <= TAP_CHAIN_MS
                        && Math.hypot(singleX - lastTapX, singleY - lastTapY) <= doubleSlop;
                lastTap = 0;
            }
            case MotionEvent.ACTION_POINTER_DOWN -> {
                if (dragging) {
                    sink.pointer(Wire.PAD_CANCEL, 0, 0);
                    dragging = false;
                }
                if (lifted || twoFinger != UNDECIDED) {
                    if (twoFinger != UNDECIDED) sink.pointer(Wire.PAD_CANCEL, 0, 0);
                    twoFinger = UNDECIDED;
                    fingers = 5; // This sequence has already committed to a different gesture.
                    return true;
                }
                int count = event.getPointerCount();
                if (count > fingers) {
                    fingers = count;
                    dx = dy = scrollOffset = 0;
                    multiMoved |= moved;
                    if (count > startX.length) return true;
                    for (int i = 0; i < count; i++) {
                        if (count > 2 && i != event.getActionIndex()) continue;
                        startX[i] = event.getX(i);
                        startY[i] = event.getY(i);
                    }
                    if (count == 2) {
                        secondFingerAt = event.getEventTime();
                        baseSpan = Math.max(1, span(event));
                    }
                }
            }
            case MotionEvent.ACTION_MOVE -> {
                if (fingers == 1) moveSingle(event);
                else measureMulti(event);
            }
            case MotionEvent.ACTION_POINTER_UP -> {
                measureMulti(event);
                lifted = true;
                if (twoFinger == PINCH) sink.pointer(Wire.PAD_ZOOM_END, 0, 0);
                else if (twoFinger == HORIZONTAL || twoFinger == VERTICAL) sink.pointer(Wire.PAD_SCROLL_END, 0, 0);
            }
            case MotionEvent.ACTION_UP -> {
                if (fingers == 1) {
                    moveSingle(event);
                    if (dragging) sink.pointer(Wire.PAD_UP, 0, 0);
                    else if (!moved && event.getEventTime() - started <= ViewConfiguration.getLongPressTimeout()) {
                        performClick();
                        sink.pointer(Wire.PAD_TAP, 0, 0);
                        if (!dragArmed) {
                            lastTap = event.getEventTime();
                            lastTapX = singleX;
                            lastTapY = singleY;
                        }
                    }
                } else if (fingers == 2 && twoFinger == UNDECIDED && !multiMoved
                        && event.getEventTime() - started <= ViewConfiguration.getLongPressTimeout()) {
                    sink.pointer(Wire.PAD_CONTEXT, 0, 0);
                } else if (fingers == 3 && Math.max(Math.abs(dx), Math.abs(dy)) >= swipe) {
                    if (Math.abs(dx) > Math.abs(dy)) sink.desktop(Wire.CYCLE_WINDOW, dx < 0 ? 1 : -1);
                    else sink.desktop(dy < 0 ? Wire.WINDOW_CARDS : Wire.EXPAND_WINDOW, 0);
                } else if (fingers == 4 && !multiMoved
                        && event.getEventTime() - started <= ViewConfiguration.getLongPressTimeout()) {
                    sink.desktop(Wire.RETURN, 0);
                }
                dragging = false;
                fingers = twoFinger = 0;
            }
            case MotionEvent.ACTION_CANCEL -> cancel();
            default -> {}
        }
        return true;
    }

    private void moveSingle(MotionEvent event) {
        float nx = event.getX(), ny = event.getY();
        if (!moved && Math.hypot(nx - singleX, ny - singleY) > slop * .35f) {
            moved = true;
            if (dragArmed || event.getEventTime() - started >= ViewConfiguration.getLongPressTimeout()) {
                dragging = true;
                sink.pointer(Wire.PAD_DOWN, 0, 0);
            }
        }
        if (!moved) return;
        float gain = Wire.WIDTH / (float) Math.max(1, getWidth());
        remainderX += (nx - lastX) * gain;
        remainderY += (ny - lastY) * gain;
        lastX = nx; lastY = ny;
        int mx = Math.round(remainderX), my = Math.round(remainderY);
        remainderX -= mx; remainderY -= my;
        if (mx != 0 || my != 0) sink.pointer(dragging ? Wire.PAD_DRAG : Wire.PAD_MOVE, mx, my);
    }

    private static float span(MotionEvent e) {
        return (float) Math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0));
    }

    private void measureMulti(MotionEvent event) {
        if (lifted || fingers < 2 || fingers > startX.length || event.getPointerCount() != fingers) return;
        float sumX = 0, sumY = 0;
        for (int i = 0; i < fingers; i++) {
            float offsetX = event.getX(i) - startX[i], offsetY = event.getY(i) - startY[i];
            sumX += offsetX;
            sumY += offsetY;
            if (Math.hypot(offsetX, offsetY) > slop) multiMoved = true;
        }
        dx = sumX / fingers;
        dy = sumY / fingers;
        if (fingers != 2) return;
        float current = span(event), travel = Math.max(Math.abs(dx), Math.abs(dy));
        if (twoFinger == UNDECIDED) {
            // Real fingers can land one at a time while the first two are already moving.
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE
                    && event.getEventTime() - secondFingerAt < FINGER_JOIN_MS) return;
            if (Math.abs(current - baseSpan) > 2 * slop && Math.abs(current - baseSpan) > travel * 1.4f) {
                twoFinger = PINCH;
                sink.pointer(Wire.PAD_ZOOM_START, current < baseSpan ? -1 : 1, 0);
                baseSpan = Math.max(1, current);
            } else if (travel > slop * 1.4f) {
                twoFinger = Math.abs(dx) > Math.abs(dy) ? HORIZONTAL : VERTICAL;
                sink.pointer(Wire.PAD_SCROLL_START,
                        twoFinger == HORIZONTAL ? (int) Math.signum(dx) : 0,
                        twoFinger == VERTICAL ? (int) Math.signum(dy) : 0);
            }
        }
        if (twoFinger == PINCH) sink.pointer(Wire.PAD_ZOOM,
                Math.round(Math.max(.2f, Math.min(4f, current / baseSpan)) * Wire.ZOOM_UNIT), 0);
        if (twoFinger == HORIZONTAL || twoFinger == VERTICAL) {
            float offset = twoFinger == HORIZONTAL ? dx : dy;
            float gain = 2.6f * Wire.WIDTH / Math.max(1, getWidth());
            int amount = Math.round((offset - scrollOffset) * gain);
            if (amount == 0) return;
            scrollOffset += amount / gain;
            sink.pointer(Wire.PAD_SCROLL, twoFinger == HORIZONTAL ? amount : 0, twoFinger == VERTICAL ? amount : 0);
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        if (dark) { canvas.drawColor(android.graphics.Color.BLACK); return; }
        paint.setColor(0xffdae8e3);
        paint.setStrokeWidth(dp(1));
        for (int col = dp(24); col < getWidth(); col += dp(24)) {
            for (int row = dp(24); row < getHeight(); row += dp(24)) canvas.drawPoint(col, row, paint);
        }
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        var path = new android.graphics.Path();
        path.moveTo(cx - dp(8), cy - dp(30));
        path.lineTo(cx + dp(15), cy - dp(14));
        path.lineTo(cx + dp(3), cy - dp(12));
        path.lineTo(cx - dp(4), cy - dp(4));
        path.close();
        paint.setColor(0xff659b8c);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(2));
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setColor(0xff213e36);
        paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        paint.setTextSize(dp(21));
        canvas.drawText("触摸板", cx, cy + dp(31), paint);
        paint.setTypeface(android.graphics.Typeface.DEFAULT);
        paint.setColor(0xff59746a);
        paint.setTextSize(dp(13));
        canvas.drawText("滑动移动指针，轻点完成点击", cx, cy + dp(58), paint);
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
