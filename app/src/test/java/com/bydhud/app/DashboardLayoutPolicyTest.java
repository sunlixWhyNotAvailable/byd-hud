package com.bydhud.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class DashboardLayoutPolicyTest {
    private static void assertNeed(int kind, int method, int dashboardMode, int formatMethod) {
        DashboardModeState.Need need =
                DashboardLayoutPolicy.layoutNeed(dashboardMode, formatMethod, "com.waze");
        assertEquals(kind, need.kind);
        assertEquals(method, need.method);
        assertEquals("com.waze", need.owner);
    }

    @Test public void eachFormatMethodSelectsItsOwnLayer() {
        assertNeed(DashboardModeState.PARTIAL, DashboardModeState.METHOD_CONTAINER,
                HudPrefs.DASHBOARD_MODE_PARTIAL, HudPrefs.DASHBOARD_FORMAT_ALTERNATIVE);
        assertNeed(DashboardModeState.PARTIAL, DashboardModeState.METHOD_LAUNCHER,
                HudPrefs.DASHBOARD_MODE_PARTIAL, HudPrefs.DASHBOARD_FORMAT_NATIVE);
        assertNeed(DashboardModeState.FULL, DashboardModeState.METHOD_CONTAINER,
                HudPrefs.DASHBOARD_MODE_FULL, HudPrefs.DASHBOARD_FORMAT_ALTERNATIVE);
        assertNeed(DashboardModeState.FULL, DashboardModeState.METHOD_LAUNCHER,
                HudPrefs.DASHBOARD_MODE_FULL, HudPrefs.DASHBOARD_FORMAT_NATIVE);
    }

    @Test public void partialWithoutSwitchingReleasesOldOwnershipButDoesNotSelectOemLayout() {
        DashboardModeState.Need need = DashboardLayoutPolicy.layoutNeed(
                HudPrefs.DASHBOARD_MODE_PARTIAL, HudPrefs.DASHBOARD_FORMAT_NO_SWITCHING, "com.waze");
        assertEquals(DashboardModeState.METHOD_NONE, need.method);
        // Full has no such option, and an unknown value falls back to the default method.
        assertNeed(DashboardModeState.FULL, DashboardModeState.METHOD_LAUNCHER,
                HudPrefs.DASHBOARD_MODE_FULL, HudPrefs.DASHBOARD_FORMAT_NO_SWITCHING);
        assertNeed(DashboardModeState.PARTIAL, DashboardModeState.METHOD_CONTAINER,
                HudPrefs.DASHBOARD_MODE_PARTIAL, -1);
    }
}
