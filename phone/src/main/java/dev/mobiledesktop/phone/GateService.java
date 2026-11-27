package dev.mobiledesktop.phone;

import android.content.Context;
import android.graphics.Rect;
import android.media.MediaMetadata;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;
import android.view.Surface;

import dev.mobiledesktop.link.Scene;
import dev.mobiledesktop.link.Wire;

import java.io.IOException;
import java.util.List;

/** Shizuku UserService; remote selection is limited to the paired session's approved catalog. */
public final class GateService extends IGateService.Stub {
    private final Context context;
    private IBinder owner;
    private final IBinder.DeathRecipient death = this::ownerDied;
    private GateStream stream;
    private volatile GateTasks tasks;
    private final CastDeviceControls deviceControls = new CastDeviceControls();
    private final Handler inputTail = new Handler(Looper.getMainLooper());
    private TvSender tv;
    private Surface output;
    private AppPolicy.Config policy;
    private List<AppCatalog.Target> catalog = List.of();
    private boolean checksStarted;
    private boolean cleanupBlocked;
    private MediaSessionManager mediaSessions;
    private int touchSlot = -1, dragX, dragY, zoomX, zoomY, zoomBase, zoomLimit, zoomRadius;
    private Scene.Area scrolling;
    private float scrollX, scrollY;
    private int episodeEndY = -1, touchSequence;
    private WindowAdjustment adjustment;
    private String checks = "";
    private boolean fullMode, screenOff, confirming, ending, overview;
    private int x, y, page, back, backSlot, menuSlot = -1, transferSlot = -1;
    private long returnUntil, restoredUntil, pointerUntil, noticeUntil, layoutFrame = Wire.NO_FRAME;
    private String notice = "";
    private volatile Scene scene = Scene.EMPTY;
    private String terminalGeneration, terminal;
    private final java.util.concurrent.ScheduledExecutorService watchdog =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private java.util.concurrent.ScheduledFuture<?> monitoring;

    public GateService(Context context) { this.context = context; }

    private void requireApp() {
        if (Binder.getCallingUid() != context.getApplicationInfo().uid) {
            throw new SecurityException("UNAUTHORIZED_CALLER");
        }
    }

    @Override public synchronized void attach(IBinder client) throws RemoteException {
        requireApp();
        if (owner == client) return;
        if (owner != null) throw new IllegalStateException("SESSION_OWNER_ALREADY_ATTACHED");
        client.linkToDeath(death, 0);
        owner = client;
    }

    private synchronized void ownerDied() {
        cleanup();
        owner = null;
    }

    private static Bundle reply(boolean ok, String text) {
        Bundle b = new Bundle();
        b.putBoolean("ok", ok);
        b.putString("text", text);
        return b;
    }

    @Override public synchronized Bundle start(Surface view, boolean decorations, String tvHost, String tvPair,
                                               String appPolicy, boolean audio, boolean fullscreen) {
        requireApp();
        if (stream != null || cleanupBlocked) {
            if (view != null) view.release();
            return reply(false, cleanupBlocked ? "CLEANUP_INCOMPLETE：请检查上一会话的诊断结果。" : "SESSION_ALREADY_ACTIVE");
        }
        output = view;
        try {
            if (owner == null || !owner.isBinderAlive()) throw new IOException("SESSION_OWNER_LOST");
            if (Process.myUid() != 2000 || !Process.myUserHandle()
                    .equals(UserHandle.getUserHandleForUid(context.getApplicationInfo().uid))) {
                throw new IOException("SHELL_UID_AND_OWNER_PROFILE_REQUIRED");
            }
            if (Build.VERSION.SDK_INT < 34 || Build.VERSION.SDK_INT > 36) {
                throw new IOException("UNSUPPORTED_API: " + Build.VERSION.SDK_INT + "（验证范围 Android 14–16）");
            }
            if (appPolicy != null) {
                if (tvHost == null || tvPair == null) throw new IOException("TV_PAIRING_REQUIRED");
                policy = PolicyStore.decode(appPolicy);
                catalog = AppCatalog.targets(context.getPackageManager(), null).stream()
                        .filter(target -> AppPolicy.allows(policy, target.app())).toList();
                if (catalog.size() > Wire.MAX_APPS) throw new IOException("APP_CATALOG_TOO_LARGE");
            }
            if (output == null ? policy == null : !output.isValid()) throw new IOException("PREVIEW_SURFACE_UNAVAILABLE");
            fullMode = fullscreen && policy != null;
            x = Wire.WIDTH / 2; y = Wire.HEIGHT / 2;
            page = 0; restoredUntil = noticeUntil = 0;
            layoutFrame = Wire.NO_FRAME;
            menuSlot = transferSlot = -1;
            touchPointer();
            clearReturn();
            scene = new Scene(fullMode, -1, List.of(), x, y, 0, 0, false, false, false, null, false, true,
                    layoutFrame, menuSlot, "");
            terminalGeneration = terminal = null;
            if (tvHost != null || tvPair != null) {
                try { tv = new TvSender(new Wire.Pair(tvHost, tvPair), policy != null && audio); }
                catch (java.net.SocketTimeoutException e) { throw new IOException("TV_CONNECT_TIMEOUT", e); }
                catch (Exception e) {
                    // Don't include input fields or pairing material in diagnostics.
                    throw new IOException("TV_CONNECT_FAILED", e);
                }
                var apps = policy == null ? null : catalog.stream()
                        .map(target -> AppCatalog.forTv(context.getPackageManager(), target)).toList();
                tv.scene(scene);
                tv.start(this::tapTv, apps, this::mediaTv, this::desktopTv);
            }
            stream = new GateStream();
            stream.start(context, output, decorations, tv);
            tasks = new GateTasks(stream, deviceControls);
            if (policy != null) tasks.preferLandscape();
            if (policy != null) refreshScene();
            if (tv != null) monitoring = watchdog.scheduleWithFixedDelay(() -> {
                var current = tasks;
                try { if (current != null && !scene.windows().isEmpty()) current.sampleInputBounds(); }
                catch (Exception e) { Log.d("MobileDesktop", "CAST_INPUT_BOUNDS " + describe(e)); }
                monitor();
            }, 200, 320,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            checksStarted = false;
            checks = "显示归属已回读：id=" + stream.displayId + " 1920×1080/240，装饰=" + decorations;
            Bundle result = reply(true, checks + tvStatus());
            result.putString("generation", stream.generation);
            return result;
        } catch (Exception | LinkageError error) {
            return reply(false, describe(error) + cleanup());
        }
    }

    private void requireSession(String generation) throws Exception {
        if (stream == null || !stream.generation.equals(generation)) throw new IOException("STALE_GENERATION");
        stream.verifyDisplay();
    }

    @Override public synchronized Bundle runChecks(String generation) {
        requireApp();
        try {
            requireSession(generation);
            if (policy != null || checksStarted) return reply(false, "窗口探测只能在新建的验证会话中运行。");
            checksStarted = true;
            var a = tasks.launch(context, GateTasks.PACKAGES[0]);
            var b = tasks.launch(context, GateTasks.PACKAGES[1]);
            var left = new Rect(70, 80, 930, 800);
            var right = new Rect(990, 100, 1850, 800);
            tasks.bounds(a, left);
            tasks.bounds(b, right);
            tasks.requireVisible(a, b);
            var movedAndResized = tasks.bounds(a, new Rect(100, 110, 900, 770));
            tasks.bounds(a, left);
            checks += "\n✓ 系统报告两个自由窗口可见，已收到创建事件。移动和缩放回读：" + movedAndResized.bounds().toShortString();
            tasks.focus(a);
            tasks.focus(b);
            tasks.focus(a);
            checks += "\n✓ 两个窗口均确认获得焦点";
            verifyFullscreenCycle(a, b, left);
            tasks.requireVisible(a, b);
            checks += "\n✓ 全屏与恢复已回读，同一任务恢复原边界，另一个任务仍在";
            tasks.hidden(a, true);
            tasks.focus(b);
            tasks.hidden(a, false);
            tasks.focus(a);
            tasks.requireVisible(a, b);
            checks += "\n✓ 隐藏与恢复同一任务，未移出虚拟显示";
            if (GateTasks.HYPEROS_HOUJI || (tv != null && tv.active())) {
                long settled = stream.awaitSettledPreview();
                if (tv != null) tv.enable(settled);
            }
            return reply(true, state() + "\n系统回读完成。仍需确认画面中有两个窗口，且点按时各自计数正确。");
        } catch (Exception e) {
            checks += "\n阻塞：" + describe(e);
            return reply(false, checks);
        }
    }

    private void verifyFullscreenCycle(GateTasks.Task a, GateTasks.Task b, Rect original) throws Exception {
        // HyperOS freeform windows can stay above a fullscreen task. Preserve B while testing A alone.
        try {
            if (GateTasks.HYPEROS_HOUJI) tasks.hidden(b, true);
            var full = tasks.mode(a, GateTasks.FULLSCREEN, new Rect());
            if (!full.bounds().equals(new Rect(0, 0, GateStream.WIDTH, GateStream.HEIGHT))) {
                throw new IOException("FULLSCREEN_BOUNDS_NOT_CONFIRMED: " + full.evidence());
            }
            tasks.mode(a, GateTasks.FREEFORM, original);
        } catch (Exception error) {
            if (GateTasks.HYPEROS_HOUJI) {
                try { tasks.hidden(b, false); }
                catch (Exception recovery) { error.addSuppressed(recovery); }
            }
            throw error;
        }
        if (GateTasks.HYPEROS_HOUJI) tasks.hidden(b, false);
    }

    private String state() throws Exception {
        return checks + "\n" + (stream.preview.hasOutput() ? "已提交解码帧至本地预览" : "等待解码帧")
                + tvStatus() + "\n" + tasks.snapshot();
    }

    private String tvStatus() { return tv == null ? "" : "\n" + tv.status(); }

    @Override public synchronized Bundle snapshot(String generation) {
        requireApp();
        try {
            requireSession(generation);
            return reply(true, state());
        } catch (Exception e) {
            return reply(false, describe(e));
        }
    }

    @Override public synchronized Bundle sessionState(String generation) {
        requireApp();
        if (stream == null || !stream.generation.equals(generation)) {
            var answer = reply(false, generation.equals(terminalGeneration) ? terminal : "连接已断开");
            answer.putBoolean("ended", "ended".equals(answer.getString("text")));
            return answer;
        }
        var answer = reply(true, "");
        answer.putBoolean("cards", overview && !scene.windows().isEmpty());
        answer.putBoolean("restored", scene.restored());
        answer.putBoolean("screenOff", screenOff);
        answer.putBoolean("confirming", confirming);
        answer.putInt("back", back);
        return answer;
    }

    private synchronized void monitor() {
        if (stream == null) return;
        try {
            if (tv != null) tv.checkVideoWrite();
            if (tv != null && tv.active()) {
                if (!ending) {
                    requireSession(stream.generation);
                    if (policy != null) refreshScene();
                }
                return;
            }
        } catch (Exception | LinkageError e) {
            Log.w("MobileDesktop", "CAST_INTERRUPTED " + describe(e));
        }
        terminalGeneration = stream.generation;
        terminal = ending ? "ended" : "连接已断开";
        String errors = cleanup();
        if (errors.isEmpty()) Log.i("MobileDesktop", "CAST_RELEASED " + terminal);
        else Log.w("MobileDesktop", errors.strip());
    }

    @Override public synchronized Bundle tap(String generation, int x, int y) {
        requireApp();
        try {
            requireSession(generation);
            sendTap(x, y);
            return reply(true, state());
        } catch (Exception e) {
            return reply(false, describe(e));
        }
    }

    private synchronized boolean tapTv(TvSender sender, int x, int y) {
        if (tv != sender || !sender.active() || owner == null || !owner.isBinderAlive() || stream == null) return false;
        try {
            requireSession(stream.generation);
            cancelPointer();
            sendTap(x, y);
            return true;
        } catch (Exception e) { return false; }
    }

    private synchronized String launchTv(TvSender sender, int index) {
        if (tv != sender || !sender.active() || owner == null || !owner.isBinderAlive() || stream == null
                || policy == null || index < 0 || index >= catalog.size()) return "会话已结束";
        try {
            if (confirming || ending) return "请先完成当前操作";
            requireSession(stream.generation);
            var requested = catalog.get(index);
            var current = AppCatalog.targets(context.getPackageManager(), requested.app().pkg()).stream()
                    .findFirst().orElse(null);
            if (current == null || !AppPolicy.allows(policy, current.app())
                    || !current.app().identity().equals(requested.app().identity())
                    || !current.component().equals(requested.component())) return "应用已变更，请重新连接";
            cancelPointer();
            long previousFrame = stream.preview.outputPts();
            boolean transfer = transferSlot == index && SystemClock.elapsedRealtime() < noticeUntil;
            transferSlot = menuSlot = -1;
            noticeUntil = 0;
            clearReturn();
            var window = tasks.launchApp(index, current.component(), fullMode, transfer,
                    context.getPackageManager().getActivityInfo(current.component(), 0).launchMode);
            refreshLayout(previousFrame);
            Log.i("MobileDesktop", "APP_OPENED " + window.evidence());
            return null;
        } catch (Exception e) {
            refreshDesktopAfterFailure();
            String why = describe(e);
            Log.w("MobileDesktop", "APP_LAUNCH_REJECTED " + why);
            String text = "无法在电视上打开该应用";
            if (why.startsWith("BACKGROUND_TASK_TRANSFER")) {
                transferSlot = index;
                text = "再次点击该应用，将手机的后台窗口移到电视";
            } else if (why.startsWith("MAIN_TASK_CONFLICT")) {
                text = "此应用在手机前台，请先回到触摸板";
            } else if (why.startsWith("APP_NOT_ON_OWNED_DISPLAY") || why.startsWith("TASK_TRANSFER_UNSUPPORTED")) {
                text = "该应用无法单独打开或移到电视，请先在手机关闭其窗口";
            }
            notice = text;
            noticeUntil = SystemClock.elapsedRealtime() + (transferSlot == index ? 5500 : 3000);
            publishScene();
            return text;
        }
    }

    private void sendTap(int x, int y) throws Exception {
        if (tasks.targetAt(x, y) == null) throw new IOException("OUTSIDE_OWNED_WINDOW");
        stream.tap(x, y);
    }

    private boolean appPeer(TvSender sender) {
        return tv == sender && sender != null && sender.active() && owner != null && owner.isBinderAlive()
                && stream != null && policy != null;
    }

    private synchronized String desktopTv(TvSender sender, int action, int argument) {
        if (!appPeer(sender)) return "会话已结束";
        try {
            if (action == Wire.MOVE || action == Wire.CLICK || action == Wire.RETURN) command(action, argument);
            else return "不支持该遥控操作";
            return null;
        } catch (Exception e) {
            Log.w("MobileDesktop", "DESKTOP_REJECTED " + describe(e));
            return action == Wire.CLICK && e instanceof IOException ? e.getMessage() : "当前窗口不支持该操作";
        }
    }

    @Override public synchronized Bundle desktop(String generation, int command, int argument) {
        requireApp();
        try {
            requireSession(generation);
            if (!appPeer(tv)) throw new IOException("DESKTOP_NOT_AVAILABLE");
            if (command == Wire.MOVE || command == Wire.CLICK) {
                throw new IOException("TV_REMOTE_COMMAND_REQUIRED");
            }
            command(command, argument);
            return reply(true, "");
        } catch (Exception e) {
            Log.w("MobileDesktop", "PHONE_COMMAND_REJECTED " + command + " " + describe(e));
            return reply(false, describe(e));
        }
    }

    private void command(int operation, int argument) throws Exception {
        if (ending) return;
        if (operation == Wire.MOVE) {
            move((short) (argument >>> 16), (short) argument);
            return;
        }
        if (operation == Wire.CLICK) {
            touchPointer();
            publishScene();
            click();
            return;
        }
        if (operation == Wire.PHONE_FOREGROUND) {
            deviceControls.protectPad(argument == 1);
            return;
        }
        cancelPointer();
        if (operation == Wire.RETURN && menuSlot >= 0) {
            menuSlot = -1;
            publishScene();
            return;
        }
        menuSlot = -1;
        switch (operation) {
            case Wire.RETURN -> handleReturn();
            case Wire.ASK_END -> { clearReturn(); overview = false; confirming = true; publishScene(); }
            case Wire.CANCEL_END -> { confirming = false; publishScene(); }
            case Wire.END_SESSION -> { if (confirming) endSession(); }
            case Wire.SLEEP -> {
                if (confirming || screenOff) return;
                if (!context.getSystemService(PowerManager.class).isInteractive()) throw new IOException("请先唤醒手机");
                screenOff = true;
                publishScene();
            }
            case Wire.WAKE -> wake();
            case Wire.WINDOW_CARDS -> {
                if (!confirming && !fullMode) {
                    refreshScene();
                    var expanded = scene.windows().stream().filter(Scene.Window::maximized).findFirst();
                    if (expanded.isPresent()) {
                        changeDesktop(Wire.RESTORE_WINDOW, expanded.get().slot());
                        restoredUntil = SystemClock.elapsedRealtime() + 2200;
                    } else {
                        clearReturn();
                        restoredUntil = 0;
                        overview = true;
                    }
                    publishScene();
                }
            }
            case Wire.EXPAND_WINDOW -> {
                if (!confirming && !fullMode && !overview) {
                    refreshScene();
                    int slot = scene.focus();
                    if (slot >= 0 && scene.windows().stream()
                            .noneMatch(w -> w.slot() == slot && w.maximized())) changeDesktop(operation, slot);
                }
            }
            case Wire.CYCLE_WINDOW -> {
                if (!confirming && !fullMode && !scene.windows().isEmpty()) {
                    overview = false;
                    changeDesktop(operation, argument);
                }
            }
            default -> { }
        }
    }

    private void wake() {
        if (!screenOff) return;
        screenOff = false;
        publishScene();
    }

    private void endSession() {
        clearReturn();
        confirming = false;
        ending = true;
        tv.finish();
    }

    private void clearReturn() { back = 0; returnUntil = 0; backSlot = -1; }

    private void handleReturn() throws Exception {
        if (confirming) { confirming = false; publishScene(); return; }
        if (overview) { overview = false; publishScene(); return; }
        refreshScene();
        int slot = scene.focus();
        int target = slot < 0 ? Scene.BACK_SESSION : fullMode ? Scene.BACK_APP : Scene.BACK_WINDOW;
        long now = SystemClock.elapsedRealtime();
        if (back == target && backSlot == slot && now <= returnUntil) {
            clearReturn();
            if (slot < 0) endSession(); else changeDesktop(Wire.CLOSE_WINDOW, slot);
        } else {
            back = target;
            backSlot = slot;
            returnUntil = now + 2000;
            publishScene();
        }
    }

    private void changeDesktop(int command, int argument) throws Exception {
        requireSession(stream.generation);
        cancelPointer();
        menuSlot = -1;
        restoredUntil = 0;
        clearReturn();
        long previous = stream.preview.outputPts();
        try {
            tasks.desktop(command, argument);
            refreshLayout(previous);
            Log.i("MobileDesktop", "DESKTOP_APPLIED " + command + " " + tasks.snapshot());
        } catch (Exception e) {
            refreshDesktopAfterFailure();
            throw e;
        }
    }

    private void refreshLayout(long previous) throws Exception {
        // An explicit window operation changed the native composition (including HyperOS surface scale).
        tasks.readInputBounds();
        refreshScene(previous);
    }

    private void refreshDesktopAfterFailure() {
        try {
            refreshScene();
        } catch (Exception ignored) {}
    }

    private void refreshScene() throws Exception { refreshScene(Wire.NO_FRAME); }

    private void refreshScene(long previous) throws Exception {
        var desktop = tasks.readDesktop(fullMode);
        var windows = desktop.windows();
        int focus = windows.stream().anyMatch(w -> w.visible() && w.slot() == desktop.active()) ? desktop.active() : -1;
        if (focus != scene.focus() || !desktop.slots().containsAll(scene.windows().stream().map(Scene.Window::slot).toList())
                || desktop.slots().size() != scene.windows().size()) clearReturn();
        if (windows.stream().anyMatch(Scene.Window::maximized)) overview = false;
        if (touchSlot >= 0 && windows.stream().noneMatch(w -> w.slot() == touchSlot && w.visible())) cancelPointer();
        if (!windows.equals(scene.windows())) {
            layoutFrame = windows.stream().anyMatch(Scene.Window::visible)
                    ? Math.max(stream.preview.outputPts(), previous + 1) : Wire.NO_FRAME;
            tv.enable(layoutFrame);
        }
        if (menuSlot != -1 && windows.stream().noneMatch(w -> w.slot() == menuSlot && w.visible() && !w.maximized())) {
            menuSlot = -1;
        }
        scene = new Scene(fullMode, focus, windows, x, y, page, back, screenOff, confirming, overview, null, false, false,
                layoutFrame, menuSlot, "");
        publishScene();
    }

    private void publishScene() {
        long now = SystemClock.elapsedRealtime();
        if (back != 0 && now > returnUntil) clearReturn();
        scene = new Scene(fullMode, scene.focus(), scene.windows(), x, y, page, back, screenOff, confirming, overview,
                adjustment == null ? null : adjustment.preview(x, y), now < restoredUntil,
                now < pointerUntil || adjustment != null || confirming, layoutFrame, menuSlot,
                now < noticeUntil ? notice : "");
        tv.scene(scene);
    }

    private void move(int dx, int dy) {
        touchPointer();
        x = Math.max(0, Math.min(Wire.WIDTH - 1, x + dx));
        y = Math.max(0, Math.min(Wire.HEIGHT - 1, y + dy));
        publishScene();
    }

    private void touchPointer() { pointerUntil = SystemClock.elapsedRealtime() + 3000; }

    private void click() throws Exception {
        cancelPointer();
        if (confirming) {
            if (Scene.CONTINUE.contains(x, y)) { confirming = false; publishScene(); }
            else if (Scene.END.contains(x, y)) endSession();
            return;
        }
        if (overview) {
            if (Scene.CARD_BACK.contains(x, y)) {
                overview = false;
                publishScene();
                return;
            }
            var cards = scene.cardWindows();
            for (int i = 0; i < cards.size(); i++) {
                if (scene.overviewItem(i).contains(x, y)) {
                    overview = false;
                    int slot = cards.get(i).slot();
                    if (scene.focus() != slot) changeDesktop(Wire.ACTIVATE_WINDOW, slot);
                    else publishScene();
                    return;
                }
            }
            return;
        }
        var menu = scene.menuWindow();
        if (menu != null) {
            menuSlot = -1;
            for (int i = 0; i < 3; i++) {
                if (!menu.menuItem(i).contains(x, y)) continue;
                changeDesktop(i == 0 ? Wire.EXPAND_WINDOW : i == 1 ? Wire.MINIMIZE_WINDOW : Wire.CLOSE_WINDOW,
                        menu.slot());
                return;
            }
            publishScene();
            return;
        }
        var window = scene.windowAt(x, y);
        if (window != null) {
            if (!fullMode && !window.maximized() && window.menuButton().contains(x, y)) {
                menuSlot = window.slot();
                clearReturn();
                publishScene();
            } else if (!tv.pictureReady() || !tasks.targets(window.slot(), x, y)) {
                return;
            } else if (scene.focus() != window.slot()) {
                // Raising an exposed window is the entire first click. Do not click old pixels while it is moving.
                changeDesktop(Wire.ACTIVATE_WINDOW, window.slot());
            } else {
                tv.sampleInput(stream.preview.outputPts());
                stream.tap(x, y);
            }
            return;
        }
        if (Scene.PREVIOUS.contains(x, y) && page > 0) { page--; publishScene(); return; }
        if (Scene.NEXT.contains(x, y) && (page + 1) * Scene.PAGE_SIZE < catalog.size()) { page++; publishScene(); return; }
        for (int i = 0; i < Scene.PAGE_SIZE && page * Scene.PAGE_SIZE + i < catalog.size(); i++) {
            if (Scene.tile(i).contains(x, y)) {
                String error = launchTv(tv, page * Scene.PAGE_SIZE + i);
                if (error != null) throw new IOException(error);
                return;
            }
        }
        if (scene.focus() != -1) {
            tasks.clearFocus();
            clearReturn();
            refreshScene();
        }
    }

    private boolean focusForInput(Scene.Window window) throws Exception {
        if (!tv.pictureReady() || !tasks.targets(window.slot(), x, y)) return false;
        if (scene.focus() != window.slot()) {
            changeDesktop(Wire.ACTIVATE_WINDOW, window.slot());
            return false;
        }
        return true;
    }

    @Override public synchronized void pad(String generation, int action, int dx, int dy) {
        requireApp();
        try {
            if (!appPeer(tv) || ending || !stream.generation.equals(generation)) return;
            if (Math.abs((long) dx) > Wire.WIDTH * 2 || Math.abs((long) dy) > Wire.HEIGHT * 2) return;
            if (action == Wire.PAD_MOVE) { move(dx, dy); return; }
            touchPointer();
            if (!scene.pointerVisible()) publishScene();
            if (action == Wire.PAD_TAP) {
                requireSession(generation);
                click();
                return;
            }
            if (action == Wire.PAD_SCROLL_END && episodeEndY >= 0 && scrolling != null) {
                finishEpisodeSwipe();
                return;
            }
            if (action == Wire.PAD_CANCEL || action == Wire.PAD_ZOOM_END || action == Wire.PAD_SCROLL_END) {
                cancelPointer();
                return;
            }
            if (action == Wire.PAD_UP) {
                var drag = adjustment;
                var changed = drag != null ? drag.preview(x, y) : null;
                cancelPointer();
                if (changed != null && !changed.equals(drag.area())) {
                    long previous = stream.preview.outputPts();
                    tasks.adjust(drag.slot(), drag.area(), changed);
                    refreshLayout(previous);
                }
                return;
            }
            if (action == Wire.PAD_DRAG) {
                move(dx, dy);
                if (touchSlot >= 0 && zoomRadius == 0 && scrolling == null) {
                    stream.touch(2, x, y);
                    dragX = x; dragY = y;
                }
                return;
            }
            if (action == Wire.PAD_SCROLL) {
                if (scrolling != null) {
                    int width = scrolling.right() - scrolling.left(), height = scrolling.bottom() - scrolling.top();
                    int inset = height / 12;
                    // Scale to the app surface so a small window doesn't hit its edge mid-swipe.
                    scrollX = Math.max(scrolling.left() + 1, Math.min(scrolling.right() - 2,
                            scrollX + dx * width / (float) Wire.WIDTH));
                    scrollY = Math.max(scrolling.top() + inset, Math.min(scrolling.bottom() - 1 - inset,
                            scrollY + dy * height / (float) Wire.WIDTH));
                    int nx = Math.round(scrollX), ny = Math.round(scrollY);
                    if (nx != dragX || ny != dragY) {
                        stream.touch(2, nx, ny);
                        dragX = nx; dragY = ny;
                    }
                }
                return;
            }
            if (action == Wire.PAD_ZOOM) {
                if (zoomRadius > 0) {
                    // Keep the virtual fingers far enough apart for Android's ScaleGestureDetector.
                    int radius = Math.max(zoomBase * 2 / 3, Math.min(zoomLimit, zoomBase * dx / Wire.ZOOM_UNIT));
                    if (radius != zoomRadius) {
                        stream.zoom(2, zoomX, zoomY, radius);
                        zoomRadius = radius;
                    }
                }
                return;
            }
            if (confirming || overview || menuSlot >= 0) return;
            requireSession(generation);
            cancelPointer();
            var window = scene.windowAt(x, y);
            if (window == null || !focusForInput(window)) return;
            switch (action) {
                case Wire.PAD_DOWN -> {
                    if (!fullMode && !window.maximized()) {
                        adjustment = WindowAdjustment.at(window, x, y);
                        if (adjustment != null) { publishScene(); return; }
                    }
                    stream.touch(0, x, y);
                    touchSlot = window.slot();
                    dragX = x;
                    dragY = y;
                }
                case Wire.PAD_CONTEXT -> stream.contextClick(x, y);
                case Wire.PAD_SCROLL_START -> {
                    var a = tasks.contentArea(window);
                    int w = a.right() - a.left(), h = a.bottom() - a.top();
                    if (w < 20 || h < 20) return;
                    dragX = dx == 0 ? Math.max(a.left() + w / 6, Math.min(a.right() - 1 - w / 6, x))
                            : a.left() + w * (dx > 0 ? 1 : 4) / 5;
                    dragY = dy == 0 ? Math.max(a.top() + h / 12, Math.min(a.bottom() - 1 - h / 12, y))
                            // Start each vertical gesture in the feed, above the playback scrubber and below top tabs.
                            : a.top() + h * (dy > 0 ? 35 : 62) / 100;
                    if (dy != 0 && tasks.episodeSwipe(window.slot())) {
                        // Keep the path in the player, inside the two edges and away from the central play button.
                        dragX = a.left() + w * 5 / 8;
                        dragY = a.top() + h * (dy > 0 ? 23 : 75) / 100;
                        episodeEndY = a.top() + h * (dy > 0 ? 87 : 12) / 100;
                    }
                    scrollX = dragX;
                    scrollY = dragY;
                    stream.touch(0, dragX, dragY);
                    touchSlot = window.slot();
                    scrolling = a;
                }
                case Wire.PAD_ZOOM_START -> {
                    var a = window.area();
                    int margin = Math.min(dx < 0 ? 230 : 145, (a.right() - a.left() - 1) / 3);
                    if (margin < 16) return;
                    zoomX = Math.max(a.left() + margin, Math.min(a.right() - 1 - margin, x));
                    zoomY = y;
                    zoomLimit = Math.min(zoomX - a.left(), a.right() - 1 - zoomX);
                    zoomBase = dx < 0 ? Math.min(220, zoomLimit) : Math.min(85, zoomLimit * 2 / 3);
                    stream.zoom(0, zoomX, zoomY, zoomBase);
                    touchSlot = window.slot();
                    zoomRadius = zoomBase;
                }
                default -> {}
            }
        } catch (Exception e) {
            try { cancelPointer(); } catch (IOException ignored) {}
            Log.w("MobileDesktop", "POINTER_ACTION_FAILED " + describe(e));
        }
    }

    private void finishEpisodeSwipe() throws IOException {
        int end = episodeEndY, from = dragY;
        boolean reached = end < scrolling.top() + (scrolling.bottom() - scrolling.top()) / 2
                ? from <= end : from >= end;
        if (reached) { cancelPointer(); return; }
        int sequence = ++touchSequence;
        episodeEndY = -1;
        for (int step = 1; step <= 4; step++) {
            final int mark = step;
            inputTail.postDelayed(() -> {
                synchronized (GateService.this) {
                    if (sequence != touchSequence || touchSlot == -1 || scrolling == null) return;
                    try {
                        dragY = from + (end - from) * mark / 4;
                        stream.touch(2, dragX, dragY);
                        if (mark == 4) cancelPointer();
                    } catch (IOException e) {
                        try { cancelPointer(); } catch (IOException ignored) {}
                    }
                }
            }, step * 20L);
        }
    }

    private void cancelPointer() throws IOException {
        touchSequence++;
        episodeEndY = -1;
        if (adjustment != null) {
            adjustment = null;
            publishScene();
        }
        if (touchSlot == -1) return;
        touchSlot = -1;
        scrolling = null;
        int radius = zoomRadius;
        zoomRadius = 0;
        if (radius > 0) stream.zoom(1, zoomX, zoomY, radius);
        else stream.touch(1, dragX, dragY);
    }

    private synchronized boolean mediaTv(TvSender sender, int action) {
        if (!appPeer(sender) || confirming || ending || overview) return false;
        try {
            requireSession(stream.generation);
            String pkg = tasks.focusedPlayer();
            var matches = mediaSessions().getActiveSessions(null).stream()
                    .filter(controller -> pkg.equals(controller.getPackageName())).toList();
            if (matches.size() != 1) return false;
            var controller = matches.get(0);
            var state = controller.getPlaybackState();
            if (state == null) return false;
            var transport = controller.getTransportControls();
            if (action == Wire.PLAY_PAUSE) {
                action = state.getState() == PlaybackState.STATE_PLAYING ? Wire.PAUSE : Wire.PLAY;
            }
            long supported = state.getActions();
            switch (action) {
                case Wire.PLAY -> {
                    if ((supported & (PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_PAUSE)) == 0) return false;
                    transport.play();
                }
                case Wire.PAUSE -> {
                    if ((supported & (PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE)) == 0) return false;
                    transport.pause();
                }
                case Wire.BACK_10, Wire.FORWARD_10 -> {
                    var metadata = controller.getMetadata();
                    if ((supported & PlaybackState.ACTION_SEEK_TO) == 0 || state.getPosition() < 0 || metadata == null) return false;
                    long duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    if (duration <= 0) return false;
                    long position = state.getPosition();
                    if (state.getState() == PlaybackState.STATE_PLAYING) {
                        position += (long) (state.getPlaybackSpeed() *
                                Math.max(0, SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime()));
                    }
                    transport.seekTo(Math.min(duration, Math.max(0, position + (action == Wire.BACK_10 ? -10_000 : 10_000))));
                }
                default -> { return false; }
            }
            return true;
        } catch (Exception e) {
            Log.w("MobileDesktop", "MEDIA_CONTROL_UNAVAILABLE", e);
            return false;
        }
    }

    private MediaSessionManager mediaSessions() throws Exception {
        if (mediaSessions != null) return mediaSessions;
        // Shizuku's app_process does not run the zygote media initializer on this Android release.
        if (Build.VERSION.SDK_INT >= 36) {
            Class<?> platform = Class.forName("android.media.MediaFrameworkPlatformInitializer");
            if (platform.getMethod("getMediaServiceManager").invoke(null) == null) {
                Class<?> manager = Class.forName("android.media.MediaServiceManager");
                platform.getMethod("setMediaServiceManager", manager)
                        .invoke(null, manager.getConstructor().newInstance());
            }
        }
        var shell = context.createPackageContext("com.android.shell", 0);
        mediaSessions = shell.getSystemService(MediaSessionManager.class);
        return mediaSessions;
    }

    @Override public synchronized Bundle stop(String generation) {
        requireApp();
        if (stream == null || !stream.generation.equals(generation)) return reply(false, "STALE_GENERATION");
        String errors = cleanup();
        return reply(errors.isEmpty(), checks + "\n" + (errors.isEmpty() ? "✓ 会话已停止，显示已释放" : errors.strip()));
    }

    private String cleanup() {
        if (monitoring != null) { monitoring.cancel(false); monitoring = null; }
        try { cancelPointer(); } catch (IOException ignored) {}
        wake();
        screenOff = confirming = ending = overview = false;
        policy = null;
        catalog = List.of();
        if (tv != null) {
            tv.close();
            tv = null;
        }
        String errors = "";
        try {
            if (tasks != null) tasks.close();
        } catch (Exception e) {
            errors += "\nCLEANUP_INCOMPLETE: " + describe(e);
        } finally {
            tasks = null;
        }
        try {
            if (stream != null) stream.close();
        } catch (Exception e) {
            errors += "\nCLEANUP_INCOMPLETE: " + describe(e);
        } finally {
            stream = null;
            if (output != null) output.release();
            output = null;
            deviceControls.close();
        }
        cleanupBlocked |= !errors.isEmpty();
        return errors;
    }

    private static String describe(Throwable e) {
        while ((e instanceof java.lang.reflect.InvocationTargetException
                || e instanceof java.util.concurrent.ExecutionException) && e.getCause() != null) e = e.getCause();
        if (e instanceof SecurityException) return "TASK_PERMISSION_DENIED: " + e.getMessage();
        if (e instanceof ReflectiveOperationException || e instanceof LinkageError) return "ROM_API_UNSUPPORTED: " + e;
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    @Override public synchronized void destroy() {
        if (Binder.getCallingUid() != Process.myUid()) requireApp();
        cleanup();
        watchdog.shutdownNow();
        if (owner != null) owner.unlinkToDeath(death, 0);
        System.exit(0);
    }
}
