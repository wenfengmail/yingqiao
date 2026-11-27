package dev.mobiledesktop.link;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** TV canvas coordinates and hit regions, shared by the renderer and input router. */
public record Scene(boolean fullMode, int focus, List<Window> windows, int x, int y,
                    int page, int back, boolean screenOff, boolean confirming, boolean overview, Area adjusting,
                    boolean restored, boolean pointerVisible, long frame, int menuSlot, String notice) {
    public static final int PAGE_SIZE = 18;
    public static final int BACK_APP = 1, BACK_WINDOW = 2, BACK_SESSION = 3;
    public static final Area ENTIRE_SCREEN = new Area(0, 0, Wire.WIDTH, Wire.HEIGHT);
    public static final Area CARD_BACK = new Area(1550, 41, 1820, 119);
    public static final Area PREVIOUS = new Area(74, 812, 238, 890);
    public static final Area NEXT = new Area(1682, 875, 1846, 953);
    public static final Area CONTINUE = new Area(635, 577, 940, 663);
    public static final Area END = new Area(974, 577, 1285, 663);
    public static final Scene EMPTY = new Scene(false, -1, Collections.emptyList(),
            Wire.WIDTH / 2, Wire.HEIGHT / 2, 0, 0, false, false, false, null, false, false,
            Wire.NO_FRAME, -1, "");

    public record Area(int left, int top, int right, int bottom) {
        public boolean contains(int x, int y) {
            return x >= left && x < right && y >= top && y < bottom;
        }
        public int edgeX(int x) { return x - left < 26 ? -1 : right - x <= 26 ? 1 : 0; }
        public int edgeY(int y) { return y - top < 16 ? -1 : bottom - y <= 26 ? 1 : 0; }
    }

    public record Window(int slot, Area area, boolean maximized) {
        public boolean visible() { return area != null; }

        public Area menuButton() {
            int middle = (area.left() + area.right()) / 2;
            return new Area(middle - 38, area.top() + 14, middle + 38, area.top() + 60);
        }

        public Area menuItem(int row) {
            int left = (area.left() + area.right()) / 2 - 108, top = area.top() + 64 + row * 50;
            return new Area(left, top, left + 216, top + 50);
        }
    }

    public Window menuWindow() {
        for (Window w : windows) if (w.slot() == menuSlot && w.visible() && !w.maximized()) return w;
        return null;
    }

    public Scene keepWindowLayout(Scene shown) {
        return new Scene(fullMode, shown.focus, shown.windows, x, y, page, back, screenOff, confirming,
                overview, adjusting, restored, pointerVisible, shown.frame, -1, notice);
    }

    public Window windowAt(int px, int py) {
        for (int i = windows.size() - 1; i >= 0; i--) {
            Window w = windows.get(i);
            if (w.visible() && w.area().contains(px, py)) return w;
        }
        return null;
    }

    public static Area tile(int index) {
        // Start with the four icons on the right, then append columns to their left.
        int band = index / 6, side = index % 2;
        int left = band == 0 ? 1390 + side * 220 : 1170 - ((band - 1) * 2 + side) * 220;
        int top = 325 + index % 6 / 2 * 177;
        return new Area(left, top, left + 190, top + 154);
    }

    public Area overviewItem(int index) {
        int left = 80 + index * 444;
        return new Area(left, 190, left + 420, 822);
    }

    public List<Window> cardWindows() {
        var ordered = new ArrayList<>(windows);
        ordered.sort(java.util.Comparator.comparingInt(Window::slot));
        return ordered;
    }

    void write(DataOutputStream out) throws IOException {
        out.writeBoolean(fullMode);
        out.writeShort(focus);
        out.writeShort(x);
        out.writeShort(y);
        out.writeByte(page);
        out.writeByte(back);
        out.writeBoolean(screenOff);
        out.writeBoolean(confirming);
        out.writeBoolean(overview);
        out.writeBoolean(restored);
        out.writeBoolean(pointerVisible);
        out.writeLong(frame);
        out.writeShort(menuSlot);
        out.writeUTF(notice);
        out.writeBoolean(adjusting != null);
        if (adjusting != null) writeArea(out, adjusting);
        out.writeByte(windows.size());
        for (Window window : windows) {
            out.writeShort(window.slot());
            out.writeBoolean(window.maximized());
            out.writeBoolean(window.visible());
            if (window.visible()) writeArea(out, window.area());
        }
    }

    private static void writeArea(DataOutputStream out, Area area) throws IOException {
        out.writeShort(area.left()); out.writeShort(area.top());
        out.writeShort(area.right()); out.writeShort(area.bottom());
    }

    private static Area readArea(DataInputStream in) throws IOException {
        Area area = new Area(in.readShort(), in.readShort(), in.readShort(), in.readShort());
        if (area.left() < 0 || area.top() < 0 || area.right() > Wire.WIDTH || area.bottom() > Wire.HEIGHT
                || area.left() >= area.right() || area.top() >= area.bottom()) throw new IOException("INVALID_WINDOW_BOUNDS");
        return area;
    }

    static Scene read(DataInputStream in, int count) throws IOException {
        boolean fullscreen = in.readBoolean();
        int focus = in.readShort(), x = in.readUnsignedShort(), y = in.readUnsignedShort();
        int page = in.readUnsignedByte(), back = in.readUnsignedByte();
        boolean off = in.readBoolean(), confirming = in.readBoolean(), overview = in.readBoolean(), restored = in.readBoolean();
        boolean pointerVisible = in.readBoolean();
        long frame = in.readLong();
        int menuSlot = in.readShort();
        String notice = in.readUTF();
        Area adjusting = in.readBoolean() ? readArea(in) : null;
        int size = in.readUnsignedByte();
        if (size > (fullscreen ? 1 : 4) || x >= Wire.WIDTH || y >= Wire.HEIGHT || frame < Wire.NO_FRAME
                || menuSlot < -1 || menuSlot >= count || notice.length() > 160
                || page > Math.max(0, (count - 1) / PAGE_SIZE) || back > BACK_SESSION
                || (overview && (fullscreen || confirming)) || (adjusting != null && (fullscreen || confirming || overview))) {
            throw new IOException("INVALID_SCENE");
        }
        var windows = new ArrayList<Window>(size);
        for (int i = 0; i < size; i++) {
            int slot = in.readUnsignedShort();
            boolean maximized = in.readBoolean(), visible = in.readBoolean();
            if (slot >= count || windows.stream().anyMatch(w -> w.slot() == slot)) throw new IOException("INVALID_WINDOW");
            Area area = visible ? readArea(in) : null;
            windows.add(new Window(slot, area, maximized));
        }
        if (focus != -1 && windows.stream().noneMatch(w -> w.slot() == focus && w.visible())) {
            throw new IOException("INVALID_SCENE_FOCUS");
        }
        return new Scene(fullscreen, focus, Collections.unmodifiableList(windows), x, y,
                page, back, off, confirming, overview, adjusting, restored, pointerVisible, frame, menuSlot, notice);
    }
}
