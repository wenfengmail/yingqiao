package dev.mobiledesktop.phone;

import java.util.Map;
import java.util.Set;

final class AppPolicy {
    enum Mode { ALL_NON_SYSTEM, ALLOWLIST }
    record Identity(long installedAt, Set<String> signers) {
        Identity {
            signers = Set.copyOf(signers);
            if (installedAt <= 0 || signers.isEmpty()) throw new IllegalArgumentException("Invalid identity");
        }
    }
    record App(String pkg, String name, boolean system, boolean helper, boolean enabled,
               Identity identity, Set<String> signingHistory) {}
    record Config(Mode mode, long revision, Map<String, Identity> entries) {
        Config {
            entries = Map.copyOf(entries);
            if (mode == null || revision < 0 || (mode == Mode.ALL_NON_SYSTEM && !entries.isEmpty())) {
                throw new IllegalArgumentException("Invalid policy");
            }
        }
    }
    static final Config DEFAULT = new Config(Mode.ALL_NON_SYSTEM, 0, Map.of());

    static boolean eligible(App app) {
        return app != null && !app.system() && !app.helper() && app.enabled() && app.identity() != null;
    }

    static boolean allows(Config policy, App app) {
        if (policy == null || !eligible(app)) return false;
        if (policy.mode() == Mode.ALL_NON_SYSTEM) return true;
        Identity saved = policy.entries().get(app.pkg());
        if (saved == null || saved.installedAt() != app.identity().installedAt()) return false;
        var current = app.identity().signers();
        return saved.signers().equals(current) || (current.size() == 1 && saved.signers().size() == 1
                && app.signingHistory().containsAll(saved.signers()));
    }
}
