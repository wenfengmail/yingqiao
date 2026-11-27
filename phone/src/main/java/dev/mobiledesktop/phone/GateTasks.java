package dev.mobiledesktop.phone;

import android.app.TaskStackListener;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;

import dev.mobiledesktop.link.Scene;
import dev.mobiledesktop.link.Wire;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/** Android 14–16 task adapter. Hidden API lookups are confined to the shell process. */
final class GateTasks implements AutoCloseable {
    static final String[] PACKAGES = {"dev.mobiledesktop.probea", "dev.mobiledesktop.probeb"};
    static final int FREEFORM = 5;
    static final int FULLSCREEN = 1;
    static final boolean HYPEROS_HOUJI = Build.VERSION.SDK_INT == 36
            && "Xiaomi".equalsIgnoreCase(Build.MANUFACTURER) && "houji".equals(Build.DEVICE);
    private static final String ACTIVITY = "dev.mobiledesktop.probe.ProbeActivity";
    private final Object manager;
    private final Class<?> managerType, listenerType, wct, tokenType;
    private final Object organizer;
    private final AtomicLong changes = new AtomicLong();
    private final Set<Integer> createdProbes = ConcurrentHashMap.newKeySet();
    private final Object changed = new Object();
    private final TaskStackListener listener = new TaskStackListener() {
        @Override public void onTaskStackChanged() {
            wakeWaiters();
        }

        // This signature overrides the framework callback at runtime. The stub only
        // declares callbacks whose types are needed for Java override checking.
        public void onTaskCreated(int taskId, ComponentName component) {
            if (component == null || !ACTIVITY.equals(component.getClassName())) return;
            for (String pkg : PACKAGES) {
                if (!pkg.equals(component.getPackageName())) continue;
                createdProbes.add(taskId);
                wakeWaiters();
                break;
            }
        }

        private void wakeWaiters() {
            synchronized (changed) { changes.incrementAndGet(); changed.notifyAll(); }
        }
    };
    private final Map<Integer, Task> owned = new LinkedHashMap<>();
    private final Map<Integer, Task> borrowed = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, AppWindow> windows = new LinkedHashMap<>();
    private final Set<Integer> hidden = new java.util.HashSet<>();
    private final Set<Integer> coveredByFullscreen = new java.util.HashSet<>();
    private boolean focusCleared;
    private record InputBounds(Map<Integer, Rect> tasks, Map<String, Rect> content, List<Integer> layerOrder) {}
    private volatile InputBounds inputBounds = new InputBounds(Map.of(), Map.of(), List.of());
    private long sampledAt, sampledRevision = -1;
    private final GateStream stream;
    private final CastDeviceControls deviceControls;
    private final int display;

    private static final class AppWindow {
        final Task task;
        Rect restore;
        AppWindow(Task task, Rect restore) { this.task = task; this.restore = restore; }
    }

    record Task(int id, int display, int user, ComponentName base, ComponentName top,
                Rect bounds, int mode, boolean focused, boolean visible, Object token) {
        String evidence() {
            return base.getPackageName() + " task=" + id + " display=" + display + " mode=" + mode
                    + " bounds=" + bounds.toShortString() + " focused=" + focused + " visible=" + visible;
        }
    }

    GateTasks(GateStream stream, CastDeviceControls deviceControls) throws Exception {
        this.stream = stream;
        this.deviceControls = deviceControls;
        display = stream.displayId;
        manager = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        managerType = Class.forName("android.app.IActivityTaskManager");
        listenerType = Class.forName("android.app.ITaskStackListener");
        wct = Class.forName("android.window.WindowContainerTransaction");
        tokenType = Class.forName("android.window.WindowContainerToken");
        organizer = Class.forName("android.window.WindowOrganizer").getConstructor().newInstance();
        invoke(managerType, manager, "registerTaskStackListener", new Class<?>[]{listenerType}, listener);
    }

    private List<Task> query(int displayFilter) throws Exception {
        var rows = (List<?>) invoke(managerType, manager, "getTasks",
                new Class<?>[]{int.class, boolean.class, boolean.class, int.class}, 256, false, false, displayFilter);
        if (rows.size() >= 256) throw new IOException("TASK_QUERY_INCOMPLETE");
        var tasks = new ArrayList<Task>();
        for (Object row : rows) {
            ComponentName base = (ComponentName) field(row, "baseActivity");
            int id = (int) field(row, "taskId");
            int targetDisplay = (int) field(row, "displayId");
            if (base == null || (displayFilter >= 0 && targetDisplay != displayFilter)) continue;
            var config = (Configuration) field(row, "configuration");
            Object window = field(config, "windowConfiguration");
            Rect bounds = (Rect) window.getClass().getMethod("getBounds").invoke(window);
            int mode = (int) window.getClass().getMethod("getWindowingMode").invoke(window);
            tasks.add(new Task(id, targetDisplay, (int) field(row, "userId"), base,
                    (ComponentName) field(row, "topActivity"), new Rect(bounds), mode,
                    (boolean) field(row, "isFocused"), (boolean) field(row, "isVisible"), field(row, "token")));
        }
        return tasks;
    }

    private static Object field(Object item, String key) throws Exception {
        return item.getClass().getField(key).get(item);
    }

    private static Object invoke(Class<?> type, Object receiver, String method, Class<?>[] args, Object... values)
            throws Exception {
        try {
            return type.getMethod(method, args).invoke(receiver, values);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        }
    }

    private Task waitFor(Predicate<Task> condition, String failure) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 3000;
        do {
            long revision = changes.get();
            for (Task task : query(display)) if (condition.test(task)) return task;
            synchronized (changed) {
                if (revision == changes.get()) changed.wait(100);
            }
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IOException(failure);
    }

    private static boolean same(Task actual, Task expected) {
        return sameOwner(actual, expected)
                && (ACTIVITY.equals(expected.base.getClassName()) ? actual.base.equals(actual.top) : appOnTop(actual));
    }

    private static boolean sameOwner(Task actual, Task expected) {
        return actual.display == expected.display && sameIdentity(actual, expected);
    }

    private static boolean sameIdentity(Task actual, Task expected) {
        return actual.id == expected.id && actual.user == expected.user
                && actual.base.equals(expected.base)
                && expected.token != null && expected.token.equals(actual.token);
    }

    private Task verify(Task expected) throws Exception {
        Task original = owned.get(expected.id);
        if (original != null && same(expected, original)) {
            for (Task current : query(display)) if (same(current, expected)) return current;
        }
        throw new IOException("OWNED_TASK_LOST");
    }

    static String shell(String operation, int seconds, String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) throw new IOException(operation + "_TIMEOUT");
            String output = new String(process.getInputStream().readNBytes(2048), StandardCharsets.UTF_8).strip();
            if (process.exitValue() != 0 || output.contains("Error") || output.contains("Exception")) {
                throw new IOException(operation + "_FAILED: exit=" + process.exitValue() + " " + output);
            }
            return output;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    void preferLandscape() throws Exception {
        stream.verifyDisplay();
        String id = Integer.toString(display);
        shell("CAST_LANDSCAPE", 2, "/system/bin/cmd", "window", "user-rotation", "-d", id, "lock", "0");
        shell("CAST_LANDSCAPE", 2, "/system/bin/cmd", "window", "fixed-to-user-rotation", "-d", id, "enabled");
        shell("CAST_LANDSCAPE", 2, "/system/bin/cmd", "window", "set-ignore-orientation-request", "-d", id, "true");
        stream.verifyDisplay();
    }

    Task launch(Context context, String pkg) throws Exception {
        stream.verifyDisplay();
        ComponentName component = new ComponentName(pkg, ACTIVITY);
        if (context.getPackageManager().checkSignatures(context.getPackageName(), pkg)
                != PackageManager.SIGNATURE_MATCH) throw new IOException("PROBE_MISSING_OR_SIGNATURE_MISMATCH: " + pkg);
        requireNoExistingTask(pkg);
        shell("PROBE_LAUNCH", 8, "/system/bin/am", "start", "-W", "--user", "0",
                "--display", Integer.toString(display), "--windowingMode", "5", "-n", component.flattenToString());
        Task result = waitFor(t -> t.user == 0 && component.equals(t.base) && component.equals(t.top) && t.token != null,
                "PROBE_NOT_ON_OWNED_DISPLAY: " + pkg);
        owned.put(result.id, result);
        if (result.mode != FREEFORM) throw new IOException("FREEFORM_UNSUPPORTED: " + result.evidence());
        return result;
    }

    private void requireNoExistingTask(String pkg) throws Exception {
        for (Task task : query(-1)) {
            if (task.user == 0 && (task.base.getPackageName().equals(pkg)
                    || (task.top != null && task.top.getPackageName().equals(pkg)))) {
                throw new IOException(task.display == 0 ? "MAIN_TASK_CONFLICT: " + pkg : "APP_TASK_ALREADY_EXISTS: " + pkg);
            }
        }
    }

    Task launchApp(int slot, ComponentName component, boolean fullMode, boolean transfer, int launchMode) throws Exception {
        stream.verifyDisplay();
        readDesktop();
        if (fullMode && !windows.isEmpty() && !windows.containsKey(slot)) {
            throw new IOException("CLOSE_FULLSCREEN_APP_FIRST");
        }
        if (windows.containsKey(slot)) return activate(slot);
        if (windows.size() >= 4) throw new IOException("MAX_OPEN_APPS");
        restoreOtherFullscreen(slot);
        String pkg = component.getPackageName();
        var existing = query(-1);
        Task background = null;
        for (Task task : existing) {
            if (task.user != 0 || !task.base.getPackageName().equals(pkg)
                    && (task.top == null || !task.top.getPackageName().equals(pkg))) continue;
            if (task.display != 0 || task.visible) {
                throw new IOException(task.display == 0 ? "MAIN_TASK_CONFLICT: " + pkg : "APP_TASK_ALREADY_EXISTS: " + pkg);
            }
            if (task.base.getPackageName().equals(pkg) && appOnTop(task) && isStandaloneRoot(task, true)) background = task;
        }
        if (background != null && !transfer && (launchMode == ActivityInfo.LAUNCH_SINGLE_TASK
                || launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE)) {
            throw new IOException("BACKGROUND_TASK_TRANSFER: " + pkg);
        }
        // The secondary display may create another task, but must never adopt or delete a phone task.
        var before = existing.stream().map(Task::id).collect(java.util.stream.Collectors.toSet());
        int offset = 0;
        for (int candidate = 0; candidate <= 192; candidate += 64) {
            int left = 124 + candidate;
            if (windows.values().stream().noneMatch(w -> Math.abs(w.restore.left - left) < 32)) {
                offset = candidate;
                break;
            }
        }
        // 924px at the cast density leaves a landscape app window above the 600dp tablet breakpoint.
        int top = Math.min(152, 96 + offset);
        var initial = new Rect(124 + offset, top, 1596 + offset, Math.min(top + 924, GateStream.HEIGHT - 4));
        deviceControls.isolateMotion(pkg, true);
        Task launched;
        try {
            if (transfer) {
                if (background == null) throw new IOException("TASK_TRANSFER_UNSUPPORTED: " + pkg);
                launched = borrow(background);
            } else {
                shell("APP_LAUNCH", 8, "/system/bin/am", "start", "-W", "--user", "0",
                        "--display", Integer.toString(display), "--windowingMode", fullMode ? "1" : "5",
                        "-f", Integer.toString(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                        "-n", component.flattenToString());
                try {
                    launched = waitFor(t -> t.user == 0 && !before.contains(t.id)
                                    && t.base.getPackageName().equals(pkg) && t.token != null,
                            "APP_NOT_ON_OWNED_DISPLAY: " + pkg);
                } catch (IOException e) {
                    if (background != null) throw new IOException("BACKGROUND_TASK_TRANSFER: " + pkg, e);
                    throw e;
                }
            }
        } catch (Exception e) {
            deviceControls.isolateMotion(pkg, false);
            throw e;
        }
        owned.put(launched.id, launched);
        windows.put(slot, new AppWindow(launched, initial));
        try {
            var current = waitFor(t -> same(t, launched) && t.visible, "APP_WINDOW_NOT_VISIBLE: " + pkg);
            if (fullMode) {
                if (current.mode != FULLSCREEN) current = mode(current, FULLSCREEN, new Rect());
                requireFullBounds(current);
            } else {
                if (current.mode == FULLSCREEN) current = mode(current, FREEFORM, initial);
                if (current.mode != FREEFORM) throw new IOException("APP_WINDOW_MODE_UNSUPPORTED");
                try { current = bounds(current, initial); }
                catch (IOException e) {
                    current = verify(launched);
                    if (current.mode != FREEFORM || !usable(current.bounds)) throw e;
                    android.util.Log.w("MobileDesktop", "APP_PLATFORM_BOUNDS " + current.evidence());
                }
                windows.get(slot).restore = new Rect(current.bounds);
            }
            focusCleared = false;
            return current.focused ? current : focus(current);
        } catch (Exception e) {
            try { remove(launched); } catch (Exception cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }

    private boolean isStandaloneRoot(Task task, boolean fullscreen) throws Exception {
        if (task.token == null || (fullscreen && task.mode != FULLSCREEN)) return false;
        var roots = (List<?>) invoke(managerType, manager, "getAllRootTaskInfosOnDisplay",
                new Class<?>[]{int.class}, task.display);
        for (Object root : roots) {
            if ((int) field(root, "taskId") != task.id) continue;
            var children = (int[]) field(root, "childTaskIds");
            return children.length == 1 && children[0] == task.id;
        }
        return false;
    }

    private void moveRoot(int id, int targetDisplay) throws Exception {
        invoke(managerType, manager, "moveRootTaskToDisplay", new Class<?>[]{int.class, int.class}, id, targetDisplay);
    }

    private Task borrow(Task original) throws Exception {
        stream.verifyDisplay();
        if (query(0).stream().noneMatch(t -> same(t, original) && !t.visible)
                || !isStandaloneRoot(original, true)) throw new IOException("MAIN_TASK_CONFLICT: " + original.base);
        borrowed.put(original.id, original);
        try {
            moveRoot(original.id, display);
            return waitFor(t -> sameIdentity(t, original) && appOnTop(t) && t.visible, "TASK_TRANSFER_UNSUPPORTED");
        } catch (Exception e) {
            try { returnBorrowed(original); } catch (Exception rollback) { e.addSuppressed(rollback); }
            throw e;
        }
    }

    private void returnBorrowed(Task original) throws Exception {
        Task onTv = query(display).stream().filter(t -> sameIdentity(t, original)).findFirst().orElse(null);
        if (onTv != null) {
            if (onTv.mode == FREEFORM && appOnTop(onTv) && owns(onTv)) {
                if (hidden.contains(onTv.id)) hidden(onTv, false);
                try { mode(onTv, FULLSCREEN, new Rect()); }
                catch (IOException e) {
                    // Some HyperOS roots lose their caption surface without acknowledging the mode switch.
                    // Returning the verified root is still safe and must take precedence over closing the display.
                    android.util.Log.w("MobileDesktop", "BORROWED_MODE_RESET " + e.getMessage());
                }
            }
            Task root = query(display).stream().filter(t -> sameIdentity(t, original)).findFirst()
                    .orElseThrow(() -> new IOException("BORROWED_TASK_LOST"));
            if (!isStandaloneRoot(root, false)) throw new IOException("BORROWED_ROOT_CHANGED");
            Task previous = query(0).stream().filter(Task::focused).findFirst().orElse(null);
            moveRoot(root.id, 0);
            if (query(0).stream().noneMatch(t -> same(t, original))) throw new IOException("BORROWED_TASK_NOT_RETURNED");
            if (previous != null && query(0).stream().anyMatch(t -> sameOwner(t, previous))) {
                invoke(managerType, manager, "setFocusedTask", new Class<?>[]{int.class}, previous.id);
            }
        }
        borrowed.remove(original.id);
    }

    private static boolean appOnTop(Task t) {
        return t.top != null && t.base.getPackageName().equals(t.top.getPackageName());
    }

    private static boolean usable(Rect bounds) {
        return !bounds.isEmpty() && new Rect(0, 0, GateStream.WIDTH, GateStream.HEIGHT).contains(bounds);
    }

    String focusedPlayer() throws Exception {
        int active = readDesktop().active();
        if (active < 0) throw new IOException("APP_NOT_FOCUSED");
        return windows.get(active).task.base.getPackageName();
    }

    record Desktop(int active, List<Integer> slots, List<Scene.Window> windows) {}

    Desktop readDesktop() throws Exception { return readDesktop(false); }

    Desktop readDesktop(boolean fullMode) throws Exception {
        var rows = query(display);
        var it = windows.entrySet().iterator();
        int active = -1;
        while (it.hasNext()) {
            var entry = it.next();
            Task root = entry.getValue().task;
            var current = rows.stream().filter(task -> sameOwner(task, root)).findFirst().orElse(null);
            if (current == null) {
                owned.remove(root.id);
                hidden.remove(root.id);
                coveredByFullscreen.remove(root.id);
                deviceControls.isolateMotion(root.base.getPackageName(), false);
                it.remove();
            } else if (current.visible && current.focused && appOnTop(current)) {
                active = entry.getKey();
            }
        }
        if (focusCleared) active = -1;
        return new Desktop(active, List.copyOf(windows.keySet()), sceneWindows(rows, fullMode));
    }

    void clearFocus() { focusCleared = true; }

    private List<Scene.Window> sceneWindows(List<Task> rows, boolean fullMode) {
        var input = inputBounds;
        rows = surfaceOrder(rows, input);
        var result = new ArrayList<Scene.Window>();
        for (var entry : windows.entrySet()) {
            result.add(new Scene.Window(entry.getKey(), null, false));
        }
        for (int i = rows.size() - 1; i >= 0; i--) {
            Task task = rows.get(i);
            if (!task.visible || !appOnTop(task) || hidden.contains(task.id)) continue;
            var entry = windows.entrySet().stream().filter(w -> same(task, w.getValue().task)).findFirst().orElse(null);
            if (entry == null) continue;
            int slot = entry.getKey();
            boolean maximized = !fullMode && task.mode == FULLSCREEN;
            Rect rect = new Rect(surfaceBounds(task, input));
            if (!rect.intersect(0, 0, GateStream.WIDTH, GateStream.HEIGHT)) continue;
            result.removeIf(w -> w.slot() == slot);
            result.add(new Scene.Window(slot, maximized ? Scene.ENTIRE_SCREEN
                    : new Scene.Area(rect.left, rect.top, rect.right, rect.bottom), maximized));
        }
        return List.copyOf(result);
    }

    private List<Task> surfaceOrder(List<Task> rows, InputBounds input) {
        if (!HYPEROS_HOUJI || input.layerOrder().isEmpty()) return rows;
        var sorted = new ArrayList<>(rows);
        sorted.sort(java.util.Comparator.comparingInt(task -> {
            int rank = input.layerOrder().indexOf(task.id);
            return rank < 0 ? Integer.MAX_VALUE : rank;
        }));
        return sorted;
    }

    private Rect surfaceBounds(Task task, InputBounds input) {
        if (task.mode == FULLSCREEN) return task.bounds;
        Rect rect = input.tasks().get(task.id);
        if (rect == null) rect = input.content().get(task.base.getPackageName());
        return rect != null ? rect : task.bounds;
    }

    // HyperOS applies its freeform scale after the task bounds reported by ActivityTaskManager.
    synchronized void sampleInputBounds() throws Exception {
        if (changes.get() != sampledRevision || SystemClock.elapsedRealtime() - sampledAt >= 1300) readInputBounds();
    }

    synchronized void readInputBounds() throws Exception {
        long revision = changes.get();
        var pattern = java.util.regex.Pattern.compile(
                "name=(.*?), id=\\d+, displayId=" + display
                        + ",.*?frame=\\[(-?\\d+),(-?\\d+)]\\[(-?\\d+),(-?\\d+)]");
        var taskName = java.util.regex.Pattern.compile("Task=(\\d+)#\\d+");
        var appName = java.util.regex.Pattern.compile("['\\w]+ ([\\w.]+)/[^']+'?");
        var result = new LinkedHashMap<Integer, Rect>();
        var appFrames = new java.util.HashMap<String, Rect>();
        var order = new java.util.LinkedHashSet<Integer>();
        var process = new ProcessBuilder("/system/bin/dumpsys", "-t", "1", "input").start();
        try (var lines = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream()))) {
            for (String line; (line = lines.readLine()) != null;) {
                var match = pattern.matcher(line);
                if (!match.find()) continue;
                var rect = new Rect(Integer.parseInt(match.group(2)), Integer.parseInt(match.group(3)),
                        Integer.parseInt(match.group(4)), Integer.parseInt(match.group(5)));
                var task = taskName.matcher(match.group(1));
                var app = appName.matcher(match.group(1));
                if (task.matches()) {
                    int id = Integer.parseInt(task.group(1));
                    order.add(id);
                    if (!rect.isEmpty()) result.putIfAbsent(id, rect);
                } else if (!rect.isEmpty() && app.matches()) appFrames.putIfAbsent(app.group(1), rect);
            }
        } finally { if (process.isAlive()) process.destroy(); }
        inputBounds = new InputBounds(result, appFrames, List.copyOf(order));
        sampledAt = SystemClock.elapsedRealtime();
        sampledRevision = revision;
    }

    Scene.Area contentArea(Scene.Window window) {
        var a = window.area();
        var app = windows.get(window.slot());
        Rect rect = app == null ? null : inputBounds.content().get(app.task.base.getPackageName());
        if (rect == null) return a;
        rect = new Rect(rect);
        return rect.intersect(a.left(), a.top(), a.right(), a.bottom())
                ? new Scene.Area(rect.left, rect.top, rect.right, rect.bottom) : a;
    }

    boolean episodeSwipe(int slot) {
        var app = windows.get(slot);
        return app != null && "com.phoenix.read".equals(app.task.base.getPackageName());
    }

    boolean targets(int slot, int x, int y) throws Exception {
        var window = windows.get(slot);
        Task hit = targetAt(x, y);
        return window != null && hit != null && same(hit, window.task);
    }

    private AppWindow requireWindow(int slot) throws IOException {
        AppWindow target = windows.get(slot);
        if (target == null) throw new IOException("NO_ACTIVE_WINDOW");
        return target;
    }

    private void restoreOtherFullscreen(int slot) throws Exception {
        for (var task : query(display)) {
            if (task.mode != FULLSCREEN) continue;
            for (var entry : windows.entrySet()) {
                if (entry.getKey() != slot && same(task, entry.getValue().task)) {
                    restoreWindow(entry.getValue());
                    return;
                }
            }
        }
    }

    private void revealCoveredWindows() throws Exception {
        for (AppWindow window : windows.values()) {
            if (coveredByFullscreen.contains(window.task.id)) {
                hidden(window.task, false);
                coveredByFullscreen.remove(window.task.id);
            }
        }
    }

    private void restoreWindow(AppWindow window) throws Exception {
        Task restored = mode(window.task, FREEFORM, window.restore);
        revealCoveredWindows();
        if (!verify(restored).focused) focus(restored);
    }

    private Task activate(int slot) throws Exception {
        var target = requireWindow(slot);
        restoreOtherFullscreen(slot);
        Task actual = verify(target.task);
        if (hidden.contains(actual.id)) actual = hidden(actual, false);
        if (!actual.focused || !actual.visible) actual = focus(actual);
        if (HYPEROS_HOUJI && actual.mode == FREEFORM) revealFreeform(actual);
        focusCleared = false;
        return actual;
    }

    private void revealFreeform(Task target) throws Exception {
        if (windows.size() < 2) return;
        readInputBounds();
        var input = inputBounds;
        if (!input.layerOrder().contains(target.id)) return;
        Rect area = surfaceBounds(target, input);
        // WMShell can leave higher freeform surfaces covering the focused task. Minimize only those
        // verified overlapping windows; they stay open and can be restored from the desktop or cards.
        for (int id : input.layerOrder()) {
            if (id == target.id) break;
            Task above = owned.get(id);
            if (above != null && !hidden.contains(id)) {
                Task current = verify(above);
                if (!current.visible || !Rect.intersects(area, surfaceBounds(current, input))) continue;
                hidden(current, true);
                android.util.Log.i("MobileDesktop", "FREEFORM_OCCLUDER_MINIMIZED task=" + id + " reveals=" + target.id);
            }
        }
    }

    private static void requireFullBounds(Task task) throws IOException {
        if (!task.bounds.equals(new Rect(0, 0, GateStream.WIDTH, GateStream.HEIGHT))) {
            throw new IOException("FULLSCREEN_BOUNDS_NOT_CONFIRMED");
        }
    }

    void adjust(int slot, Scene.Area from, Scene.Area to) throws Exception {
        var window = requireWindow(slot);
        Task task = verify(window.task);
        if (task.mode != FREEFORM || !task.visible) throw new IOException("OWNED_FREEFORM_TASK_REQUIRED");
        var original = task.bounds;
        float sx = original.width() / (float) (from.right() - from.left());
        float sy = original.height() / (float) (from.bottom() - from.top());
        int physicalW = to.right() - to.left(), physicalH = to.bottom() - to.top();
        int width = Math.round(physicalW * sx), height = Math.round(physicalH * sy);
        // The task may be logically larger than the display on HyperOS, while its scaled surface still fits.
        int left = Math.max(0, Math.min(GateStream.WIDTH - physicalW, original.left + to.left() - from.left()));
        int top = Math.max(0, Math.min(GateStream.HEIGHT - physicalH, original.top + to.top() - from.top()));
        var requested = new Rect(left, top, left + width, top + height);
        window.restore = new Rect(requested.equals(original) ? original : bounds(task, requested).bounds);
        if (HYPEROS_HOUJI) {
            readInputBounds();
            Rect applied = inputBounds.tasks().get(task.id);
            if (applied != null) android.util.Log.i("MobileDesktop",
                    "RESIZE_SCREEN requested=" + to + " actual=" + applied.toShortString());
        }
    }

    void desktop(int operation, int argument) throws Exception {
        stream.verifyDisplay();
        var desktop = readDesktop();
        int active = desktop.active();
        switch (operation) {
            case Wire.CLOSE_WINDOW -> {
                var target = requireWindow(argument);
                boolean wasMax = verify(target.task).mode == FULLSCREEN;
                remove(target.task);
                readDesktop();
                if (wasMax) revealCoveredWindows();
            }
            case Wire.RESTORE_WINDOW -> restoreWindow(requireWindow(argument));
            case Wire.MINIMIZE_WINDOW -> hidden(requireWindow(argument).task, true);
            case Wire.EXPAND_WINDOW -> {
                var target = requireWindow(argument);
                activate(argument);
                var current = verify(target.task);
                if (current.mode == FREEFORM) {
                    target.restore = new Rect(current.bounds);
                    try {
                        if (HYPEROS_HOUJI) {
                            for (AppWindow window : windows.values()) {
                                if (window != target && !hidden.contains(window.task.id)) {
                                    hidden(window.task, true);
                                    coveredByFullscreen.add(window.task.id);
                                }
                            }
                        }
                        requireFullBounds(mode(current, FULLSCREEN, new Rect()));
                    } catch (Exception e) {
                        try { revealCoveredWindows(); } catch (Exception cleanup) { e.addSuppressed(cleanup); }
                        throw e;
                    }
                }
            }
            case Wire.CYCLE_WINDOW -> {
                if (!desktop.slots().isEmpty()) {
                    var order = desktop.slots();
                    int index = order.indexOf(active), direction = argument < 0 ? -1 : 1;
                    int next = index < 0 ? (direction > 0 ? 0 : order.size() - 1)
                            : Math.floorMod(index + direction, order.size());
                    if (order.get(next) != active) {
                        boolean wasExpanded = active >= 0 && verify(requireWindow(active).task).mode == FULLSCREEN;
                        if (wasExpanded) desktop(Wire.EXPAND_WINDOW, order.get(next));
                        else activate(order.get(next));
                    }
                }
            }
            case Wire.ACTIVATE_WINDOW -> activate(argument);
            default -> throw new IOException("UNSUPPORTED_DESKTOP_COMMAND");
        }
    }

    private interface Edit {
        void apply(Object transaction, Object token) throws Exception;
    }

    private void transaction(Task expected, Edit edit) throws Exception {
        stream.verifyDisplay();
        Task task = verify(expected);
        Object tx = wct.getConstructor().newInstance();
        edit.apply(tx, task.token);
        invoke(organizer.getClass(), organizer, "applyTransaction", new Class<?>[]{wct}, tx);
    }

    private void change(Object tx, Object token, String operation, Class<?> argumentType, Object arg) throws Exception {
        invoke(wct, tx, operation, new Class<?>[]{tokenType, argumentType}, token, arg);
    }

    Task bounds(Task task, Rect bounds) throws Exception {
        if (HYPEROS_HOUJI) return resizeHouji(task, bounds);
        transaction(task, (tx, token) -> change(tx, token, "setBounds", Rect.class, bounds));
        return waitFor(t -> same(t, task) && t.mode == FREEFORM && t.bounds.equals(bounds), "BOUNDS_NOT_APPLIED");
    }

    private Task resizeHouji(Task task, Rect bounds) throws Exception {
        Rect displayArea = new Rect(0, 0, GateStream.WIDTH, GateStream.HEIGHT);
        for (int attempt = 0; attempt < 2; attempt++) {
            stream.verifyDisplay();
            Task current = verify(task);
            if (current.mode != FREEFORM) throw new IOException("OWNED_FREEFORM_TASK_REQUIRED");
            String output = shell("TASK_RESIZE", 3, "/system/bin/am", "task", "resize",
                    Integer.toString(current.id), Integer.toString(bounds.left), Integer.toString(bounds.top),
                    Integer.toString(bounds.right), Integer.toString(bounds.bottom));
            if (!output.isEmpty()) throw new IOException("TASK_RESIZE_FAILED: " + output);

            Task settled = waitFor(new Predicate<>() {
                private Rect last;
                private long since;

                @Override public boolean test(Task candidate) {
                    if (!same(candidate, task) || candidate.mode != FREEFORM) return false;
                    long now = SystemClock.elapsedRealtime();
                    if (!candidate.bounds.equals(last)) {
                        last = candidate.bounds;
                        since = now;
                    }
                    // A HyperOS orientation transition can replace a successful resize with portrait bounds.
                    // Observe the settled result before continuing or repairing that specific overwrite.
                    return now - since >= 500
                            && (bounds.equals(last) || !displayArea.contains(last));
                }
            }, "BOUNDS_NOT_APPLIED");
            if (bounds.equals(settled.bounds)) return settled;
        }
        throw new IOException("BOUNDS_NOT_APPLIED: HyperOS repeatedly placed the probe outside the display");
    }

    Task mode(Task task, int mode, Rect bounds) throws Exception {
        if (HYPEROS_HOUJI) {
            stream.verifyDisplay();
            Task current = verify(task);
            if (mode == FULLSCREEN && current.mode == FREEFORM) {
                // WMShell resets the vendor surface's scale and input transform as well as task mode.
                String output = shell("HYPEROS_FULLSCREEN", 3, "/system/bin/wm", "shell",
                        "miuifreeform", "exitFreeformTask", Integer.toString(current.id));
                if (!output.isEmpty()) throw new IOException("HYPEROS_FULLSCREEN_FAILED: " + output);
                Task fullscreen = waitFor(t -> same(t, task) && t.mode == FULLSCREEN,
                        "WINDOW_MODE_NOT_APPLIED: " + mode);
                // With system decorations, WMShell may leave its launcher above the fullscreen task.
                if (!fullscreen.visible || !fullscreen.focused) fullscreen = focus(fullscreen);
                if (fullscreen.mode != FULLSCREEN) throw new IOException("WINDOW_MODE_NOT_APPLIED: " + mode);
                return fullscreen;
            }
            if (mode == FREEFORM && current.mode == FULLSCREEN) {
                if (!ACTIVITY.equals(current.base.getClassName())) {
                    // Exported launchers cannot be used to resume an app's internal activity.
                    // Mutate the already verified Task and then use the vendor resize path.
                    transaction(current, (tx, token) -> change(tx, token, "setWindowingMode", int.class, FREEFORM));
                    Task restored = waitFor(t -> same(t, task) && t.mode == FREEFORM && t.visible,
                            "WINDOW_MODE_NOT_APPLIED: " + mode);
                    return bounds(restored, bounds);
                }
                // Target the existing task and deliver to the running top activity, without starting a new instance.
                String output = shell("HYPEROS_RESTORE", 8, "/system/bin/am", "start", "--task",
                        Integer.toString(current.id), "-W", "--user", Integer.toString(current.user),
                        "--display", Integer.toString(display), "--windowingMode", "5",
                        "--activity-single-top", "-n", current.base.flattenToString());
                if (output.lines().noneMatch("Status: ok"::equals)) {
                    throw new IOException("HYPEROS_RESTORE_FAILED: " + output);
                }
                Task restored = waitFor(t -> same(t, task) && t.mode == FREEFORM && t.visible,
                        "WINDOW_MODE_NOT_APPLIED: " + mode);
                return bounds(restored, bounds);
            }
            throw new IOException("UNSUPPORTED_WINDOW_MODE_TRANSITION: " + current.mode + "->" + mode);
        }
        transaction(task, (tx, token) -> {
            change(tx, token, "setWindowingMode", int.class, mode);
            change(tx, token, "setBounds", Rect.class, bounds);
        });
        return waitFor(t -> same(t, task) && t.mode == mode && t.visible
                && (mode != FREEFORM || t.bounds.equals(bounds)), "WINDOW_MODE_NOT_APPLIED: " + mode);
    }

    Task focus(Task task) throws Exception {
        if (!ACTIVITY.equals(task.base.getClassName())) {
            stream.verifyDisplay();
            Task current = verify(task);
            invoke(managerType, manager, "setFocusedTask", new Class<?>[]{int.class}, current.id);
        } else {
            transaction(task, (tx, token) -> change(tx, token, "reorder", boolean.class, true));
        }
        return waitFor(t -> same(t, task) && t.focused && t.visible, "FOCUS_NOT_CONFIRMED");
    }

    Task hidden(Task task, boolean hidden) throws Exception {
        transaction(task, (tx, token) -> change(tx, token, "setHidden", boolean.class, hidden));
        Task actual = waitFor(t -> same(t, task) && t.visible != hidden, "MINIMIZE_OR_RESTORE_NOT_CONFIRMED");
        if (hidden) this.hidden.add(task.id); else this.hidden.remove(task.id);
        return actual;
    }

    String snapshot() throws Exception {
        var result = windows.isEmpty() ? new StringBuilder("探针任务创建事件：").append(createdProbes)
                : new StringBuilder("当前桌面窗口：");
        for (Task actual : query(display)) {
            for (Task expected : owned.values()) {
                if (same(actual, expected)) result.append('\n').append(actual.evidence());
            }
        }
        return result.toString();
    }

    Task targetAt(int x, int y) throws Exception {
        // Never turn the verified virtual display into a main-screen input channel.
        var input = inputBounds;
        for (Task task : surfaceOrder(query(display), input)) {
            Rect bounds = surfaceBounds(task, input);
            if (!task.visible || !bounds.contains(x, y)) continue;
            Task expected = owned.get(task.id);
            return expected != null && same(task, expected) ? task : null;
        }
        return null;
    }

    void requireVisible(Task a, Task b) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 3000;
        do {
            List<Task> current = query(display);
            if (current.stream().anyMatch(t -> same(t, a) && t.visible && t.mode == FREEFORM)
                    && current.stream().anyMatch(t -> same(t, b) && t.visible && t.mode == FREEFORM)
                    && createdProbes.contains(a.id) && createdProbes.contains(b.id)) return;
            synchronized (changed) { changed.wait(100); }
        } while (SystemClock.elapsedRealtime() < deadline);
        if (!createdProbes.contains(a.id) || !createdProbes.contains(b.id)) {
            throw new IOException("TASK_OBSERVER_MISSING_PROBES: expected=" + a.id + "," + b.id
                    + " actual=" + createdProbes);
        }
        throw new IOException("PROBES_NOT_VISIBLE_TOGETHER");
    }

    @Override public void close() throws Exception {
        try {
            if (!stream.ownsDisplay()) return;
            for (Task original : List.copyOf(borrowed.values())) {
                returnBorrowed(original);
                owned.remove(original.id);
            }
            for (Task current : query(display)) {
                if (!owns(current)) continue;
                remove(current);
            }
            long deadline = SystemClock.elapsedRealtime() + 2000;
            while (query(display).stream().anyMatch(this::owns)) {
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("OWNED_TASKS_STILL_PRESENT");
                synchronized (changed) { changed.wait(100); }
            }
        } finally {
            invoke(managerType, manager, "unregisterTaskStackListener", new Class<?>[]{listenerType}, listener);
        }
    }

    private boolean owns(Task actual) {
        Task expected = owned.get(actual.id);
        return expected != null && sameOwner(actual, expected);
    }

    private void remove(Task task) throws Exception {
        if (!stream.ownsDisplay() || !owns(task) || query(display).stream().noneMatch(actual -> sameOwner(actual, task))) {
            throw new IOException("OWNED_TASK_LOST");
        }
        if (borrowed.containsKey(task.id)) {
            returnBorrowed(borrowed.get(task.id));
        } else if (!Boolean.TRUE.equals(invoke(managerType, manager, "removeTask", new Class<?>[]{int.class}, task.id))) {
            throw new IOException("REMOVE_TASK_REJECTED");
        }
        long deadline = SystemClock.elapsedRealtime() + 2000;
        while (query(display).stream().anyMatch(current -> sameOwner(current, task))) {
            if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("OWNED_TASK_STILL_PRESENT");
            synchronized (changed) { changed.wait(100); }
        }
        owned.remove(task.id);
        hidden.remove(task.id);
        deviceControls.isolateMotion(task.base.getPackageName(), false);
    }
}
