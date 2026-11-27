package dev.mobiledesktop.phone;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SearchView;
import android.widget.TextView;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;

public final class PolicyActivity extends Activity {
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, AppPolicy.Identity> selected = new HashMap<>();
    private AppPolicy.Config config;
    private List<AppPolicy.App> apps = List.of();
    private TextView status;
    private LinearLayout rows;
    private TextView save;
    private PhoneStyle ui;
    private String filter = "";
    private boolean loading, refreshPending;
    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { refresh(); }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ui = new PhoneStyle(this);
        var scroll = new ScrollView(this);
        var page = ui.column();
        int pad = ui.dp(24);
        page.setPadding(pad, pad, pad, pad);
        page.setBackgroundColor(PhoneStyle.BG);
        scroll.addView(page);
        var header = new LinearLayout(this);
        header.addView(ui.action("‹  返回", PhoneStyle.GREEN, PhoneStyle.BG, this::finish));
        header.addView(new android.view.View(this), new LinearLayout.LayoutParams(0, 1, 1));
        save = ui.action("完成", PhoneStyle.CARD, PhoneStyle.GREEN, () -> {
            var mode = selected.isEmpty() ? AppPolicy.Mode.ALL_NON_SYSTEM : AppPolicy.Mode.ALLOWLIST;
            persist(mode, Map.copyOf(selected));
        });
        header.addView(save);
        page.addView(header);
        ui.add(page, ui.text("选择显示的应用", 29, PhoneStyle.INK, true), 20);
        status = ui.text("", 14, PhoneStyle.MUTED, false);
        ui.add(page, status, 10);
        var search = new SearchView(this);
        search.setIconifiedByDefault(false);
        search.setQueryHint("搜索应用名称或包名");
        search.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override public boolean onQueryTextSubmit(String query) { search.clearFocus(); return true; }
            @Override public boolean onQueryTextChange(String query) {
                filter = query.toLowerCase(Locale.ROOT).strip();
                draw();
                return true;
            }
        });
        ui.add(page, search, 12);
        rows = ui.column();
        ui.add(page, rows, 8);
        setContentView(scroll);
        var events = new IntentFilter();
        events.addAction(Intent.ACTION_PACKAGE_ADDED);
        events.addAction(Intent.ACTION_PACKAGE_REMOVED);
        events.addAction(Intent.ACTION_PACKAGE_CHANGED);
        events.addDataScheme("package");
        registerReceiver(changes, events, Context.RECEIVER_EXPORTED);
        refresh();
    }

    private void refresh() {
        if (loading) { refreshPending = true; return; }
        loadOrSave(null, Map.of(), 0);
    }

    private void persist(AppPolicy.Mode mode, Map<String, AppPolicy.Identity> entries) {
        if (config != null && !loading) loadOrSave(mode, entries, config.revision());
    }

    private void loadOrSave(AppPolicy.Mode mode, Map<String, AppPolicy.Identity> entries, long revision) {
        loading = true;
        draw();
        worker.execute(() -> {
            try {
                var catalog = AppCatalog.read(getPackageManager());
                if (mode != null) {
                    var saved = new HashMap<String, AppPolicy.Identity>();
                    if (mode == AppPolicy.Mode.ALLOWLIST) {
                        var current = PolicyStore.load(this);
                        for (var item : entries.entrySet()) {
                            // Preserve explicitly retained unavailable records. New selections are
                            // accepted only if their installation and signing identity still match.
                            if (item.getValue().equals(current.entries().get(item.getKey()))
                                    || catalog.stream().anyMatch(app -> app.pkg().equals(item.getKey())
                                        && app.identity().equals(item.getValue()))) {
                                saved.put(item.getKey(), item.getValue());
                            }
                        }
                        if (saved.size() != entries.size()) throw new IllegalStateException("应用已变更，请刷新后重新选择。");
                    }
                    PolicyStore.save(this, revision, mode, saved);
                }
                var actual = PolicyStore.load(this);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    if (mode != null) { finish(); return; }
                    apps = catalog;
                    config = actual;
                    selected.clear();
                    if (config.mode() == AppPolicy.Mode.ALLOWLIST) selected.putAll(config.entries());
                    finishLoad();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    config = null;
                    apps = List.of();
                    selected.clear();
                    finishLoad();
                    if (mode == null) status.setText("POLICY_UNAVAILABLE：无法读取策略或应用目录。");
                    else refresh(); // Reload safely after a stale editor or an interrupted write.
                });
            }
        });
    }

    private void finishLoad() {
        loading = false;
        draw();
        if (refreshPending) {
            refreshPending = false;
            refresh();
        }
    }

    private void draw() {
        if (rows == null) return;
        save.setEnabled(config != null && !loading);
        rows.removeAllViews();
        if (loading) { status.setText("读取应用策略…"); return; }
        if (config == null) { status.setText("POLICY_UNAVAILABLE：当前没有允许的应用。"); return; }
        updateCount();
        for (var app : apps) {
            if (matches(app.name(), app.pkg())) row(app.pkg(), app.name(), app.identity());
        }
        for (var saved : config.entries().entrySet()) {
            if (matches("", saved.getKey()) && apps.stream().noneMatch(app -> app.pkg().equals(saved.getKey()))) {
                row(saved.getKey(), saved.getKey() + "\n当前不可用（禁用、卸载或启动入口不可访问）", saved.getValue());
            }
        }
    }

    private void updateCount() {
        status.setText(selected.isEmpty() ? "未选择，显示全部非系统应用" : "已选择 " + selected.size() + " 个应用");
    }

    private boolean matches(String name, String pkg) {
        return name.toLowerCase(Locale.ROOT).contains(filter) || pkg.toLowerCase(Locale.ROOT).contains(filter);
    }

    private void row(String pkg, String text, AppPolicy.Identity candidate) {
        var check = new CheckBox(this);
        check.setText(text);
        check.setTextColor(PhoneStyle.INK);
        check.setMinHeight(ui.dp(52));
        check.setPadding(ui.dp(8), ui.dp(4), ui.dp(10), ui.dp(4));
        check.setBackground(ui.fill(PhoneStyle.CARD, 12));
        var stored = selected.get(pkg);
        boolean matches = candidate.equals(stored);
        if (!matches && stored != null) {
            matches = apps.stream().anyMatch(app -> app.pkg().equals(pkg) && AppPolicy.allows(config, app));
        }
        check.setChecked(matches);
        check.setOnCheckedChangeListener((v, value) -> {
            if (value) selected.put(pkg, candidate);
            else selected.remove(pkg);
            updateCount();
        });
        ui.add(rows, check, 6);
    }

    @Override protected void onDestroy() {
        unregisterReceiver(changes);
        worker.shutdown();
        super.onDestroy();
    }
}
