package dev.mobiledesktop.phone;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;

import dev.mobiledesktop.link.Wire;

import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;

/** DNS-SD discovery is only an address hint; TLS checks the actual receiver key. */
final class TvDiscovery implements NsdManager.DiscoveryListener, AutoCloseable {
    record Device(String name, String host, String key) {}

    private final NsdManager nsd;
    private final Consumer<List<Device>> update;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<NsdServiceInfo> queue = new ArrayDeque<>();
    private final LinkedHashMap<String, Device> devices = new LinkedHashMap<>();
    private boolean closed, resolving;

    TvDiscovery(Context context, Consumer<List<Device>> update) {
        nsd = context.getSystemService(NsdManager.class);
        this.update = update;
    }

    void start() { nsd.discoverServices(Wire.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, this); }

    @Override public void onServiceFound(NsdServiceInfo info) {
        main.post(() -> {
            if (closed || queue.size() >= 64) return;
            queue.add(info);
            resolveNext();
        });
    }

    @Override public void onServiceLost(NsdServiceInfo info) {
        main.post(() -> {
            if (closed) return;
            queue.removeIf(item -> item.getServiceName().equals(info.getServiceName()));
            if (devices.remove(info.getServiceName()) != null) update.accept(List.copyOf(devices.values()));
        });
    }

    @SuppressWarnings("deprecation")
    private void resolveNext() {
        if (closed || resolving || queue.isEmpty()) return;
        resolving = true;
        nsd.resolveService(queue.remove(), new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo info, int error) { main.post(() -> finish(null)); }
            @Override public void onServiceResolved(NsdServiceInfo info) { main.post(() -> finish(info)); }
        });
    }

    private void finish(NsdServiceInfo info) {
        resolving = false;
        if (closed) return;
        if (info != null && info.getPort() == Wire.PORT) {
            byte[] raw = info.getAttributes().get("id");
            if (raw != null && raw.length == 27) {
                String id = new String(raw, StandardCharsets.US_ASCII);
                if (id.matches("[A-Za-z0-9_-]{27}")) {
                    for (var address : info.getHostAddresses()) {
                        if (!(address instanceof Inet4Address) || address.isLoopbackAddress()
                                || address.isAnyLocalAddress()) continue;
                        String cleanName = info.getServiceName().replaceAll("[\\p{Cc}\\p{Cf}]", "");
                        devices.put(info.getServiceName(), new Device(cleanName, address.getHostAddress(), id));
                        update.accept(List.copyOf(devices.values()));
                        break;
                    }
                }
            }
        }
        resolveNext();
    }

    @Override public void onDiscoveryStarted(String type) {}
    @Override public void onDiscoveryStopped(String type) {}
    @Override public void onStopDiscoveryFailed(String type, int error) {}
    @Override public void onStartDiscoveryFailed(String type, int error) {
        main.post(() -> { if (!closed) update.accept(List.of()); });
    }

    @Override public void close() {
        closed = true;
        queue.clear();
        try { nsd.stopServiceDiscovery(this); } catch (IllegalArgumentException ignored) {}
    }
}
