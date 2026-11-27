package dev.mobiledesktop.phone;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.graphics.Bitmap;
import android.graphics.Canvas;

import dev.mobiledesktop.link.Wire;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

final class AppCatalog {
    private static final Set<String> HELPERS = Set.of("dev.mobiledesktop.phone",
            "dev.mobiledesktop.probea", "dev.mobiledesktop.probeb", "moe.shizuku.privileged.api");

    record Target(AppPolicy.App app, ComponentName component) {}

    static List<AppPolicy.App> read(PackageManager pm) throws Exception {
        return targets(pm, null).stream().map(Target::app).toList();
    }

    static Wire.App forTv(PackageManager pm, Target target) {
        String name = target.app().name().replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        if (name.isEmpty()) name = target.app().pkg();
        name = name.substring(0, name.offsetByCodePoints(0, Math.min(name.codePointCount(0, name.length()), 64)));
        try {
            var icon = pm.getActivityIcon(target.component());
            var bitmap = Bitmap.createBitmap(Wire.ICON_SIZE, Wire.ICON_SIZE, Bitmap.Config.ARGB_8888);
            var out = new java.io.ByteArrayOutputStream();
            try {
                icon.setBounds(0, 0, Wire.ICON_SIZE, Wire.ICON_SIZE);
                icon.draw(new Canvas(bitmap));
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) && out.size() <= Wire.MAX_ICON) {
                    return new Wire.App(name, out.toByteArray());
                }
            } finally { bitmap.recycle(); }
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
        return new Wire.App(name, new byte[0]);
    }

    static List<Target> targets(PackageManager pm, String pkg) throws Exception {
        var intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg);
        var launchers = pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0));
        var seen = new HashSet<String>();
        var apps = new ArrayList<Target>();
        for (var row : launchers) {
            var activity = row.activityInfo;
            if (activity == null || !activity.exported || !activity.enabled || !activity.applicationInfo.enabled
                    || activity.permission != null || !seen.add(activity.packageName)) continue;
            try {
                var info = pm.getPackageInfo(activity.packageName,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
                int flags = activity.applicationInfo.flags;
                boolean system = (flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
                boolean helper = HELPERS.contains(activity.packageName);
                if (system || helper || info.signingInfo == null) continue;
                var signers = digests(info.signingInfo.getApkContentsSigners());
                var history = info.signingInfo.hasMultipleSigners()
                        ? Set.<String>of() : digests(info.signingInfo.getSigningCertificateHistory());
                var identity = new AppPolicy.Identity(info.firstInstallTime, signers);
                apps.add(new Target(new AppPolicy.App(activity.packageName,
                        activity.applicationInfo.loadLabel(pm).toString(), system, helper, true, identity, history),
                        new ComponentName(activity.packageName, activity.name)));
            } catch (PackageManager.NameNotFoundException ignored) {
                // Removed between enumeration and resolution.
            }
        }
        apps.sort(Comparator.comparing((Target target) -> target.app().name(), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(target -> target.app().pkg()));
        return List.copyOf(apps);
    }

    private static Set<String> digests(Signature[] signatures) throws Exception {
        var result = new HashSet<String>();
        if (signatures != null) {
            var digest = MessageDigest.getInstance("SHA-256");
            for (Signature signature : signatures) {
                result.add(HexFormat.of().formatHex(digest.digest(signature.toByteArray())));
            }
        }
        return result;
    }
}
