package dev.mobiledesktop.phone;

import android.util.Log;

/** Settings used only during casting, with compare-before-restore semantics. */
final class CastDeviceControls {
    private static final String GESTURES = "enable_three_gesture";
    private String previousGestures;
    private final java.util.Set<String> sensorOverrides = new java.util.HashSet<>();

    void protectPad(boolean protect) {
        if (!GateTasks.HYPEROS_HOUJI) return;
        try {
            if (protect && previousGestures == null) {
                String current = gestureSetting("get");
                // HyperOS enables these shortcuts by default when the setting is absent.
                if ("1".equals(current) || "null".equals(current)) {
                    previousGestures = current;
                    gestureSetting("put", "0");
                    if (!"0".equals(gestureSetting("get"))) throw new IllegalStateException("GESTURE_SETTING_NOT_APPLIED");
                }
            } else if (!protect && previousGestures != null) {
                if ("0".equals(gestureSetting("get"))) {
                    if ("null".equals(previousGestures)) gestureSetting("delete");
                    else gestureSetting("put", previousGestures);
                }
                previousGestures = null;
            }
        } catch (Exception e) {
            Log.w("MobileDesktop", "PAD_GESTURE_GUARD " + e.getMessage());
        }
    }

    private static String gestureSetting(String command, String... values) throws Exception {
        if (values.length == 0) return GateTasks.shell("GESTURE_SETTING", 2,
                "/system/bin/settings", "--user", "0", command, "system", GESTURES);
        return GateTasks.shell("GESTURE_SETTING", 2,
                "/system/bin/settings", "--user", "0", command, "system", GESTURES, values[0]);
    }

    void isolateMotion(String pkg, boolean isolate) {
        if (!pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) return;
        try {
            if (isolate && !sensorOverrides.contains(pkg)) {
                sensor("set-uid-state", pkg, "idle");
                sensorOverrides.add(pkg);
            } else if (!isolate && sensorOverrides.contains(pkg)) {
                sensor("reset-uid-state", pkg);
                sensorOverrides.remove(pkg);
            }
        } catch (Exception e) {
            Log.w("MobileDesktop", "CAST_SENSOR_STATE " + e.getMessage());
        }
    }

    private static String sensor(String operation, String pkg, String... args) throws Exception {
        return args.length == 0
                ? GateTasks.shell("CAST_SENSOR", 2, "/system/bin/cmd", "sensorservice", operation, pkg)
                : GateTasks.shell("CAST_SENSOR", 2, "/system/bin/cmd", "sensorservice", operation, pkg, args[0]);
    }

    void close() {
        protectPad(false);
        for (String pkg : java.util.List.copyOf(sensorOverrides)) isolateMotion(pkg, false);
    }
}
