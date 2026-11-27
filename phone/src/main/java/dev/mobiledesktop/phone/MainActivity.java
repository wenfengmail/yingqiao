package dev.mobiledesktop.phone;

import static dev.mobiledesktop.phone.PhoneStyle.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import dev.mobiledesktop.link.Wire;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity {
    private enum Screen { DEVICES, SETTINGS, CAST, DISCONNECTED, DIAGNOSTICS }
    private static final int SHIZUKU_PERMISSION = 21;
    private final Binder owner = new Binder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<String, TvDiscovery.Device> nearby = new LinkedHashMap<>();
    private SharedPreferences prefs, trust;
    private PhoneStyle ui;
    private Screen screen = Screen.DEVICES;
    private TvDiscovery discovery;
    private IGateService remote;
    private Shizuku.UserServiceArgs args;
    private TvDiscovery.Device connecting, lastDevice;
    private String generation, failure, diagnostic;
    private boolean attached, binding, connectingIo, resumed, sleeping, confirming, awaitingOverlay;
    private AlertDialog prompt, endDialog;
    private CompletableFuture<Boolean> approval;
    private LinearLayout devices, overlayMenu;
    private TextView padHint, ball, diagnosticText;
    private Touchpad pad;
    private FrameLayout castRoot, castFrame;
    private boolean watchPower;
    private final android.content.BroadcastReceiver powerEvents = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context context, Intent intent) {
            if (screen == Screen.CAST && sleeping && Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                setDarkTouch(false);
                send(Wire.WAKE, 0);
            }
        }
    };
    private Boolean gesturesHeld;
    private PadMotion pendingMotion;
    private SurfaceView diagnosticView;
    private WindowManager windows;
    private final Runnable searchElapsed = () -> { stopSearch(); drawDevices(); };

    private final Shizuku.OnBinderReceivedListener received = () -> {
        if (supported() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bind();
    };
    private final Shizuku.OnBinderDeadListener lost = () -> lostService("Shizuku 已断开，请重新启动");
    private final Shizuku.OnRequestPermissionResultListener permission = (request, result) -> {
        if (request != SHIZUKU_PERMISSION) return;
        if (result == PackageManager.PERMISSION_GRANTED) bind();
        else connectionFailed("未获得 Shizuku 权限");
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            remote = IGateService.Stub.asInterface(binder);
            var peer = remote;
            async(() -> { peer.attach(owner); return null; }, (unused, error) -> {
                if (remote != peer) return;
                if (error != null) { lostService("无法连接 Shizuku 服务"); return; }
                attached = true;
                connectReady();
            });
        }
        @Override public void onServiceDisconnected(ComponentName name) { lostService("Shizuku 服务已断开"); }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = new PhoneStyle(this);
        prefs = getSharedPreferences("projection", MODE_PRIVATE);
        trust = getSharedPreferences("trusted-tv", MODE_PRIVATE);
        windows = getSystemService(WindowManager.class);
        args = new Shizuku.UserServiceArgs(new ComponentName(this, GateService.class))
                .tag("mobile-desktop-g0").processNameSuffix("g0").daemon(false).version(BuildConfig.VERSION_CODE);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        Shizuku.addBinderDeadListener(lost);
        Shizuku.addRequestPermissionResultListener(permission);
        Shizuku.addBinderReceivedListenerSticky(received);
        showDevices();
        search();
    }

    private LinearLayout page(boolean scrolling) {
        var body = ui.column();
        body.setPadding(ui.dp(24), ui.dp(18), ui.dp(24), ui.dp(26));
        body.setBackgroundColor(BG);
        if (scrolling) {
            var scroll = new ScrollView(this);
            scroll.setFillViewport(true);
            scroll.addView(body);
            setContentView(scroll);
        } else setContentView(body);
        return body;
    }

    private void showDevices() {
        screen = Screen.DEVICES;
        var body = page(true);
        var header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        var brand = ui.text("映桥", 22, GREEN, true);
        var mark = getDrawable(dev.mobiledesktop.link.R.drawable.yingqiao_icon);
        mark.setBounds(0, 0, ui.dp(31), ui.dp(31));
        brand.setCompoundDrawables(mark, null, null, null);
        brand.setCompoundDrawablePadding(ui.dp(9));
        brand.setOnLongClickListener(v -> { if (connecting == null) showDiagnostics(); return true; });
        header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        var settings = ui.action("⚙", GREEN, 0xffe4eeea, () -> { if (connecting == null) showSettings(); });
        settings.setEnabled(connecting == null);
        if (connecting != null) settings.setAlpha(.5f);
        settings.setContentDescription("投屏设置");
        header.addView(settings, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        body.addView(header);
        ui.add(body, ui.text("连接电视", 33, INK, true), 24);
        ui.add(body, ui.text("请打开电视端映桥，并将手机和电视连接到同一 Wi-Fi。", 15, MUTED, false), 8);
        devices = ui.column();
        ui.add(body, devices, 16);
        drawDevices();
    }

    private void search() {
        stopSearch();
        nearby.clear();
        discovery = new TvDiscovery(this, found -> {
            if (discovery == null) return;
            nearby.clear();
            for (var device : found) nearby.put(device.key(), device);
            drawDevices();
        });
        try {
            discovery.start();
            main.postDelayed(searchElapsed, 60_000);
        } catch (RuntimeException error) { stopSearch(); }
        drawDevices();
    }

    private void stopSearch() {
        main.removeCallbacks(searchElapsed);
        if (discovery != null) discovery.close();
        discovery = null;
    }

    private void drawDevices() {
        if (screen != Screen.DEVICES || devices == null) return;
        devices.removeAllViews();
        var statusCard = ui.column();
        statusCard.setGravity(Gravity.CENTER_HORIZONTAL);
        statusCard.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(18));
        statusCard.setBackground(ui.fill(0xffe7f0ed, 20));
        statusCard.addView(new ScanArt(discovery != null), new LinearLayout.LayoutParams(ui.dp(178), ui.dp(110)));
        ui.add(statusCard, ui.text(discovery != null ? "正在查找附近的电视…"
                : nearby.isEmpty() ? "未发现可连接的电视" : "搜索已结束", 16, INK, true), 2);
        if (discovery == null && connecting == null) ui.add(statusCard,
                ui.action("重新搜索", CARD, GREEN, () -> { failure = null; search(); }), 12);
        devices.addView(statusCard);
        if (failure != null) {
            ui.add(devices, ui.text(failure, 14, 0xff9b443d, false), 14);
            if (lastDevice != null && connecting == null) ui.add(devices, ui.action("重新连接", CARD, GREEN,
                    () -> connect(nearby.getOrDefault(lastDevice.key(), lastDevice))), 10);
        }
        var paired = remembered();
        if (!paired.isEmpty()) ui.add(devices, ui.text("已配对设备", 16, INK, true), 21);
        for (var device : paired) row(nearby.getOrDefault(device.key(), device), true);
        var newDevices = nearby.values().stream().filter(d -> credential(d.key()) == null).toList();
        if (!newDevices.isEmpty()) ui.add(devices, ui.text("新发现设备", 16, INK, true), 21);
        for (var device : newDevices) row(device, false);
    }

    private List<TvDiscovery.Device> remembered() {
        var keys = new java.util.TreeSet<String>();
        for (String key : trust.getAll().keySet()) if (key.startsWith("token.")) keys.add(key.substring(6));
        String legacy = Wire.savedKeyId(trust.getString("pair", null));
        if (!legacy.isEmpty()) keys.add(legacy);
        return keys.stream().map(key -> new TvDiscovery.Device(trust.getString("name." + key, "已配对的电视"),
                trust.getString("host." + key, ""), key)).toList();
    }

    private String credential(String key) {
        String token = trust.getString("token." + key, null);
        if (token != null) return token;
        String legacy = trust.getString("pair", null);
        return key.equals(Wire.savedKeyId(legacy)) ? legacy : null;
    }

    private void row(TvDiscovery.Device device, boolean paired) {
        var row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ui.fill(CARD, 14));
        row.setPadding(ui.dp(13), ui.dp(7), ui.dp(5), ui.dp(7));
        var icon = ui.text("▱", 24, GREEN, true);
        row.addView(icon, new LinearLayout.LayoutParams(ui.dp(35), -2));
        var info = ui.column();
        info.setGravity(Gravity.CENTER_VERTICAL);
        info.setMinimumHeight(ui.dp(51));
        info.addView(ui.text(device.name(), 16, INK, true));
        boolean online = nearby.containsKey(device.key());
        boolean current = connecting != null && device.key().equals(connecting.key());
        info.addView(ui.text(current ? "连接中…" : online ? "可连接" : "离线", 13, online ? GREEN : MUTED, false));
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        if (paired) {
            var more = ui.action("⋯", MUTED, CARD, () -> {
                if (connecting != null) return;
                show(new AlertDialog.Builder(this).setTitle("忘记 " + device.name() + "？")
                        .setMessage("再次连接需要重新配对。如果电视仍记得此手机，请先在电视端忘记手机。")
                        .setNegativeButton("取消", null).setPositiveButton("忘记设备", (d, which) -> {
                            var edit = trust.edit().remove("token." + device.key()).remove("name." + device.key())
                                    .remove("host." + device.key());
                            if (device.key().equals(Wire.savedKeyId(trust.getString("pair", null)))) edit.remove("pair");
                            edit.apply();
                            if (lastDevice != null && lastDevice.key().equals(device.key())) { lastDevice = null; failure = null; }
                            drawDevices();
                        }));
            });
            more.setContentDescription("忘记 " + device.name());
            row.addView(more, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        }
        row.setOnClickListener(v -> {
            if (connecting != null) return;
            if (Wire.isAddress(device.host())) connect(device);
            else Toast.makeText(this, "电视离线，请打开电视端映桥后重新搜索", Toast.LENGTH_SHORT).show();
        });
        ui.add(devices, row, 8);
    }

    private void showSettings() {
        if (connecting != null || generation != null) return;
        screen = Screen.SETTINGS;
        var body = page(true);
        body.addView(ui.action("‹   返回", GREEN, 0xffe7f0ed, this::showDevices));
        ui.add(body, ui.text("投屏设置", 32, INK, true), 20);
        ui.add(body, ui.text("请在开始投屏前完成设置，投屏期间不可修改。", 15, MUTED, false), 8);
        toggle(body, "在电视上播放媒体声音", "投屏时将系统媒体声音输出到电视", "audio");
        toggle(body, "全屏投屏", "开启：单应用全屏。关闭：无程序坞多窗口。", "full");
        String count;
        try {
            var policy = PolicyStore.load(this);
            int selected = policy.entries().size();
            count = policy.mode() == AppPolicy.Mode.ALL_NON_SYSTEM ? "未选择，显示全部非系统应用"
                    : selected == 0 ? "所选应用已移除，请重新保存" : "已选择 " + selected + " 个应用";
        } catch (Exception error) { count = "无法读取应用设置"; }
        ui.add(body, ui.action("电视端显示的应用\n" + count + "   ›", GREEN, CARD,
                () -> startActivity(new Intent(this, PolicyActivity.class))), 12);
    }

    private void toggle(LinearLayout body, String title, String detail, String key) {
        var card = ui.column();
        card.setBackground(ui.fill(CARD, 14));
        card.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(12));
        var control = new Switch(this);
        control.setText(title);
        control.setTextColor(INK);
        control.setTextSize(16);
        control.setMinHeight(ui.dp(48));
        control.setChecked(prefs.getBoolean(key, false));
        control.setOnCheckedChangeListener((v, enabled) -> prefs.edit().putBoolean(key, enabled).apply());
        card.addView(control);
        card.addView(ui.text(detail, 13, MUTED, false));
        ui.add(body, card, 12);
    }

    private void connect(TvDiscovery.Device device) {
        if (connecting != null || generation != null || !Wire.isAddress(device.host())) return;
        lastDevice = connecting = device;
        failure = null;
        showDevices();
        if (attached) connectReady();
        else {
            main.postDelayed(() -> {
                if (connecting == device && !connectingIo) connectionFailed("授权连接超时，请检查 Shizuku 后重试");
            }, 15_000);
            authorize();
        }
    }

    private boolean supported() { return Shizuku.pingBinder() && !Shizuku.isPreV11() && Shizuku.getVersion() >= 13; }

    private void authorize() {
        try {
            if (!supported()) { connectionFailed("请使用无线调试或 ADB 启动 Shizuku v13 或更高版本"); return; }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bind();
            else if (Shizuku.shouldShowRequestPermissionRationale()) connectionFailed("请在 Shizuku 中允许映桥访问");
            else Shizuku.requestPermission(SHIZUKU_PERMISSION);
        } catch (RuntimeException error) { connectionFailed("无法验证 Shizuku 授权"); }
    }

    private void bind() {
        if (isDestroyed() || binding || attached) return;
        if (Shizuku.getUid() != 2000) { connectionFailed("请使用无线调试或 ADB 启动 Shizuku"); return; }
        binding = true;
        try { Shizuku.bindUserService(args, connection); }
        catch (RuntimeException e) { lostService("无法连接 Shizuku 服务"); }
    }

    private void connectReady() {
        if (!attached || connecting == null || connectingIo) return;
        connectingIo = true;
        var target = connecting;
        var peer = remote;
        boolean audio = prefs.getBoolean("audio", false), full = prefs.getBoolean("full", false);
        async(() -> {
            String token = credential(target.key());
            if (token == null) {
                token = Wire.enroll(target.host(), target.key(), this::confirmCode);
                if (token == null) throw new java.io.IOException("配对未确认");
            }
            if (!trust.edit().putString("token." + target.key(), token).putString("name." + target.key(), target.name())
                    .putString("host." + target.key(), target.host()).commit()) throw new java.io.IOException("无法保存已配对设备");
            return peer.start(null, false, target.host(), token, PolicyStore.encode(PolicyStore.load(this)), audio, full);
        }, (answer, error) -> {
            if (remote != peer || connecting != target) return;
            connectingIo = false;
            if (error != null || !answer.getBoolean("ok")) {
                String reason = error == null ? answer.getString("text") : error.getMessage();
                android.util.Log.w("MobileDesktop", "CONNECT_FAILED " + reason);
                if (error instanceof java.net.SocketTimeoutException || "TV_CONNECT_TIMEOUT".equals(reason)) {
                    connectionFailed("连接超时，请确认电视端已打开");
                }
                else connectionFailed("未能连接到电视，请重试");
                return;
            }
            generation = answer.getString("generation");
            android.util.Log.i("MobileDesktop", "CAST_CONNECTED " + (full ? "fullscreen" : "windowed"));
            connecting = null;
            stopSearch();
            showCast();
        });
    }

    private boolean confirmCode(String code) {
        var decision = new CompletableFuture<Boolean>();
        main.post(() -> {
            if (isFinishing() || isDestroyed()) { decision.complete(false); return; }
            show(new AlertDialog.Builder(this).setTitle("核对配对码")
                    .setMessage(code + "\n确认电视显示相同数字，再在两端选择「数字一致」。")
                    .setNegativeButton("拒绝", (d, which) -> decision.complete(false))
                    .setPositiveButton("数字一致", (d, which) -> decision.complete(true))
                    .setOnCancelListener(d -> decision.complete(false)));
            approval = decision;
        });
        try { return decision.get(Wire.APPROVAL_MS, TimeUnit.MILLISECONDS); }
        catch (Exception error) { return false; }
        finally { main.post(() -> { if (approval == decision) dismissPrompt(); }); }
    }

    private void connectionFailed(String text) {
        connecting = null;
        connectingIo = false;
        failure = text;
        drawDevices();
    }

    private void lostService(String reason) {
        remote = null;
        binding = attached = false;
        if (generation != null && screen == Screen.CAST) endCast(false);
        else connectionFailed(reason);
    }

    private void showCast() {
        screen = Screen.CAST;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        var body = page(false);
        castRoot = new FrameLayout(this);
        setContentView(castRoot);
        castRoot.addView(body, new FrameLayout.LayoutParams(-1, -1));
        var title = ui.text("●  已连接 · " + lastDevice.name(), 16, GREEN, true);
        title.setGravity(Gravity.CENTER);
        body.addView(title);
        var frame = castFrame = new FrameLayout(this);
        frame.setBackground(ui.fill(0xffe6efe9, 24));
        frame.setClipToOutline(true);
        var area = new LinearLayout.LayoutParams(-1, 0, 1);
        area.topMargin = ui.dp(16);
        body.addView(frame, area);
        pad = new Touchpad(this, new Touchpad.Sink() {
            @Override public void pointer(int action, int dx, int dy) {
                sendPad(action, dx, dy);
            }
            @Override public void desktop(int action, int argument) { send(action, argument); }
        });
        frame.addView(pad, new FrameLayout.LayoutParams(-1, -1));
        padHint = ui.text("", 14, INK, true);
        padHint.setBackground(ui.fill(CARD, 18));
        padHint.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8));
        var hint = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hint.bottomMargin = ui.dp(22);
        frame.addView(padHint, hint);
        padHint.setVisibility(View.GONE);
        poll();
        if (!prefs.getBoolean("padGuideV5", false)) {
            var guide = ui.column();
            guide.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20));
            guide.setBackground(ui.fill(CARD, 18));
            guide.addView(ui.text("用手机操控大屏", 21, INK, true));
            for (String row : new String[]{"单指滑动：移动指针", "单指轻点：点击位置",
                    "窗口投屏三指上滑：打开应用卡片；有应用全屏时先恢复窗口", "窗口投屏三指左右：切换窗口",
                    "四指轻点：返回；两秒内再轻点一次确认"}) {
                ui.add(guide, ui.text(row, 14, INK, false), 12);
            }
            ui.add(guide, ui.action("开始使用", CARD, GREEN, () -> {
                frame.removeView(guide);
                prefs.edit().putBoolean("padGuideV5", true).apply();
                requestOverlay();
            }), 20);
            var panel = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
            panel.leftMargin = panel.rightMargin = ui.dp(16);
            guide.setClickable(true);
            frame.addView(guide, panel);
        } else requestOverlay();
        gesturesHeld = null;
        updateGestureGuard();
    }

    private static final class PadMotion {
        final int action;
        int dx, dy;
        PadMotion(int action) { this.action = action; }
    }

    private void sendPad(int action, int dx, int dy) {
        var peer = remote;
        String session = generation;
        if (peer == null || session == null) return;
        boolean continuous = action == Wire.PAD_MOVE || action == Wire.PAD_DRAG
                || action == Wire.PAD_SCROLL || action == Wire.PAD_ZOOM;
        synchronized (worker) {
            if (continuous && pendingMotion != null && pendingMotion.action == action) {
                if (action == Wire.PAD_ZOOM) pendingMotion.dx = dx;
                else { pendingMotion.dx += dx; pendingMotion.dy += dy; }
                return;
            }
            var input = new PadMotion(action);
            input.dx = dx; input.dy = dy;
            pendingMotion = continuous ? input : null;
            worker.execute(() -> {
                int x, y;
                synchronized (worker) {
                    if (pendingMotion == input) pendingMotion = null;
                    x = Math.max(-Wire.WIDTH, Math.min(Wire.WIDTH, input.dx));
                    y = Math.max(-Wire.HEIGHT, Math.min(Wire.HEIGHT, input.dy));
                    if (input.action == Wire.PAD_ZOOM) x = input.dx;
                }
                try { peer.pad(session, input.action, x, y); } catch (android.os.RemoteException ignored) { }
            });
        }
    }

    private void updateGestureGuard() {
        if (screen != Screen.CAST || generation == null) return;
        // The cast display can take input focus while the phone touchpad is still in front.
        boolean active = resumed;
        if (gesturesHeld != null && gesturesHeld == active) return;
        gesturesHeld = active;
        send(Wire.PHONE_FOREGROUND, active ? 1 : 0);
    }

    private void setDarkTouch(boolean dark) {
        if (sleeping == dark) return;
        sleeping = dark;
        var window = getWindow();
        var params = window.getAttributes();
        params.screenBrightness = dark ? 0f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        window.setAttributes(params);
        window.setDecorFitsSystemWindows(!dark);
        var insets = window.getInsetsController();
        if (dark) {
            if (!watchPower) {
                registerReceiver(powerEvents, new android.content.IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED);
                watchPower = true;
            }
            pad.cancel();
            castFrame.removeView(pad);
            pad.dark(true);
            castRoot.addView(pad, new FrameLayout.LayoutParams(-1, -1));
            insets.hide(android.view.WindowInsets.Type.systemBars());
        } else {
            stopPowerWatch();
            castRoot.removeView(pad);
            pad.dark(false);
            castFrame.addView(pad, 0, new FrameLayout.LayoutParams(-1, -1));
            insets.show(android.view.WindowInsets.Type.systemBars());
        }
    }

    private void stopPowerWatch() {
        if (watchPower) {
            unregisterReceiver(powerEvents);
            watchPower = false;
        }
    }

    private void requestOverlay() {
        if (Settings.canDrawOverlays(this)) { updateBall(); return; }
        if (prefs.getBoolean("overlayOffer", false)) return;
        prefs.edit().putBoolean("overlayOffer", true).apply();
        show(new AlertDialog.Builder(this).setTitle("开启悬浮球")
                .setMessage("请允许映桥显示在其他应用上层，以便在投屏时使用息屏和结束投屏功能。")
                .setNegativeButton("暂不开启", null).setPositiveButton("去开启", (d, which) -> {
                    awaitingOverlay = true;
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                }));
    }

    private WindowManager.LayoutParams overlayParams(int width, int y) {
        var lp = new WindowManager.LayoutParams(ui.dp(width), -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
        lp.x = ui.dp(16); lp.y = ui.dp(y);
        return lp;
    }

    private void updateBall() {
        if (screen != Screen.CAST || generation == null || sleeping || confirming || !Settings.canDrawOverlays(this)) {
            removeOverlays();
            return;
        }
        if (ball != null) return;
        var view = ui.action("▱", CARD, GREEN, this::toggleBallMenu);
        view.setBackground(ui.fill(GREEN, 28));
        view.setContentDescription("悬浮球");
        var lp = overlayParams(52, 130);
        lp.height = lp.width;
        try { windows.addView(view, lp); ball = view; }
        catch (RuntimeException ignored) { }
    }

    private void toggleBallMenu() {
        if (overlayMenu != null) { removeMenu(); return; }
        var menu = ui.column();
        menu.setPadding(ui.dp(6), ui.dp(5), ui.dp(6), ui.dp(5));
        menu.setBackground(ui.fill(CARD, 14));
        menu.setElevation(ui.dp(6));
        menu.addView(ui.action("息屏", GREEN, CARD, () -> { removeMenu(); requestSleep(); }));
        menu.addView(ui.action("结束投屏", 0xff9b443d, CARD, () -> { removeMenu(); send(Wire.ASK_END, 0); }));
        try { windows.addView(menu, overlayParams(122, 47)); overlayMenu = menu; }
        catch (RuntimeException ignored) { }
    }

    private void requestSleep() {
        if (!resumed) {
            Toast.makeText(this, "回到映桥触摸板后即可息屏", Toast.LENGTH_SHORT).show();
            return;
        }
        if (prefs.getBoolean("darkTouchGuide", false)) { send(Wire.SLEEP, 0); return; }
        show(new AlertDialog.Builder(this).setTitle("息屏后仍可操作")
                .setMessage("手机进入低亮度全黑模式，触控保持开启。按音量上键恢复触摸板；电源键仍按系统规则锁屏。")
                .setPositiveButton("知道了", (d, which) -> {
                    prefs.edit().putBoolean("darkTouchGuide", true).apply();
                    send(Wire.SLEEP, 0);
                }));
    }

    private void removeMenu() {
        if (overlayMenu != null) { windows.removeViewImmediate(overlayMenu); overlayMenu = null; }
    }

    private void removeOverlays() {
        removeMenu();
        if (ball != null) { windows.removeViewImmediate(ball); ball = null; }
    }

    private void send(int operation, int argument) {
        var peer = remote;
        String session = generation;
        if (peer == null || session == null) return;
        synchronized (worker) { pendingMotion = null; }
        async(() -> peer.desktop(session, operation, argument), (result, error) -> {
            if (session.equals(generation) && error == null && !result.getBoolean("ok")) {
                Toast.makeText(this, result.getString("text"), Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void poll() {
        var peer = remote;
        String session = generation;
        if (peer == null || session == null || screen != Screen.CAST) return;
        async(() -> peer.sessionState(session), (state, error) -> {
            if (!session.equals(generation)) return;
            if (error != null || !state.getBoolean("ok")) {
                endCast(error == null && state.getBoolean("ended"));
                return;
            }
            setDarkTouch(state.getBoolean("screenOff"));
            confirming = state.getBoolean("confirming");
            String hint = switch (state.getInt("back")) {
                case dev.mobiledesktop.link.Scene.BACK_APP -> "再次四指轻点，关闭当前应用";
                case dev.mobiledesktop.link.Scene.BACK_WINDOW -> "再次四指轻点，关闭当前窗口";
                case dev.mobiledesktop.link.Scene.BACK_SESSION -> "再次四指轻点，结束投屏";
                default -> state.getBoolean("restored") ? "已退出全屏，应用仍保留"
                        : state.getBoolean("cards") ? "已打开应用卡片，应用仍保留" : null;
            };
            padHint.setText(hint);
            padHint.setVisibility(hint == null || sleeping ? View.GONE : View.VISIBLE);
            updateConfirm();
            updateBall();
            main.postDelayed(this::poll, 150);
        });
    }

    private void updateConfirm() {
        if (!confirming || sleeping || !resumed) {
            if (endDialog != null) { endDialog.dismiss(); endDialog = null; }
            return;
        }
        if (endDialog != null) return;
        endDialog = new AlertDialog.Builder(this).setTitle("结束本次投屏？")
                .setMessage("结束后将断开与电视的连接。")
                .setNegativeButton("结束投屏", (d, which) -> send(Wire.END_SESSION, 0))
                .setPositiveButton("继续投屏", (d, which) -> send(Wire.CANCEL_END, 0))
                .setOnCancelListener(d -> send(Wire.CANCEL_END, 0)).show();
    }

    private void endCast(boolean requested) {
        if (pad != null) pad.cancel();
        setDarkTouch(false);
        generation = null;
        sleeping = confirming = false;
        removeOverlays();
        dismissPrompt();
        updateConfirm();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (requested) { finishAndRemoveTask(); return; }
        screen = Screen.DISCONNECTED;
        var body = page(false);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        var art = new LinearLayout.LayoutParams(ui.dp(178), ui.dp(110));
        art.topMargin = ui.dp(50);
        body.addView(new ScanArt(false), art);
        var title = ui.text("与电视的连接已断开", 25, INK, true);
        title.setGravity(Gravity.CENTER);
        ui.add(body, title, 18);
        var detail = ui.text("请检查手机和电视的网络连接后重试。", 15, MUTED, false);
        detail.setGravity(Gravity.CENTER);
        ui.add(body, detail, 8);
        body.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));
        ui.add(body, ui.action("重新连接", CARD, GREEN, () -> connect(lastDevice)), 12);
        ui.add(body, ui.action("返回设备列表", GREEN, 0xffe4eeea, () -> { showDevices(); search(); }), 8);
    }

    private void showDiagnostics() {
        screen = Screen.DIAGNOSTICS;
        var body = page(true);
        body.addView(ui.action("‹   返回", GREEN, CARD, this::onBackPressed));
        ui.add(body, ui.text("连接诊断", 26, INK, true), 18);
        ui.add(body, ui.action("检查 / 授权 Shizuku", GREEN, CARD, () -> {
            authorize();
            diagnosticText.setText(failure == null ? "已请求权限。请确认 Shizuku 已启动。" : failure);
        }), 10);
        var decorations = new Switch(this);
        decorations.setText("虚拟显示系统装饰");
        body.addView(decorations);
        diagnosticView = new SurfaceView(this);
        body.addView(diagnosticView, new LinearLayout.LayoutParams(-1, ui.dp(190)));
        diagnosticView.setOnTouchListener((v, e) -> {
            if (e.getAction() == android.view.MotionEvent.ACTION_UP) {
                int x = (int) (e.getX() * Wire.WIDTH / v.getWidth());
                int y = (int) (e.getY() * Wire.HEIGHT / v.getHeight());
                diag(() -> remote.tap(generation, x, y));
            }
            return true;
        });
        ui.add(body, ui.action("创建验证会话", GREEN, CARD, () -> diag(() -> {
            SurfaceHolder holder = diagnosticView.getHolder();
            return remote.start(holder.getSurface(), decorations.isChecked(), null, null, null, false, false);
        })), 10);
        ui.add(body, ui.action("启动探针 A / B", GREEN, CARD, () -> diag(() -> remote.runChecks(generation))), 5);
        ui.add(body, ui.action("回读任务状态", GREEN, CARD, () -> diag(() -> remote.snapshot(generation))), 5);
        ui.add(body, ui.action("停止并校验释放", GREEN, CARD, this::stopDiagnostic), 5);
        diagnosticText = ui.text(diagnostic, 14, MUTED, false);
        diagnosticText.setTextIsSelectable(true);
        ui.add(body, diagnosticText, 8);
    }

    private void diag(Callable<Bundle> task) {
        if (!attached) { diagnosticText.setText("请先授权 Shizuku。"); return; }
        async(task, (result, error) -> {
            if (error == null && result.containsKey("generation")) generation = result.getString("generation");
            diagnostic = error == null ? result.getString("text") : error.getMessage();
            if (screen == Screen.DIAGNOSTICS) diagnosticText.setText(diagnostic);
        });
    }

    private void stopDiagnostic() {
        String session = generation;
        generation = null;
        if (session != null) diag(() -> remote.stop(session));
    }

    private void show(AlertDialog.Builder dialog) {
        dismissPrompt();
        prompt = dialog.show();
    }

    private void dismissPrompt() {
        if (approval != null) approval.complete(false);
        if (prompt != null) prompt.dismiss();
        approval = null; prompt = null;
    }

    private interface Completed<T> { void finish(T value, Exception failure); }
    private <T> void async(Callable<T> action, Completed<T> complete) {
        worker.execute(() -> {
            try {
                T value = action.call();
                main.post(() -> { if (!isDestroyed()) complete.finish(value, null); });
            } catch (Exception error) {
                main.post(() -> { if (!isDestroyed()) complete.finish(null, error); });
            }
        });
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (screen == Screen.SETTINGS) showSettings();
        if (awaitingOverlay) {
            awaitingOverlay = false;
            Toast.makeText(this, Settings.canDrawOverlays(this) ? "悬浮球已开启" : "悬浮球未开启", Toast.LENGTH_SHORT).show();
        }
        updateBall();
        updateConfirm();
        updateGestureGuard();
    }

    @Override protected void onPause() {
        resumed = false;
        if (pad != null) pad.cancel();
        updateGestureGuard();
        super.onPause();
    }

    @Override public void onBackPressed() {
        switch (screen) {
            case CAST -> { if (confirming) send(Wire.CANCEL_END, 0); }
            case SETTINGS, DISCONNECTED -> showDevices();
            case DIAGNOSTICS -> { stopDiagnostic(); showDevices(); }
            case DEVICES -> { if (connecting == null) super.onBackPressed(); }
        }
    }

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (event.getKeyCode() == android.view.KeyEvent.KEYCODE_VOLUME_UP && sleeping) {
            if (event.getAction() == android.view.KeyEvent.ACTION_UP) {
                setDarkTouch(false);
                send(Wire.WAKE, 0);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override protected void onDestroy() {
        stopPowerWatch();
        main.removeCallbacksAndMessages(null);
        stopSearch();
        if (pad != null) pad.cancel();
        removeOverlays();
        dismissPrompt();
        if (endDialog != null) endDialog.dismiss();
        Shizuku.removeBinderReceivedListener(received);
        Shizuku.removeBinderDeadListener(lost);
        Shizuku.removeRequestPermissionResultListener(permission);
        if (remote != null || binding) worker.execute(() -> {
            try { Shizuku.unbindUserService(args, connection, true); } catch (RuntimeException ignored) { }
        });
        worker.shutdown();
        super.onDestroy();
    }

    private final class ScanArt extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean scanning;
        ScanArt(boolean scanning) { super(MainActivity.this); this.scanning = scanning; }
        @Override protected void onDraw(Canvas canvas) {
            canvas.save();
            canvas.scale(getWidth() / 178f, getHeight() / 110f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.2f);
            paint.setColor(0xffb9d6cb);
            canvas.drawOval(27, 4, 151, 107, paint);
            canvas.drawOval(17, 0, 161, 110, paint);
            if (scanning) {
                paint.setStrokeWidth(2.2f);
                paint.setColor(0xff63a391);
                canvas.drawArc(17, 0, 161, 110, (android.os.SystemClock.uptimeMillis() % 2800) * 360f / 2800, 48, false, paint);
                postInvalidateOnAnimation();
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xfff6fcf9);
            canvas.drawRoundRect(45, 23, 133, 82, 7, 7, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2);
            paint.setColor(GREEN);
            canvas.drawRoundRect(45, 23, 133, 82, 7, 7, paint);
            canvas.drawLine(79, 91, 99, 91, paint);
            canvas.drawLine(89, 82, 89, 91, paint);
            canvas.drawLine(63, 64, 79, 48, paint);
            canvas.drawLine(79, 48, 92, 60, paint);
            canvas.drawLine(92, 60, 108, 44, paint);
            canvas.drawLine(108, 44, 119, 57, paint);
            canvas.restore();
        }
    }
}
