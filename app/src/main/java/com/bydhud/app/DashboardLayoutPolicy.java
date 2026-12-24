package com.bydhud.app;

/** Maps the dashboard format settings to the vehicle commands behind them. */
final class DashboardLayoutPolicy {
    static final int NO_LAYOUT_COMMAND = 0;
    static final int AUTOCONTAINER_FULL = 16;
    static final int AUTOCONTAINER_MINI = 17;
    static final int AUTOCONTAINER_RELEASE = 18;
    static final int PROTOCOL_PARTIAL = 3;
    static final int PROTOCOL_FULL = 4;

    private DashboardLayoutPolicy() {
    }

    static boolean supportsDashboardMode(int dashboardMode) {
        int mode = HudPrefs.normalizeDashboardScreenMode(dashboardMode);
        return mode == HudPrefs.DASHBOARD_MODE_PARTIAL
                || mode == HudPrefs.DASHBOARD_MODE_FULL;
    }

    static int layoutCommand(int dashboardMode, int formatMethod) {
        int mode = HudPrefs.normalizeDashboardScreenMode(dashboardMode);
        int method = HudPrefs.normalizeDashboardFormatMethod(mode, formatMethod);
        if (method == HudPrefs.DASHBOARD_FORMAT_NO_SWITCHING) return NO_LAYOUT_COMMAND;
        boolean alternative = method == HudPrefs.DASHBOARD_FORMAT_ALTERNATIVE;
        if (mode == HudPrefs.DASHBOARD_MODE_FULL) {
            return alternative ? AUTOCONTAINER_FULL : PROTOCOL_FULL;
        }
        if (mode == HudPrefs.DASHBOARD_MODE_PARTIAL) {
            return alternative ? AUTOCONTAINER_MINI : PROTOCOL_PARTIAL;
        }
        return NO_LAYOUT_COMMAND;
    }

    /** What an app or a widget button asks for. {@code METHOD_NONE} leaves the mode to the driver. */
    static DashboardModeState.Need layoutNeed(int dashboardMode, int formatMethod, String owner) {
        int command = layoutCommand(dashboardMode, formatMethod);
        int kind = HudPrefs.normalizeDashboardScreenMode(dashboardMode)
                == HudPrefs.DASHBOARD_MODE_FULL ? DashboardModeState.FULL : DashboardModeState.PARTIAL;
        int method = command == NO_LAYOUT_COMMAND ? DashboardModeState.METHOD_NONE
                : isAutoContainerCommand(command) ? DashboardModeState.METHOD_CONTAINER
                        : DashboardModeState.METHOD_LAUNCHER;
        return new DashboardModeState.Need(kind, method, owner);
    }

    static boolean isAutoContainerCommand(int command) {
        return command == AUTOCONTAINER_FULL || command == AUTOCONTAINER_MINI;
    }
}
