package dev.mobiledesktop.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.mobiledesktop.link.Scene;
import dev.mobiledesktop.link.Wire;

import java.util.List;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;

public final class TvActivity extends Activity implements SurfaceHolder.Callback {
    private static final int BG = 0xff111b1a, MINT = 0xff50b59b, WHITE = 0xffedf6f3, MUTED = 0xff9db7ae;
    private static final int DESKTOP = 0xffa6b4ac, DESKTOP_INK = 0xff203e35;
    private final HashMap<Integer, Bitmap> cardPreviews = new HashMap<>();
    private SurfaceView video;
    private Board board;
    private LinearLayout setup;
    private TextView title, detail;
    private Button forget;
    private Surface surface;
    private TvReceiver receiver;
    private AlertDialog dialog;
    private CompletableFuture<Boolean> approval;
    private int attempt, legacyX = 960, legacyY = 540;
    private boolean foreground, connected, hasScene;
    private List<TvReceiver.App> apps;
    private Scene scene = Scene.EMPTY;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        immersive();
        var root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        var viewport = new FrameLayout(this) {
            @Override protected void onMeasure(int width, int height) {
                int w = MeasureSpec.getSize(width), h = MeasureSpec.getSize(height);
                if ((long) w * Wire.HEIGHT > (long) h * Wire.WIDTH) w = h * Wire.WIDTH / Wire.HEIGHT;
                else h = w * Wire.HEIGHT / Wire.WIDTH;
                super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
            }
        };
        video = new SurfaceView(this);
        video.getHolder().setFixedSize(Wire.WIDTH, Wire.HEIGHT);
        video.getHolder().addCallback(this);
        board = new Board();
        viewport.addView(video, new FrameLayout.LayoutParams(-1, -1));
        viewport.addView(board, new FrameLayout.LayoutParams(-1, -1));
        root.addView(viewport, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        setup = new LinearLayout(this);
        setup.setOrientation(LinearLayout.VERTICAL);
        setup.setGravity(Gravity.CENTER);
        setup.setBackgroundColor(BG);
        var symbol = new View(this) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                c.scale(getWidth() / 112f, getHeight() / 81f);
                p.setColor(MINT); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3);
                c.drawRoundRect(3, 3, 109, 70, 6, 6, p);
                c.drawLine(35, 79, 77, 79, p);
            }
        };
        var illustration = new LinearLayout.LayoutParams(dp(116), dp(84));
        illustration.setMargins(0, 0, 0, dp(22));
        setup.addView(symbol, illustration);
        title = text("等待手机连接", 32, WHITE, true);
        setup.addView(title);
        detail = text("", 16, MUTED, false);
        detail.setPadding(dp(12), dp(12), dp(12), dp(12));
        setup.addView(detail);
        var name = text("电视名称 · " + TvReceiver.deviceName(), 15, MINT, true);
        var badge = new LinearLayout.LayoutParams(-2, -2);
        badge.topMargin = dp(8);
        setup.addView(name, badge);
        forget = new Button(this);
        forget.setText("忘记已配对的手机");
        forget.setOnClickListener(v -> show(new AlertDialog.Builder(this).setTitle("忘记已配对的手机？")
                .setMessage("下次连接时，两端需要重新核对配对码。")
                .setNegativeButton("取消", null).setPositiveButton("忘记", (d, which) -> {
                    getSharedPreferences(TvReceiver.TRUST, MODE_PRIVATE).edit().remove(TvReceiver.SECRET).apply();
                    reset(false);
                    begin();
                })));
        setup.addView(forget);
        root.addView(setup, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        reset(false);
    }

    private TextView text(String copy, int size, int color, boolean bold) {
        var view = new TextView(this);
        view.setText(copy);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private void begin() {
        if (!foreground || surface == null || receiver != null) return;
        int id = ++attempt;
        TvReceiver next = new TvReceiver(this, new TvReceiver.Events() {
            private void update(Runnable action) { runOnUiThread(() -> { if (attempt == id) action.run(); }); }

            @Override public void waiting(boolean remembersPhone) {
                update(() -> {
                    dismissDialog();
                    forget.setVisibility(remembersPhone ? View.VISIBLE : View.GONE);
                    if (remembersPhone) forget.requestFocus();
                });
            }

            @Override public CompletableFuture<Boolean> confirm(String code) {
                var decision = new CompletableFuture<Boolean>();
                runOnUiThread(() -> {
                    if (attempt != id) { decision.complete(false); return; }
                    TvActivity.this.show(new AlertDialog.Builder(TvActivity.this).setTitle("核对配对码")
                            .setMessage(code + "\n请确认手机上显示相同数字。")
                            .setNegativeButton("拒绝", (d, which) -> decision.complete(false))
                            .setPositiveButton("数字一致", (d, which) -> decision.complete(true))
                            .setOnCancelListener(d -> decision.complete(false)));
                    approval = decision;
                });
                return decision;
            }

            @Override public void connected() {
                update(() -> {
                    dismissDialog();
                    connected = true;
                    title.setText("正在连接手机…");
                });
            }

            @Override public void apps(List<TvReceiver.App> list) { update(() -> apps = list); }

            @Override public void desktop(Scene current) {
                update(() -> {
                    boolean capture = current.overview() && !scene.overview();
                    scene = current;
                    hasScene = true;
                    setup.setVisibility(View.GONE);
                    cardPreviews.keySet().removeIf(slot -> current.windows().stream().noneMatch(w -> w.slot() == slot));
                    if (capture) captureCardPreviews();
                    board.postInvalidateOnAnimation();
                });
            }

            @Override public void desktopError(String error) { update(() -> message(error)); }
            @Override public void audioUnavailable() { update(() -> message("媒体声音暂不可用，继续投屏")); }

            @Override public void state(int state) {
                update(() -> {
                    if (state == Wire.READY && apps == null) {
                        setup.setVisibility(View.GONE);
                        board.invalidate();
                    }
                });
            }

            @Override public void ended(String reason) {
                update(() -> {
                    reset(reason != null);
                    setup.postDelayed(() -> { if (attempt == id + 1) begin(); }, 400);
                });
            }
        });
        receiver = next;
        Surface target = surface;
        new Thread(() -> next.run(target), "md-tv-receiver").start();
    }

    private void reset(boolean interrupted) {
        ++attempt;
        if (receiver != null) receiver.cancel();
        receiver = null;
        dismissDialog();
        scene = Scene.EMPTY;
        apps = null;
        connected = hasScene = false;
        legacyX = 960; legacyY = 540;
        board.message = null;
        cardPreviews.clear();
        setup.setVisibility(View.VISIBLE);
        forget.setVisibility(View.GONE);
        title.setText(interrupted ? "手机连接已断开" : "等待手机连接");
        detail.setText(interrupted ? "请在手机端重新连接。" : "打开手机端映桥，选择这台电视即可连接。");
        board.invalidate();
    }

    private void message(String message) {
        board.message = message;
        board.invalidate();
        board.postDelayed(() -> {
            if (message.equals(board.message)) { board.message = null; board.invalidate(); }
        }, 2800);
    }

    private void dismissDialog() {
        if (approval != null) approval.complete(false);
        approval = null;
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private void show(AlertDialog.Builder builder) {
        dismissDialog();
        dialog = builder.show();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (receiver == null || !connected) return super.dispatchKeyEvent(event);
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                if (apps == null && !hasScene) {
                    reset(false);
                    begin();
                } else receiver.desktop(Wire.RETURN, 0);
            }
            return true;
        }
        int media = switch (key) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> Wire.PLAY_PAUSE;
            case KeyEvent.KEYCODE_MEDIA_PLAY -> Wire.PLAY;
            case KeyEvent.KEYCODE_MEDIA_PAUSE -> Wire.PAUSE;
            case KeyEvent.KEYCODE_MEDIA_REWIND -> Wire.BACK_10;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> Wire.FORWARD_10;
            default -> 0;
        };
        if (media != 0 && apps != null) {
            if (!scene.confirming() && !scene.overview() && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                receiver.media(media);
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                if (apps == null) receiver.tap(legacyX, legacyY);
                else if (scene.focus() >= 0 && !scene.confirming() && !scene.overview()
                        && event.getEventTime() - event.getDownTime() >= 500) {
                    show(new AlertDialog.Builder(this).setTitle("播放控制")
                            .setItems(new String[]{"播放 / 暂停", "后退 10 秒", "前进 10 秒"}, (d, choice) -> {
                                if (receiver != null) receiver.media(new int[]{Wire.PLAY_PAUSE, Wire.BACK_10, Wire.FORWARD_10}[choice]);
                            }));
                } else receiver.desktop(Wire.CLICK, 0);
            }
            return true;
        }
        int dx = 0, dy = 0;
        int step = event.getRepeatCount() > 3 ? 48 : 24;
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_LEFT -> dx = -step;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> dx = step;
            case KeyEvent.KEYCODE_DPAD_UP -> dy = -step;
            case KeyEvent.KEYCODE_DPAD_DOWN -> dy = step;
            default -> { return super.dispatchKeyEvent(event); }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (apps != null) receiver.desktop(Wire.MOVE, dx << 16 | dy & 0xffff);
            else {
                legacyX = Math.max(0, Math.min(1919, legacyX + dx));
                legacyY = Math.max(0, Math.min(1079, legacyY + dy));
                board.invalidate();
            }
        }
        return true;
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { surface = holder.getSurface(); begin(); }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) { surface = null; reset(false); }
    @Override protected void onStart() { super.onStart(); foreground = true; begin(); }
    @Override protected void onStop() { foreground = false; reset(false); super.onStop(); }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) immersive();
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private void captureCardPreviews() {
        Surface target = surface;
        if (target == null || !target.isValid() || scene.fullMode()) return;
        List<Scene.Window> windows = scene.windows();
        for (int i = 0; i < windows.size(); i++) {
            var window = windows.get(i);
            if (!window.visible() || window.maximized()) continue;
            var a = window.area();
            boolean covered = false;
            for (int j = i + 1; j < windows.size(); j++) {
                var b = windows.get(j).area();
                if (b != null && a.left() < b.right() && a.right() > b.left()
                        && a.top() < b.bottom() && a.bottom() > b.top()) { covered = true; break; }
            }
            if (covered) continue;
            int id = attempt;
            int height = Math.max(1, Math.round((a.bottom() - a.top()) * 320f / (a.right() - a.left())));
            var image = Bitmap.createBitmap(320, Math.min(height, 420), Bitmap.Config.ARGB_8888);
            try {
                PixelCopy.request(target, new Rect(a.left(), a.top(), a.right(), a.bottom()), image, result -> {
                    if (result == PixelCopy.SUCCESS && id == attempt && scene.windows().contains(window)
                            && (scene.overview() || scene.focus() == window.slot())) {
                        cardPreviews.put(window.slot(), image);
                        board.invalidate();
                    } else image.recycle();
                }, new Handler(getMainLooper()));
            } catch (IllegalArgumentException ignored) { image.recycle(); }
        }
    }

    private final class Board extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF imageBounds = new RectF();
        String message;
        Board() { super(TvActivity.this); }

        @Override protected void onDraw(Canvas c) {
            if (!connected) return;
            c.save();
            c.scale(getWidth() / 1920f, getHeight() / 1080f);
            if (!hasScene) {
                pointer(c, legacyX, legacyY);
                c.restore();
                return;
            }
            c.save();
            for (var w : scene.windows()) if (w.visible()) {
                var a = w.area();
                c.clipOutRect(a.left(), a.top(), a.right(), a.bottom());
            }
            c.drawColor(DESKTOP);
            label(c, "映桥 · 应用", 80, 87, 36, DESKTOP_INK, true);
            label(c, scene.fullMode() ? "全屏模式投屏" : "窗口模式投屏", 1480, 87, 26, DESKTOP_INK, false);
            if (apps != null) {
                if (apps.isEmpty()) center(c, "手机端没有可显示的应用", 960, 485, 37, DESKTOP_INK, true);
                int start = scene.page() * Scene.PAGE_SIZE;
                for (int i = 0; i < Scene.PAGE_SIZE && start + i < apps.size(); i++) {
                    var a = Scene.tile(i);
                    boolean hover = scene.pointerVisible() && a.contains(scene.x(), scene.y())
                            && scene.windowAt(scene.x(), scene.y()) == null;
                    float mid = (a.left() + a.right()) / 2f;
                    if (hover) box(c, a, 24, 0x38326c58);
                    icon(c, start + i, mid, a.top() + 60, 92);
                    center(c, shorten(apps.get(start + i).label(), 10), mid, a.top() + 139, 25, DESKTOP_INK, true);
                }
                if (scene.page() > 0) pill(c, Scene.PREVIOUS, "‹  上一页", false);
                if ((scene.page() + 1) * Scene.PAGE_SIZE < apps.size()) pill(c, Scene.NEXT, "下一页  ›", false);
            }
            c.restore();
            if (!scene.fullMode() && !scene.overview()) {
                drawWindowDepth(c);
                drawWindowMenus(c);
            }
            if (scene.adjusting() != null) drawAdjustment(c, scene.adjusting());
            else if (scene.pointerVisible() && !scene.fullMode() && !scene.overview() && !scene.confirming()) drawResizeHint(c);
            if (scene.overview()) drawCards(c);
            if (scene.screenOff()) {
                box(c, new Scene.Area(1520, 111, 1836, 165), 25, 0xf0243b33);
                center(c, "手机黑屏触控已开启", 1678, 146, 23, WHITE, false);
            }
            String hint = switch (scene.back()) {
                case Scene.BACK_APP -> "再次返回，关闭当前应用";
                case Scene.BACK_WINDOW -> "再次返回，关闭当前窗口";
                case Scene.BACK_SESSION -> "再次返回，结束投屏";
                default -> !scene.notice().isEmpty() ? scene.notice()
                        : scene.restored() ? "已退出全屏，应用仍保留" : message;
            };
            if (hint != null) {
                box(c, new Scene.Area(598, 858, 1322, 927), 32, 0xf01b302a);
                center(c, hint, 960, 902, 26, WHITE, true);
            }
            if (scene.confirming()) {
                c.drawColor(0xaf090e0e);
                box(c, new Scene.Area(580, 361, 1340, 718), 29, 0xff203830);
                center(c, "结束本次投屏？", 960, 472, 45, WHITE, true);
                center(c, "结束后将断开与电视的连接。", 960, 533, 27, MUTED, false);
                pill(c, Scene.CONTINUE, "继续投屏", true);
                pill(c, Scene.END, "结束投屏", false);
            }
            if (scene.pointerVisible()) pointer(c, scene.x(), scene.y());
            c.restore();
        }

        private void drawResizeHint(Canvas c) {
            var window = scene.windowAt(scene.x(), scene.y());
            if (window == null || window.maximized()) return;
            var a = window.area();
            int hx = a.edgeX(scene.x()), hy = a.edgeY(scene.y());
            if (hx == 0 && hy == 0) return;
            int cx = hx < 0 ? a.left() : hx > 0 ? a.right() - 1 : scene.x();
            int cy = hy < 0 ? a.top() : hy > 0 ? a.bottom() - 1 : scene.y();
            p.setColor(0xff176b5b);
            c.drawCircle(cx, cy, 15, p);
            p.setColor(WHITE);
            p.setStrokeWidth(3);
            int dx = hx != 0 ? 8 : 0, dy = hy != 0 ? (hx * hy < 0 ? -8 : 8) : 0;
            c.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, p);
        }

        private void drawCards(Canvas c) {
            c.drawColor(DESKTOP);
            label(c, "已打开应用", 80, 98, 42, DESKTOP_INK, true);
            var back = Scene.CARD_BACK;
            if (back.contains(scene.x(), scene.y())) box(c, back, 18, 0x38326c58);
            center(c, "返回桌面", (back.left() + back.right()) / 2f, 91, 28, DESKTOP_INK, true);
            var cards = scene.cardWindows();
            if (cards.isEmpty()) {
                center(c, "暂无已打开应用", 960, 515, 45, DESKTOP_INK, true);
                center(c, "返回桌面打开应用后，可在这里切换。", 960, 576, 28, DESKTOP_INK, false);
                return;
            }
            for (int i = 0; i < cards.size(); i++) {
                var a = scene.overviewItem(i);
                var w = cards.get(i);
                boolean hover = a.contains(scene.x(), scene.y());
                box(c, a, 24, 0xff29463a);
                if (hover) outline(c, a, 24, 0xff65c4ae, 4);
                icon(c, w.slot(), a.left() + 54, a.top() + 59, 60);
                label(c, shorten(apps.get(w.slot()).label(), 11), a.left() + 104, a.top() + 69, 31, WHITE, true);
                var panel = new Scene.Area(a.left() + 20, a.top() + 123, a.right() - 20, a.bottom() - 100);
                var preview = cardPreviews.get(w.slot());
                box(c, panel, 12, 0xff3b5d4e);
                float midX = (panel.left() + panel.right()) * .5f, midY = (panel.top() + panel.bottom()) * .5f;
                if (preview != null) {
                    float scale = Math.min((panel.right() - panel.left()) / (float) preview.getWidth(),
                            (panel.bottom() - panel.top()) / (float) preview.getHeight());
                    float hw = preview.getWidth() * scale * .5f, hh = preview.getHeight() * scale * .5f;
                    p.setFilterBitmap(true);
                    p.setColor(0xffffffff);
                    imageBounds.set(midX - hw, midY - hh, midX + hw, midY + hh);
                    c.drawBitmap(preview, null, imageBounds, p);
                } else icon(c, w.slot(), midX, midY, 122);
                label(c, w.visible() ? "点击切换" : "最小化 · 点击恢复", a.left() + 23, a.bottom() - 37, 24, WHITE, false);
            }
        }

        private void drawWindowDepth(Canvas c) {
            c.save();
            Scene.Area focused = null;
            for (var w : scene.windows()) {
                if (!w.visible()) continue;
                var a = w.area();
                c.clipOutRect(a.left(), a.top(), a.right(), a.bottom());
                if (!w.maximized() && w.slot() == scene.focus()) focused = a;
            }
            if (focused != null) {
                p.setColor(0x18172b25);
                c.drawRoundRect(focused.left() - 7, focused.top(), focused.right() + 7, focused.bottom() + 12, 13, 13, p);
                p.setColor(0x24172b25);
                c.drawRoundRect(focused.left() - 3, focused.top(), focused.right() + 3, focused.bottom() + 6, 10, 10, p);
            }
            c.restore();
        }

        private void drawWindowMenus(Canvas c) {
            if (scene.confirming()) return;
            for (var w : scene.windows()) {
                if (!w.visible() || w.maximized()) continue;
                var a = w.menuButton();
                int x = (a.left() + a.right()) / 2, y = (a.top() + a.bottom()) / 2;
                if (scene.windowAt(x, y) != w) continue;
                boolean hover = scene.pointerVisible() && a.contains(scene.x(), scene.y());
                box(c, a, 15, hover || w.slot() == scene.menuSlot() ? 0xff176b5b : 0xff243b33);
                p.setColor(WHITE);
                for (int ix = -1; ix <= 1; ix++) c.drawCircle(x + ix * 11, y, 3, p);
            }
            var window = scene.menuWindow();
            if (window != null) {
                String[] labels = {"全屏", "最小化", "关闭"};
                for (int i = 0; i < labels.length; i++) {
                    var a = window.menuItem(i);
                    boolean hover = scene.pointerVisible() && a.contains(scene.x(), scene.y());
                    box(c, a, 6, hover ? 0xff176b5b : 0xff243b33);
                    center(c, labels[i], (a.left() + a.right()) / 2f, a.top() + 33, 27, WHITE, true);
                }
            }
        }

        private void drawAdjustment(Canvas c, Scene.Area a) {
            outline(c, a, 12, 0xff176b5b, 3);
            p.setColor(0xff176b5b);
            for (int xx : new int[]{a.left(), a.right()}) {
                for (int yy : new int[]{a.top(), a.bottom()}) c.drawCircle(xx, yy, 7, p);
            }
        }

        private void icon(Canvas c, int slot, float x, float y, int size) {
            if (apps == null || slot >= apps.size()) return;
            var icon = apps.get(slot).icon();
            float half = size / 2f;
            if (icon != null) {
                p.setFilterBitmap(true);
                p.setColor(0xffffffff);
                imageBounds.set(x - half, y - half, x + half, y + half);
                c.drawBitmap(icon, null, imageBounds, p);
                return;
            }
            int[] tones = {0xff368e79, 0xff417781, 0xff547d6c, 0xff826c52, 0xff486f87, 0xff657687};
            p.setColor(tones[slot % tones.length]);
            c.drawRoundRect(x - half, y - half, x + half, y + half, size / 5f, size / 5f, p);
            String name = apps.get(slot).label();
            center(c, new String(Character.toChars(name.codePointAt(0))), x, y + size * .16f, size * .53f, WHITE, true);
        }

        private String shorten(String s, int max) { return s.length() > max ? s.substring(0, max - 1) + "…" : s; }
        private void pill(Canvas c, Scene.Area a, String name, boolean primary) {
            boolean hover = a.contains(scene.x(), scene.y());
            box(c, a, 18, primary ? 0xff176b5b : 0xff304b41);
            if (hover) outline(c, a, 18, MINT, 4);
            center(c, name, (a.left() + a.right()) / 2f, (a.top() + a.bottom()) / 2f + 9, 27, WHITE, true);
        }
        private void box(Canvas c, Scene.Area a, int radius, int color) {
            p.setColor(color);
            c.drawRoundRect(a.left(), a.top(), a.right(), a.bottom(), radius, radius, p);
        }
        private void outline(Canvas c, Scene.Area a, int radius, int color, int width) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(width);
            box(c, a, radius, color);
            p.setStyle(Paint.Style.FILL);
        }
        private void center(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
            p.setTextAlign(Paint.Align.CENTER);
            label(c, s, x, y, size, color, bold);
            p.setTextAlign(Paint.Align.LEFT);
        }
        private void label(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
            p.setColor(color); p.setTextSize(size); p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            c.drawText(s, x, y, p);
        }
        private void pointer(Canvas c, int x, int y) {
            var shape = new Path();
            shape.moveTo(x, y); shape.lineTo(x + 18, y + 34); shape.lineTo(x + 22, y + 22);
            shape.lineTo(x + 35, y + 17); shape.close();
            p.setColor(0xff07100e); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(5);
            c.drawPath(shape, p);
            p.setStyle(Paint.Style.FILL); p.setColor(WHITE);
            c.drawPath(shape, p);
        }
    }
}
