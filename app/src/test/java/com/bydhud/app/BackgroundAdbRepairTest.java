package com.bydhud.app;

import org.junit.Test;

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
}
