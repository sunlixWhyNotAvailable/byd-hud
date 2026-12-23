package com.bydhud.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class BackgroundAdbRepairTest {
    @Test public void grantedBackgroundRepairSkipsTransportWithoutShellRebind() {
        for (NavPermissionRuntimeProbe.BindingState binding : NavPermissionRuntimeProbe.BindingState.values()) {
            assertFalse(LocalAdbBridge.backgroundRepairNeedsAdb(
                    LocalAdbBridge.AuthorizationPromptMode.NEVER, true, true, binding));
        }
        assertFalse(LocalAdbBridge.backgroundRepairNeedsAdb(LocalAdbBridge.AuthorizationPromptMode.NEVER,
                true, false, NavPermissionRuntimeProbe.BindingState.BOUND));
        assertFalse(LocalAdbBridge.backgroundRepairNeedsAdb(LocalAdbBridge.AuthorizationPromptMode.NEVER,
                true, false, NavPermissionRuntimeProbe.BindingState.UNKNOWN));
    }

    @Test public void missingGrantsAndConfirmedUnboundKeepBackgroundRepair() {
        for (NavPermissionRuntimeProbe.BindingState binding : NavPermissionRuntimeProbe.BindingState.values()) {
            for (boolean connected : new boolean[]{false, true}) {
                assertTrue(LocalAdbBridge.backgroundRepairNeedsAdb(
                        LocalAdbBridge.AuthorizationPromptMode.NEVER, false, connected, binding));
            }
        }
        assertTrue(LocalAdbBridge.backgroundRepairNeedsAdb(LocalAdbBridge.AuthorizationPromptMode.NEVER,
                true, false, NavPermissionRuntimeProbe.BindingState.NOT_BOUND));
    }

    @Test public void initialAndManualAuthorizationNeverUseBackgroundSkip() {
        for (LocalAdbBridge.AuthorizationPromptMode mode : new LocalAdbBridge.AuthorizationPromptMode[]{
                LocalAdbBridge.AuthorizationPromptMode.AUTO_ONCE, LocalAdbBridge.AuthorizationPromptMode.FORCE}) {
            for (boolean granted : new boolean[]{false, true}) {
                for (boolean connected : new boolean[]{false, true}) {
                    for (NavPermissionRuntimeProbe.BindingState binding : NavPermissionRuntimeProbe.BindingState.values()) {
                        assertTrue(LocalAdbBridge.backgroundRepairNeedsAdb(mode, granted, connected, binding));
                    }
                }
            }
        }
    }

    @Test public void onlyLostAccessibilityEntryGetsBoundedRetries() {
        long[] expected = {3_000L, 10_000L, 30_000L, -1L};
        for (LocalAdbBridge.Result.Code code : LocalAdbBridge.Result.Code.values()) {
            boolean retried = code == LocalAdbBridge.Result.Code.PARTIAL
                    || code == LocalAdbBridge.Result.Code.FAILED;
            for (int retry = 0; retry < expected.length; retry++) {
                assertEquals(retried ? expected[retry] : -1L,
                        NavRuntimePermissionRepair.accessibilityRetryDelay(code, false, retry));
                assertEquals(-1L, NavRuntimePermissionRepair.accessibilityRetryDelay(code, true, retry));
            }
        }
    }
}
