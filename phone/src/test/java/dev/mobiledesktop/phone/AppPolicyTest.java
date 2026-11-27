package dev.mobiledesktop.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Map;
import java.util.Set;

public final class AppPolicyTest {
    private static final String PKG = "test.desktop.sample";
    private static final String OLD = "a".repeat(64), NEW = "b".repeat(64), FOREIGN = "c".repeat(64);
    private static final AppPolicy.Identity ORIGINAL = new AppPolicy.Identity(1, Set.of(OLD));
    private static final AppPolicy.Config ALLOW = new AppPolicy.Config(AppPolicy.Mode.ALLOWLIST, 1, Map.of(PKG, ORIGINAL));

    private AppPolicy.App app(AppPolicy.Identity identity, String... history) {
        return new AppPolicy.App(PKG, "Sample", false, false, true, identity, Set.of(history));
    }

    @Test public void savingEmptyListDoesNotRestoreDefault() throws Exception {
        var empty = PolicyStore.decode("""
            {"schema":1,"mode":"ALLOWLIST","revision":2,"entries":[]}
            """);
        var reset = PolicyStore.decode("""
            {"schema":1,"mode":"ALL_NON_SYSTEM","revision":3,"entries":[]}
            """);
        assertFalse(AppPolicy.allows(empty, app(ORIGINAL, OLD)));
        assertTrue(AppPolicy.allows(reset, app(ORIGINAL, OLD)));
        assertEquals(3L, reset.revision());
    }

    @Test public void systemAndAuxiliaryPackagesRemainBlockedEvenIfListed() {
        assertFalse(AppPolicy.allows(ALLOW, new AppPolicy.App(PKG, "System", true, false, true, ORIGINAL, Set.of(OLD))));
        assertFalse(AppPolicy.allows(ALLOW, new AppPolicy.App(PKG, "Helper", false, true, true, ORIGINAL, Set.of(OLD))));
        assertFalse(AppPolicy.allows(ALLOW, new AppPolicy.App(PKG, "Disabled", false, false, false, ORIGINAL, Set.of(OLD))));
        assertFalse(AppPolicy.allows(ALLOW, null));
    }

    @Test public void updatePreservesConsentButReinstallDoesNot() {
        assertTrue(AppPolicy.allows(ALLOW, app(new AppPolicy.Identity(1, Set.of(NEW)), OLD, NEW)));
        assertFalse(AppPolicy.allows(ALLOW, app(new AppPolicy.Identity(2, Set.of(OLD)), OLD)));
        assertFalse(AppPolicy.allows(ALLOW, app(new AppPolicy.Identity(1, Set.of(FOREIGN)), FOREIGN)));
    }

    @Test public void multipleSignersCannotBeAuthorizedBySingleSignerHistory() {
        var identity = new AppPolicy.Identity(1, Set.of(OLD, NEW));
        assertFalse(AppPolicy.allows(ALLOW, app(identity, OLD, NEW)));
        var explicitlyAllowed = new AppPolicy.Config(AppPolicy.Mode.ALLOWLIST, 1, Map.of(PKG, identity));
        assertTrue(AppPolicy.allows(explicitlyAllowed, app(identity)));
        assertFalse(AppPolicy.allows(explicitlyAllowed, app(new AppPolicy.Identity(1, Set.of(OLD, FOREIGN)))));
    }

    @Test public void malformedPolicyNeverBecomesOpenPolicy() {
        for (String source : new String[] {
            "",
            "{\"schema\":1,\"mode\":\"ALLOWLIST\",\"revision\":2,\"entries\":[",
            "{\"schema\":1,\"mode\":\"ALL_NON_SYSTEM\",\"revision\":2,\"entries\":[]}garbage",
            "{\"schema\":2,\"mode\":\"ALL_NON_SYSTEM\",\"revision\":2,\"entries\":[]}",
            "{\"schema\":1,\"mode\":\"ALL_NON_SYSTEM\",\"revision\":\"2\",\"entries\":[]}",
            "{\"schema\":1,\"mode\":\"ALL_NON_SYSTEM\",\"revision\":-1,\"entries\":[]}"
        }) assertThrows(Exception.class, () -> PolicyStore.decode(source));
        assertFalse(AppPolicy.allows(null, app(ORIGINAL, OLD)));
    }
}
