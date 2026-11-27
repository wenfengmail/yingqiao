package dev.mobiledesktop.phone;

import dev.mobiledesktop.link.Scene;
import dev.mobiledesktop.link.Wire;

/** A freeform drag is previewed immediately; Android commits the bounds on release. */
record WindowAdjustment(int slot, Scene.Area area, int x, int y, int horizontal, int vertical) {
    static WindowAdjustment at(Scene.Window window, int x, int y) {
        var a = window.area();
        int hx = a.edgeX(x), vy = a.edgeY(y);
        return hx != 0 || vy != 0 || y - a.top() < 55
                ? new WindowAdjustment(window.slot(), a, x, y, hx, vy) : null;
    }

    Scene.Area preview(int px, int py) {
        int l = area.left(), t = area.top(), r = area.right(), b = area.bottom();
        int dx = px - x, dy = py - y;
        int minW = Math.min(400, r - l), minH = Math.min(240, b - t);
        if (horizontal == 0 && vertical == 0) {
            dx = clamp(dx, -l, Wire.WIDTH - r);
            dy = clamp(dy, -t, Wire.HEIGHT - b);
            return new Scene.Area(l + dx, t + dy, r + dx, b + dy);
        }
        if (horizontal < 0) l = clamp(l + dx, 0, r - minW);
        if (horizontal > 0) r = clamp(r + dx, l + minW, Wire.WIDTH);
        if (vertical < 0) t = clamp(t + dy, 0, b - minH);
        if (vertical > 0) b = clamp(b + dy, t + minH, Wire.HEIGHT);
        return new Scene.Area(l, t, r, b);
    }

    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(value, max)); }
}
