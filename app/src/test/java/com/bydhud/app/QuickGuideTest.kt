package com.bydhud.app

import org.junit.Assert.*
import org.junit.Test

class QuickGuideTest {
    @Test fun invitationRequiresAnInitialVersionAndAnUnreplacedPackage() {
        val initial = HudRuntimeUpgradeGuard.VersionStartDecision.INITIALIZE
        assertEquals(initial, HudRuntimeUpgradeGuard.versionStartDecision(0, 138))
        assertNotEquals(initial, HudRuntimeUpgradeGuard.versionStartDecision(137, 138))
        assertNotEquals(initial, HudRuntimeUpgradeGuard.versionStartDecision(138, 138))
        assertTrue(HudRuntimeUpgradeGuard.isFreshInstall(100L, 100L))
        assertFalse(HudRuntimeUpgradeGuard.isFreshInstall(100L, 200L))
        assertFalse(HudRuntimeUpgradeGuard.isFreshInstall(0L, 0L))
    }

    @Test fun invitationWaitsForTheEndOfTheAuthorizationCycleAndForegroundFocus() {
        for (state in AdbAuthorizationUiPolicy.AutoState.values()) {
            fun eligible(focus: Boolean = true, flow: String = "", busy: Boolean = false) =
                AdbAuthorizationUiPolicy.canRequestOverlay(state, true, true, focus, flow, busy)
            assertEquals(state == AdbAuthorizationUiPolicy.AutoState.AUTHORIZED ||
                state == AdbAuthorizationUiPolicy.AutoState.FAILED, eligible())
            assertFalse(eligible(focus = false))
            assertFalse(eligible(flow = "setup"))
            assertFalse(eligible(flow = "overlay-permission"))
            assertFalse(eligible(busy = true))
        }
    }

    @Test fun localizedToursHaveTheSameTargetsAndSearchableTopics() {
        val expected = guideCatalog(runtimeCopy(Language.Ua)).map { it.targets }
        for (language in Language.entries) {
            val steps = guideCatalog(runtimeCopy(language))
            assertEquals(53, steps.map { it.target }.distinct().size)
            assertEquals(expected, steps.map { it.targets })
            assertEquals(17, steps.groupBy { it.group }.size)
            assertEquals(OptionsSectionKey.entries.map { it.id }, steps.mapNotNull { it.section }.distinct())
            for (step in steps) {
                assertEquals(step.tab == RuntimeTab.Options, step.section != null)
                assertTrue(step.title.isNotBlank() && step.explanation.isNotBlank())
                assertTrue(step in steps.matching(step.title))
                assertTrue(GuideFocus(step).anchors.containsAll(step.targets))
            }
            val matches = steps.matching("  hud   GooGle   ")
            assertTrue(matches.any { it.target == "toggle-app.revanced.android.apps.maps" })
            assertTrue(steps.matching("xyz-no-such-topic").isEmpty())
        }
    }

    @Test fun fullTourIsReversibleAndOneTopicStopsImmediately() {
        val steps = guideCatalog(runtimeCopy(Language.En))
        var tour = GuideTour(steps)
        assertSame(tour, tour.previous())
        for (step in steps) {
            assertSame(step, tour.current)
            val single = GuideTour(listOf(step))
            assertTrue(single.singleTopic && single.first && single.last)
            assertNull(single.next())
            if (!tour.last) {
                tour = requireNotNull(tour.next())
                assertSame(step, tour.previous().current)
            }
        }
        assertNull(tour.next())
    }

    @Test fun demonstrationCoversConditionalRowsAndUsesIdleTestModes() {
        for (step in guideCatalog(runtimeCopy(Language.En))) {
            val data = guideSnapshot(Language.En, true, step)
            assertFalse(data.hudCheck.running || data.mapProfileCalibration.running || data.mapLive.running)
            when (step.tab) {
                RuntimeTab.Apps -> when {
                    step.target == "versions" -> assertTrue(data.navigatorAssets.isNotEmpty())
                    step.target.startsWith("transfer-") || step.target.startsWith("toggle-") ->
                        assertEquals(step.target.substringAfter('-'), data.supportedApps.single().packageName)
                }
                RuntimeTab.Options -> when (step.section) {
                    "dashboard-window-profile" -> assertEquals(HudPrefs.DASHBOARD_MODE_PARTIAL, data.dashboardScreenMode)
                    "dashboard-widget" -> assertTrue(data.dashboardWidgetState.enabled)
                    "map-display" -> assertEquals(HudMapSettings.EXPERIMENTAL, data.mapSettings.mode)
                    "speed-limit" -> assertEquals(HudPrefs.SPEED_LIMIT_NATIVE, data.speedLimitMode)
                    "route-eta" -> assertEquals(HudPrefs.ETA_OUTPUT_ALTERNATIVE, data.etaOutputMode)
                    "maneuver-traffic-light" -> assertTrue(step.targets.all { it.substringAfter("traffic-light-") in trafficLightSettingsRowKeys(3) })
                }
                RuntimeTab.Storage -> assertTrue(data.storageCacheAvailable && data.storageDays.isNotEmpty())
                RuntimeTab.Patch -> assertEquals(step.target, "patch-" + data.patchRows.single().packageName)
                RuntimeTab.HudCheck -> assertEquals(step.target, data.hudCheck.mode.name.lowercase())
            }
        }
    }

    @Test fun bannerResumesOnlyOnceWhenTheLastGuideCloses() {
        val hold = MailBannerHold()
        val first = Any()
        val second = Any()
        assertFalse(hold.active)
        assertTrue(hold.open(first))
        assertTrue(hold.active)
        assertFalse(hold.open(second))
        assertFalse(hold.close(first))
        assertTrue(hold.active)
        assertTrue(hold.close(second))
        assertFalse(hold.active)
        assertFalse(hold.close(second))
    }
}
