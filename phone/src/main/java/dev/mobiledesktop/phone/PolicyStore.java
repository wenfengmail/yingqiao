package dev.mobiledesktop.phone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.IOException;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

public final class PolicyStore extends BroadcastReceiver {
    private static final int MAX_BYTES = 1024 * 1024;
    private static AtomicFile file(Context context) {
        return new AtomicFile(new File(context.getFilesDir(), "app-policy.json"));
    }

    static synchronized AppPolicy.Config load(Context context) throws Exception {
        var file = file(context);
        try (var in = file.openRead()) {
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException("Policy is too large");
            return decode(new String(bytes, StandardCharsets.UTF_8));
        } catch (FileNotFoundException e) {
            if (Files.notExists(file.getBaseFile().toPath())) return AppPolicy.DEFAULT;
            throw e;
        }
    }

    static AppPolicy.Config decode(String source) throws Exception {
        var tokens = new JSONTokener(source);
        if (!(tokens.nextValue() instanceof JSONObject root) || tokens.nextClean() != 0
                || !Integer.valueOf(1).equals(root.get("schema"))) {
            throw new IllegalStateException("Unsupported policy");
        }
        Map<String, AppPolicy.Identity> entries = new HashMap<>();
        JSONArray rows = root.getJSONArray("entries");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String pkg = row.getString("package");
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
                throw new IllegalStateException("Invalid package");
            }
            var signatures = row.getJSONArray("signers");
            var signers = new HashSet<String>();
            for (int s = 0; s < signatures.length(); s++) {
                String digest = signatures.getString(s);
                if (!digest.matches("[0-9a-f]{64}") || !signers.add(digest)) {
                    throw new IllegalStateException("Invalid signer");
                }
            }
            if (entries.put(pkg, new AppPolicy.Identity(integer(row, "installedAt"), signers)) != null) {
                throw new IllegalStateException("Duplicate app");
            }
        }
        return new AppPolicy.Config(AppPolicy.Mode.valueOf(root.getString("mode")), integer(root, "revision"), entries);
    }

    private static long integer(JSONObject object, String key) throws Exception {
        Object value = object.get(key);
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalStateException("Invalid number");
        return ((Number) value).longValue();
    }

    static synchronized void save(Context context, long expectedRevision, AppPolicy.Mode mode,
                                  Map<String, AppPolicy.Identity> entries) throws Exception {
        long previousRevision = load(context).revision();
        if (previousRevision != expectedRevision) throw new IllegalStateException("STALE_POLICY");
        var config = new AppPolicy.Config(mode, Math.addExact(previousRevision, 1), entries);
        var bytes = encode(config).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("Policy is too large");
        var file = file(context);
        FileOutputStream out = file.startWrite();
        try {
            out.write(bytes);
            out.getFD().sync();
            file.finishWrite(out);
        } catch (Exception e) {
            file.failWrite(out);
            throw e;
        }
        if (!config.equals(load(context))) throw new IllegalStateException("Policy write not confirmed");
    }

    static String encode(AppPolicy.Config config) throws Exception {
        var rows = new JSONArray();
        for (var item : config.entries().entrySet()) {
            var identity = item.getValue();
            rows.put(new JSONObject().put("package", item.getKey()).put("installedAt", identity.installedAt())
                    .put("signers", new JSONArray(identity.signers())));
        }
        return new JSONObject().put("schema", 1).put("mode", config.mode().name())
                .put("revision", config.revision()).put("entries", rows).toString();
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(intent.getAction()) || intent.getData() == null) return;
        String pkg = intent.getData().getSchemeSpecificPart();
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                synchronized (PolicyStore.class) {
                    var current = load(context);
                    if (!current.entries().containsKey(pkg)) return;
                    var remaining = new HashMap<>(current.entries());
                    remaining.remove(pkg);
                    save(context, current.revision(), AppPolicy.Mode.ALLOWLIST, remaining);
                }
            } catch (Exception e) {
                Log.w("MobileDesktop", "POLICY_UNAVAILABLE while processing a package removal");
            } finally {
                result.finish();
            }
        }, "policy-removal").start();
    }
}
