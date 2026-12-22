package com.bydhud.app

// Display data only. Do not call composeSnapshot(), the app scanner or the log store for a tour.
internal fun guideSnapshot(language: Language, dark: Boolean, step: GuideStep): MainActivity.ComposeSnapshot {
    val maps = "app.revanced.android.apps.maps"
    val navigator = MainActivity.ComposeAppRow(
        "Google Maps", maps, listOf(MainActivity.ComposePackageVersion(maps, "")),
        true, true, true, true, true, true, false, false, false, true, false, maps, 100
    )
    val waze = MainActivity.ComposeNavigatorPatchRow(
        "waze", "Waze", "com.waze", "", true, false, "", "",
        NavigatorPatchStore.NOT_CHECKED, "", "", "", "", "", true
    )
    val assets = NavigatorAssetManager.catalog().map {
        NavigatorAssetManager.AssetSnapshot(it, language.code, NavigatorAssetManager.NOT_DOWNLOADED,
            "", "", false, false)
    }
    val day = MainActivity.ComposeStorageDay("20261016", "16.10.2026", 2, 8L * 1024 * 1024, false, true, false)
    val mode = when (step.target) {
        "extended" -> HudCheckState.Mode.EXTENDED
        "shanghai" -> HudCheckState.Mode.SHANGHAI
        else -> HudCheckState.Mode.BASIC
    }
    val cyan = 0xFF41DBEE.toInt()
    return MainActivity.ComposeSnapshot(
        language.code, dark, true, true, false,
        // Navigation, ETA and speed
        true, true, 0, true, true, true, 0, true, true, 0, false, true,
        true, HudPrefs.ETA_OUTPUT_ALTERNATIVE, HudPrefs.ROUTE_METRICS_WHOLE_ROUTE,
        HudPrefs.ETA_OUTPUT_FIELD_STREET, HudPrefs.ETA_STREET_FORMAT_PREPEND, true,
        cyan, cyan, cyan, cyan, true, true, true,
        HudPrefs.SPEED_LIMIT_NATIVE, false, HudPrefs.SPEED_LIMIT_NATIVE_FALLBACK_MANEUVER, 0, 5, 0, 100, 100,
        HudMapSettings.defaults().withMode(HudMapSettings.EXPERIMENTAL), true,
        // A partial window keeps the geometry controls visible even if the user's profile is off.
        HudPrefs.DASHBOARD_MODE_PARTIAL, false, HudPrefs.DASHBOARD_FORMAT_NATIVE, 80, 90, 0, 100,
        DashboardWidgetState(shape = DashboardWidgetShape.Square, sizeDp = 48), true,
        emptyList(), emptyList(), 0L, false, -1,
        // Permissions, HUD Check and app list
        true, true, true, true, true, "", "", "idle", maps, "", "", "", false, false, "", "", "",
        HudCheckState().selectMode(mode), HudMapLiveState.STOPPED, "", "12:30:00", true, false, true, "",
        // Local examples only, no actions, queues or live calibration
        2, emptyList(), false, true, "", day.sessions, day.bytes, listOf(day),
        listOf(navigator), emptyList(), listOf(waze), assets, emptyList(), 0L, emptyList(),
        emptyMap(), 0L, emptySet(), HudMapProfileCalibrationState.stopped("")
    )
}
