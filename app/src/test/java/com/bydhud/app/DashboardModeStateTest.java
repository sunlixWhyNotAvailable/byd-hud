package com.bydhud.app;

import static com.bydhud.app.DashboardModeState.ACT;
import static com.bydhud.app.DashboardModeState.ALREADY_FULL;
import static com.bydhud.app.DashboardModeState.FULL;
import static com.bydhud.app.DashboardModeState.METHOD_CONTAINER;
import static com.bydhud.app.DashboardModeState.METHOD_LAUNCHER;
import static com.bydhud.app.DashboardModeState.METHOD_NONE;
import static com.bydhud.app.DashboardModeState.NONE;
import static com.bydhud.app.DashboardModeState.OFF;
import static com.bydhud.app.DashboardModeState.PARTIAL;
import static com.bydhud.app.DashboardModeState.TAKEN;
import static com.bydhud.app.DashboardModeState.TBT;
import static com.bydhud.app.DashboardModeState.WAIT;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class DashboardModeStateTest {
    private static final String WAZE = "com.waze";
    private static final DashboardModeState.Need ROUTE = need(TBT, METHOD_LAUNCHER, WAZE);
    private static final DashboardModeState.Need NOTHING = need(NONE, METHOD_NONE, "");
    private static final DashboardModeState.Need PARTIAL_CONTAINER = need(PARTIAL, METHOD_CONTAINER, WAZE);
    private static final DashboardModeState.Need FULL_CONTAINER = need(FULL, METHOD_CONTAINER, WAZE);

    private static DashboardModeState.Need need(int kind, int method, String owner) {
        return new DashboardModeState.Need(kind, method, owner);
    }

    /** Requests a need without Extend and reports every command as accepted. */
    private static DashboardModeState applied(DashboardModeState.Need... needs) {
        DashboardModeState state = new DashboardModeState();
        for (DashboardModeState.Need need : needs) run(state, state.onNoDecision(state.setNeed(need)));
        return state;
    }

    private static void run(DashboardModeState state, int[] operations) {
        for (int operation : operations) ops(state.onOperation(operation, true));
    }

    private static void ops(int[] actual, int... expected) {
        assertArrayEquals(expected, actual);
    }

    @Test public void withoutExtendKeepsTodaysSequences() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onNoDecision(state.setNeed(ROUTE)), 2);

        state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(ROUTE)), 18, 1, 2);

        state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(need(FULL, METHOD_LAUNCHER, WAZE))), 18, 4);
    }

    @Test public void widgetButtonsKeepTodaysSequences() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onNoDecision(state.setNeed(need(TBT, METHOD_LAUNCHER, ""))), 1, 2);
        state = new DashboardModeState();
        ops(state.onNoDecision(state.setNeed(need(OFF, METHOD_LAUNCHER, ""))), 1);
        run(state, new int[]{1});
        assertEquals(NONE, state.need().kind);
        state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(need(PARTIAL, METHOD_NONE, WAZE))), 18);
        assertEquals(NONE, state.need().kind);
    }

    @Test public void returnsTheCardWithBothCommands() {
        DashboardModeState state = applied(ROUTE);
        ops(state.onShown(1, 1, true, 16));
        ops(state.onReleased(1, 2, 0, 1), 1, 2);
    }

    @Test public void returnsTheCardAfterASecondCamera() {
        for (int[] second : new int[][]{{4, 4, 2}, {1, 4, 1}}) {
            DashboardModeState state = applied(ROUTE);
            state.onShown(1, 1, true, 4);
            ops(state.onReleased(1, 2, 4, 1), 1, 2);
            state.onOperation(1, true);
            state.onShown(2, 1, true, 4);
            ops(state.onReleased(2, second[0], second[1], second[2]), 1, 2);
            assertEquals(TBT, state.need().kind);
        }
    }

    @Test public void leavesTheCardAfterACameraThatChangedNothing() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, false, 0);
        ops(state.onReleased(1, 0, 0, 2));
    }

    @Test public void restoresPartialWithoutAnOffStep() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onShown(1, 1, true, 16);
        ops(state.onReleased(1, 2, 16, 1), 17);
        assertEquals(16, state.held().container);
    }

    @Test public void keepsFullLeftByExtend() {
        for (int remaining : new int[]{16, 4}) {
            DashboardModeState state = applied(need(FULL, METHOD_LAUNCHER, WAZE));
            state.onShown(1, 1, true, remaining);
            // An unknown initial mode never counts as the driver's own choice.
            ops(state.onReleased(1, 0, remaining, 1));
            assertEquals(FULL, state.need().kind);
        }
        DashboardModeState state = applied(FULL_CONTAINER);
        state.onShown(1, 1, true, 16);
        ops(state.onReleased(1, 1, 16, 1));
        assertEquals(16, state.held().container);
    }

    @Test public void respectsAModeTheDriverChose() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 4);
        ops(state.onReleased(1, 1, 4, 1), 1);
        assertEquals(NONE, state.need().kind);

        state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        ops(state.onReleased(1, 1, 0, 1));
        assertEquals(NONE, state.need().kind);
    }

    @Test public void appliesANeedMadeDuringTheShow() {
        DashboardModeState state = new DashboardModeState();
        state.onShown(1, 1, true, 16);
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onReleased(1, 1, 0, 1), 1, 2);
    }

    @Test public void keepsBothCommandsWhenTheReleaseOvertakesTheDecision() {
        DashboardModeState state = new DashboardModeState();
        state.onShown(1, 1, true, 16);
        long seq = state.setNeed(ROUTE);
        ops(state.onReleased(1, 1, 0, 1));
        ops(state.onDecision(seq, ACT, 0), 1, 2);
    }

    @Test public void dropsTheCardWhenTheRouteEnds() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        assertTrue(state.endRoute());
        ops(state.onReleased(1, 2, 0, 1));
        assertEquals(NONE, state.need().kind);
    }

    @Test public void keepsTheButtonCardWhenTheRouteEnds() {
        DashboardModeState state = applied(need(TBT, METHOD_LAUNCHER, ""));
        assertFalse(state.endRoute());
        assertEquals(TBT, state.need().kind);
    }

    @Test public void usesOnlyTheLastNeed() {
        DashboardModeState state = new DashboardModeState();
        state.onShown(1, 1, true, 16);
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onDecision(state.setNeed(NOTHING), TAKEN, 16));
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onReleased(1, 1, 0, 1), 1, 2);
        run(state, new int[]{1, 2});
        ops(state.onReleased(1, 1, 0, 1));
    }

    @Test public void stopsBetweenCommandsWhenACameraAppears() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onDecision(state.setNeed(need(TBT, METHOD_LAUNCHER, "")), ACT, 0), 1, 2);
        assertTrue(state.mayContinue(1));
        state.onOperation(1, true);
        assertTrue(state.mayContinue(2));
        ops(state.onShown(1, 1, true, 16));
        assertFalse(state.mayContinue(2));
        ops(state.onReleased(1, 0, 0, 1), 1, 2);
        assertTrue(state.mayContinue(1));
        assertFalse(state.mayContinue(2));
    }

    @Test public void ignoresAnUnmanagedCameraWithoutOwnProjection() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onNoDecision(state.setNeed(ROUTE)), 2);
        state.onShown(1, 1, false, 0);
        assertTrue(state.mayContinue(2));

        state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(ROUTE)), 18, 1, 2);
        state.onShown(1, 1, false, 0);
        assertFalse(state.mayContinue(18));
    }

    @Test public void takesOverFullAndLaterReleasesIt() {
        DashboardModeState state = new DashboardModeState();
        state.onShown(1, 1, true, 16);
        ops(state.onDecision(state.setNeed(FULL_CONTAINER), ALREADY_FULL, 16));
        ops(state.onReleased(1, 1, 16, 1));
        ops(state.onDecision(state.setNeed(NOTHING), ACT, 0), 18);
    }

    @Test public void keepsItsFullWhenExtendOnlyDraws() {
        DashboardModeState state = applied(FULL_CONTAINER);
        state.onShown(1, 1, true, 0);
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onReleased(1, 1, 0, 2), 18, 1, 2);
    }

    @Test public void forgetsAProjectionTakenByExtend() {
        DashboardModeState state = applied(FULL_CONTAINER);
        state.onShown(1, 1, true, 0);
        ops(state.onDecision(state.setNeed(NOTHING), TAKEN, 16));
        assertEquals(0, state.held().container);
        ops(state.onShown(1, 1, true, 16));
        ops(state.onPeerLost(), 18);
    }

    @Test public void forgetsItsPartialUnderExtendsFull() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onShown(1, 1, true, 16);
        assertEquals(0, state.held().container);
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onReleased(1, 2, 0, 1), 1, 2);
    }

    @Test public void forgetsAPartialTakenByExtend() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        ops(state.onDecision(state.setNeed(NOTHING), TAKEN, 17));
        assertEquals(0, state.held().container);
        ops(state.onShown(1, 2, true, 17));
        ops(state.onPeerLost(), 18);
    }

    @Test public void keepsTheAppVisibleUntilTheDriverHidesIt() {
        DashboardModeState state = new DashboardModeState();
        assertFalse(state.appVisible());
        state.onAppWindow(true, false);
        assertTrue(state.appVisible());
        run(state, state.onNoDecision(state.setNeed(need(TBT, METHOD_LAUNCHER, ""))));
        assertFalse(state.appVisible());
        run(state, state.onNoDecision(state.setNeed(FULL_CONTAINER)));
        assertTrue(state.appVisible());
        ops(state.onNoDecision(state.setNeed(need(OFF, METHOD_LAUNCHER, ""))), 18);
        assertFalse(state.appVisible());
        assertEquals(NONE, state.need().kind);
        state.onAppWindow(true, false);
        assertTrue(state.appVisible());
        state.onAppWindow(false, false);
        assertFalse(state.appVisible());
    }

    @Test public void returnsTheCardWhenTheAppLeavesMidRoute() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onAppWindow(true, false);
        ops(state.onDecision(state.endApp(WAZE, ROUTE), ACT, 0), 18, 1, 2);
        assertFalse(state.appVisible());

        state = applied(PARTIAL_CONTAINER);
        state.onAppWindow(true, false);
        state.onShown(1, 1, true, 16);
        ops(state.onDecision(state.endApp(WAZE, ROUTE), WAIT, 0));
        ops(state.onReleased(1, 2, 0, 1), 1, 2);
    }

    @Test public void returnsTheCardAfterAnAppWithoutSwitching() {
        DashboardModeState state = new DashboardModeState();
        state.onAppWindow(true, false);
        ops(state.onDecision(state.endApp(WAZE, ROUTE), ACT, 0), 2);
    }

    @Test public void leavesTheDashboardAloneWhenAHiddenAppLeaves() {
        DashboardModeState state = new DashboardModeState();
        state.onAppWindow(true, false);
        run(state, state.onNoDecision(state.setNeed(need(OFF, METHOD_LAUNCHER, ""))));
        assertEquals(0, state.endApp(WAZE, ROUTE));
        assertEquals(NONE, state.need().kind);

        state = new DashboardModeState();
        state.onAppWindow(true, false);
        run(state, state.onNoDecision(state.setNeed(need(TBT, METHOD_LAUNCHER, ""))));
        assertEquals(0, state.endApp(WAZE, ROUTE));
        assertEquals(TBT, state.need().kind);
    }

    @Test public void releasesThePartialWithoutARoute() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onAppWindow(true, false);
        ops(state.onDecision(state.endApp(WAZE, null), ACT, 0), 18);
        assertEquals(NONE, state.need().kind);
    }

    @Test public void releasesItselfAfterAnUnmanagedCamera() {
        DashboardModeState state = applied(FULL_CONTAINER);
        state.onShown(1, 1, false, 0);
        ops(state.onDecision(state.setNeed(NOTHING), WAIT, 0));
        ops(state.onReleased(1, 1, 0, 2), 18);
    }

    @Test public void waitsForAMirrorEnabledAfterTheRoute() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onShown(1, 2, true, 16));
        ops(state.repeatNeed());
        ops(state.onReleased(1, 1, 0, 1), 1, 2);
    }

    @Test public void stopsWaitingWhenOnlyAnUnmanagedMirrorRemains() {
        DashboardModeState state = applied(FULL_CONTAINER);
        ops(state.onDecision(state.setNeed(NOTHING), WAIT, 0));
        ops(state.onShown(1, 2, false, 0), 18);
    }

    @Test public void repeatsTheRouteNeedWithoutANewNumber() {
        DashboardModeState state = new DashboardModeState();
        long seq = state.setNeed(ROUTE);
        run(state, state.onNoDecision(seq));
        ops(state.repeatNeed(), 2);
        run(state, new int[]{2});
        state.onShown(1, 2, true, 16);
        ops(state.repeatNeed());
        ops(state.onReleased(1, 2, 0, 2), 1, 2);
        assertEquals(seq + 1, state.setNeed(ROUTE));
    }

    @Test public void resumesAShowAfterHidden() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        state.onHidden(1);
        ops(state.onShown(1, 1, true, 16));
        ops(state.onReleaseTimeout(1));
        ops(state.repeatNeed());
    }

    @Test public void triesOneReleaseAfterAFailedReturn() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onShown(1, 1, true, 16);
        ops(state.onReleased(1, 2, 16, 1), 17);
        state.beginDispatch();
        assertEquals(17, state.nextOperation());
        ops(state.onOperation(17, false), 18);
        assertEquals(18, state.nextOperation());
        ops(state.onOperation(18, false));
        assertEquals(0, state.nextOperation());
        assertEquals(16, state.held().container);
    }

    @Test public void appliesTheNeedOnceAfterAnUnknownResult() {
        for (int result : new int[]{3, 4}) {
            DashboardModeState state = applied(ROUTE);
            state.onShown(1, 1, true, 16);
            ops(state.onReleased(1, 2, 0, result), 1, 2);
            ops(state.onReleased(1, 2, 0, result));
            // Ending the route must not reinstate the release already attempted by Extend.
            assertTrue(state.endRoute());
            ops(state.pending());
            assertEquals(16, state.held().container);
        }
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        state.onHidden(1);
        ops(state.onReleaseTimeout(1), 1, 2);
        ops(state.onReleased(1, 2, 0, 1));
        run(state, new int[]{1, 2});
        // Extend's 16 may still be on, so the next release still covers it.
        ops(state.onNoDecision(state.setNeed(NOTHING)), 18);
    }

    @Test public void leavesTheDashboardAloneAtPowerOff() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        ops(state.onReleased(1, 2, 0, 5));

        state = new DashboardModeState();
        state.onNoDecision(state.setNeed(need(TBT, METHOD_LAUNCHER, "")));
        state.onOperation(1, true);
        state.onShown(1, 1, true, 4);
        state.onHidden(1);
        ops(state.onReleased(1, 0, 0, 5));
        ops(state.pending());
        ops(state.onPeerLost());
    }

    @Test public void clearsExtendProjectionWhenItsHelperDies() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        ops(state.onPeerLost(), 18, 1, 2);
    }

    @Test public void releasesTheLostHelpersProjectionBeforeRestoringAnApp() {
        for (DashboardModeState.Need app : new DashboardModeState.Need[]{PARTIAL_CONTAINER, FULL_CONTAINER}) {
            DashboardModeState state = applied(PARTIAL_CONTAINER);
            state.onShown(1, 1, true, 16);
            state.onDecision(state.setNeed(app), WAIT, 0);
            int restore = app == PARTIAL_CONTAINER ? 17 : 16;
            state.onPeerLost();
            ops(state.beginDispatch(), 18, restore);
            assertEquals(18, state.nextOperation());
            state.onOperation(18, true);
            assertEquals(0, state.held().container);
            assertEquals(restore, state.nextOperation());
            ops(state.onOperation(restore, false));
            ops(state.pending());
        }
    }

    @Test public void returnsTheCardWhenTheHelperDiesUnderItsFull() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 4);
        ops(state.onPeerLost(), 1, 2);
    }

    @Test public void sendsNothingWhenExtendStopsCleanly() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        run(state, state.onReleased(1, 2, 0, 1));
        ops(state.onPeerLost());
    }

    @Test public void appliesAWaitingNeedWhenTheHelperDies() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onPeerLost(), 1, 2);
    }

    @Test public void ignoresOldNumbers() {
        DashboardModeState state = new DashboardModeState();
        long old = state.setNeed(NOTHING);
        long current = state.setNeed(ROUTE);
        ops(state.onDecision(old, ACT, 0));
        ops(state.onNoDecision(current), 2);
        ops(state.onDecision(current, TAKEN, 16));
        run(state, new int[]{2});
        state.onShown(5, 1, true, 16);
        ops(state.onReleased(4, 1, 0, 1));
        ops(state.repeatNeed());
        run(state, state.onReleased(5, 2, 0, 1));
        ops(state.onShown(5, 1, true, 16));
        ops(state.repeatNeed(), 2);
        assertEquals(TBT, state.need().kind);
    }

    @Test public void acceptsLowNumbersOnANewConnection() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(7, 1, true, 16);
        run(state, state.onPeerLost());
        ops(state.onShown(1, 1, true, 16));
        ops(state.repeatNeed());
    }

    @Test public void doesNotRepeatACommandThatFailed() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onNoDecision(state.setNeed(ROUTE)), 2);
        ops(state.onOperation(2, false));
        ops(state.onPeerLost());
        ops(state.repeatNeed(), 2);
    }

    @Test public void stopsAnOldSeriesWhenTheNeedChanges() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(ROUTE)), 18, 1, 2);
        state.onOperation(18, true);
        state.endRoute();
        assertFalse(state.mayContinue(1));
    }

    @Test public void letsTheFollowUpCommandsRun() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onShown(1, 1, true, 16);
        state.onReleased(1, 2, 16, 1);
        ops(state.onOperation(17, false), 18);
        assertTrue(state.mayContinue(18));

        state = applied(ROUTE);
        state.onShown(1, 1, true, 4);
        ops(state.onReleased(1, 1, 4, 1), 1);
        assertTrue(state.mayContinue(1));
        run(state, new int[]{1});
        assertEquals(NONE, state.need().kind);
    }

    @Test public void forgetsTheRecordAfterAReboot() {
        DashboardModeState state = DashboardModeState.restore(false, 17, 3, true, true, 500L);
        assertEquals(0, state.held().container);
        assertEquals(0, state.held().nativeMode);
        state.onAppWindow(true, true);
        assertTrue(state.appVisible());
    }

    @Test public void doubtsTheRecordAfterSleep() {
        DashboardModeState state = DashboardModeState.restore(true, 17, 0, true, false, 500L);
        state.noticeSleep(1_499L);
        assertTrue(state.held().certain);
        state.noticeSleep(1_500L);
        assertFalse(state.held().certain);
        assertEquals(17, state.held().container);
        run(state, state.onNoDecision(state.setNeed(PARTIAL_CONTAINER)));
        state.noticeSleep(2_499L);
        assertTrue(state.held().certain);
    }

    @Test public void stillReleasesADoubtfulProjection() {
        DashboardModeState state = DashboardModeState.restore(true, 17, 0, true, false, 0L);
        state.noticeSleep(60_000L);
        state.onAppWindow(true, true);
        ops(state.onNoDecision(state.endApp(WAZE, null)), 18);
        assertEquals(17, state.held().container);
        state.onOperation(18, true);
        assertEquals(0, state.held().container);
    }

    @Test public void keepsADoubtfulReleaseAwayFromExtendsOwn() {
        DashboardModeState state = DashboardModeState.restore(true, 16, 0, false, false, 0L);
        state.onAppWindow(true, true);
        state.onShown(1, 1, true, 16);
        assertEquals(0, state.held().container);
        assertEquals(0L, state.endApp(WAZE, null));
    }

    @Test public void keepsAHiddenAppHiddenAfterARestart() {
        DashboardModeState state = DashboardModeState.restore(true, 0, 2, true, true, 0L);
        state.onAppWindow(true, true);
        assertFalse(state.appVisible());
        state.setNeed(FULL_CONTAINER);
        assertTrue(state.appVisible());
    }

    @Test public void returnsTheCardAfterSleepInsteadOfBlamingTheDriver() {
        DashboardModeState state = applied(ROUTE);
        state.noticeSleep(60_000L);
        state.onShown(1, 1, true, 16);
        ops(state.onReleased(1, 1, 0, 1), 1, 2);
        assertEquals(TBT, state.need().kind);
    }

    @Test public void keepsTheProjectionWhileOneAppReplacesAnother() {
        DashboardModeState state = applied(FULL_CONTAINER);
        state.onAppWindow(true, false);
        state.onAppWindow(true, false);
        ops(state.onNoDecision(state.setNeed(need(PARTIAL, METHOD_CONTAINER, "com.google.android.apps.maps"))), 17);
    }

    @Test public void releasesTheProjectionWhenTheOwnerLeaves() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onAppWindow(true, false);
        assertEquals(0L, applied(ROUTE).endApp(WAZE, null));
        run(state, state.onNoDecision(state.endApp(WAZE, null)));
        assertEquals(0, state.held().container);
        assertEquals(0L, state.endApp(WAZE, null));
    }

    @Test public void drawsTheCardWithBothCommandsAfterAnyRelease() {
        DashboardModeState state = applied(PARTIAL_CONTAINER, NOTHING);
        ops(state.onNoDecision(state.setNeed(ROUTE)), 1, 2);
        run(state, new int[]{1, 2});
        ops(state.onNoDecision(state.setNeed(ROUTE)), 2);
    }

    @Test public void stillReleasesTheAppWhenTheRouteEndsFirst() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onAppWindow(true, false);
        ops(state.onNoDecision(state.endApp(WAZE, ROUTE)), 18, 1, 2);
        assertTrue(state.endRoute());
        assertTrue(state.mayContinue(18));
        state.onOperation(18, true);
        assertFalse(state.mayContinue(1));
        assertEquals(0, state.held().container);

        state = applied(PARTIAL_CONTAINER);
        state.onAppWindow(true, false);
        long seq = state.endApp(WAZE, ROUTE);
        assertTrue(state.endRoute());
        ops(state.onDecision(seq, ACT, 0), 18);
    }

    @Test public void routeEndDoesNotReplayAnInFlightRelease() {
        for (boolean accepted : new boolean[]{true, false}) {
            DashboardModeState state = applied(PARTIAL_CONTAINER);
            state.onAppWindow(true, false);
            state.onNoDecision(state.endApp(WAZE, ROUTE));
            ops(state.beginDispatch(), 18, 1, 2);
            assertEquals(18, state.nextOperation());
            assertTrue(state.endRoute());
            state.onOperation(18, accepted);
            ops(state.pending());
            assertEquals(accepted ? 0 : 17, state.held().container);
        }
    }

    @Test public void repeatsAReleaseThatCouldNotRunDuringTheShanghaiTest() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(NOTHING)), 18);
        ops(state.repeatNeed(), 18);
        run(state, new int[]{18});
        ops(state.repeatNeed());
        // A record from an earlier process is not a pending release.
        ops(DashboardModeState.restore(true, 17, 0, true, false, 0L).repeatNeed());
    }

    @Test public void restartsWaitingAfterTheHudProcessRestarts() {
        DashboardModeState state = DashboardModeState.restore(true, 17, 0, true, false, 0L);
        state.linkFresh(true);
        ops(state.onShown(5, 1, true, 16));
        state.onAppWindow(true, true);
        ops(state.onDecision(state.setNeed(PARTIAL_CONTAINER), WAIT, 0));
        ops(state.repeatNeed());
        ops(state.onReleased(5, 2, 16, 1), 17);
    }

    @Test public void returnsTheCardAfterAShowThatBeganBeforeTheLink() {
        // The mirror was on before the route, so its initial mode says nothing about the driver.
        DashboardModeState state = applied(ROUTE);
        state.linkFresh(true);
        ops(state.onShown(1, 2, true, 16));
        state.linkFresh(false);
        ops(state.onReleased(1, 1, 0, 1), 1, 2);
        assertEquals(TBT, state.need().kind);
        run(state, new int[]{1, 2});
        state.onShown(2, 1, true, 16);
        ops(state.onReleased(2, 1, 0, 1));
        assertEquals(NONE, state.need().kind);
    }

    @Test public void countsTheReleaseLimitOnlyWhileNoShowIsVisible() {
        DashboardModeState state = applied(ROUTE);
        assertFalse(state.awaitsRelease());
        state.onShown(1, 1, true, 16);
        assertFalse(state.awaitsRelease());
        state.onHidden(1);
        assertTrue(state.awaitsRelease());
        state.onDecision(state.setNeed(ROUTE), WAIT, 0);
        assertTrue(state.awaitsRelease());
        state.onShown(1, 1, true, 16);
        assertFalse(state.awaitsRelease());
        state.onHidden(1);
        state.onReleased(1, 1, 0, 1);
        assertFalse(state.awaitsRelease());

        // Extend is still returning a mode from a show the HUD has never seen.
        state = new DashboardModeState();
        state.onDecision(state.setNeed(ROUTE), WAIT, 0);
        assertTrue(state.awaitsRelease());
        state.onShown(1, 2, true, 16);
        assertFalse(state.awaitsRelease());
    }

    @Test public void repeatsBothCommandsWhenAShowPassesDuringTheFirst() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onNoDecision(state.setNeed(need(TBT, METHOD_LAUNCHER, ""))), 1, 2);
        assertTrue(state.mayContinue(1));
        state.onShown(1, 1, true, 4);
        ops(state.onReleased(1, 0, 4, 1), 1, 2);
        // The reply to the command sent before the show arrives only now.
        state.onOperation(1, true);
        assertFalse(state.mayContinue(2));
        assertTrue(state.mayContinue(1));
        state.onOperation(1, true);
        assertTrue(state.mayContinue(2));
    }

    @Test public void lateFailureDoesNotCancelTheCardAfterTheCamera() {
        DashboardModeState state = new DashboardModeState();
        state.onNoDecision(state.setNeed(need(TBT, METHOD_LAUNCHER, "")));
        ops(state.beginDispatch(), 1, 2);
        assertEquals(1, state.nextOperation());
        state.onShown(1, 1, true, 4);
        state.onHidden(1);
        ops(state.onReleased(1, 0, 4, 1), 1, 2);
        ops(state.onOperation(1, false));
        assertEquals(0, state.nextOperation());
        ops(state.beginDispatch(), 1, 2);
        assertEquals(1, state.nextOperation());
        state.onOperation(1, true);
        assertEquals(2, state.nextOperation());
    }

    @Test public void drawsTheNextCardWithBothCommandsAfterAShowCrossedTheLastOne() {
        DashboardModeState state = new DashboardModeState();
        ops(state.onNoDecision(state.setNeed(ROUTE)), 2);
        assertTrue(state.mayContinue(2));
        state.onShown(1, 1, true, 16);
        ops(state.onReleased(1, 1, 0, 1), 1, 2);
        state.onOperation(2, true);
        assertTrue(state.endRoute());
        ops(state.onNoDecision(state.setNeed(ROUTE)), 1, 2);
    }

    @Test public void finishesASeriesStoppedByARequestThatChangedNothing() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(ROUTE)), 18, 1, 2);
        run(state, new int[]{18, 1});
        assertEquals(0L, state.endApp(WAZE, ROUTE));
        ops(state.unfinished(), 1, 2);
        run(state, new int[]{1, 2});
        ops(state.unfinished());

        state.onShown(1, 1, true, 4);
        ops(state.onReleased(1, 1, 4, 1), 1);
        ops(state.unfinished(), 1);
        run(state, new int[]{1});

        state.onNoDecision(state.setNeed(ROUTE));
        state.onOperation(2, false);
        ops(state.unfinished());
        state.repeatNeed();
        state.onShown(2, 1, true, 16);
        ops(state.unfinished());
    }

    @Test public void tellsExtendOnlyWhatTheHudIsSureOf() {
        DashboardModeState state = applied(PARTIAL_CONTAINER);
        state.onAppWindow(true, false);
        assertEquals(17, state.snapshot().container);
        assertTrue(state.snapshot().app);
        state.noticeSleep(60_000L);
        assertEquals(0, state.snapshot().container);
        assertEquals(PARTIAL, state.snapshot().need.kind);
        assertFalse(state.snapshot().awaitingDecision);
        long seq = state.setNeed(ROUTE);
        assertEquals(seq, state.snapshot().seq);
        assertTrue(state.snapshot().awaitingDecision);
        assertFalse(state.snapshot().app);
    }

    @Test public void opensLauncherMapAheadOnlyForAReturnThroughIt() {
        DashboardModeState state = applied(ROUTE);
        assertFalse(state.returnsThroughLauncher());
        state.onShown(1, 1, false, 0);
        assertFalse(state.returnsThroughLauncher());
        state.onShown(1, 1, true, 16);
        assertTrue(state.returnsThroughLauncher());
        state.onShown(1, 2, true, 16);
        assertFalse(state.returnsThroughLauncher());

        state = applied(PARTIAL_CONTAINER);
        state.onShown(1, 1, true, 16);
        assertFalse(state.returnsThroughLauncher());
        state.onDecision(state.setNeed(ROUTE), WAIT, 0);
        assertTrue(state.returnsThroughLauncher());
    }

    @Test public void keepsAFullTakenOverFromACameraAfterTheNextOne() {
        // The app is full through 16, so the stock mode under it is not the driver's choice.
        DashboardModeState state = new DashboardModeState();
        state.onShown(1, 1, true, 16);
        ops(state.onDecision(state.setNeed(need(FULL, METHOD_LAUNCHER, WAZE)), ALREADY_FULL, 16));
        ops(state.onReleased(1, 1, 16, 1));
        state.onShown(2, 1, true, 0);
        ops(state.onReleased(2, 1, 0, 2));
        assertEquals(FULL, state.need().kind);
        assertEquals(16, state.held().container);
    }

    @Test public void doesNotTrustAFullThatItsOwnCommandMayHaveCovered() {
        for (int remaining : new int[]{16, 4}) {
            DashboardModeState state = new DashboardModeState();
            ops(state.onNoDecision(state.setNeed(PARTIAL_CONTAINER)), 17);
            assertTrue(state.mayContinue(17));
            state.onShown(1, 1, true, remaining);
            state.onOperation(17, true);
            state.onDecision(state.setNeed(FULL_CONTAINER), WAIT, 0);
            ops(state.onReleased(1, 1, remaining, 1), 16);

            // The same while the command is still on its way.
            state = new DashboardModeState();
            state.onNoDecision(state.setNeed(FULL_CONTAINER));
            assertTrue(state.mayContinue(16));
            state.onShown(1, 1, true, remaining);
            ops(state.onReleased(1, 1, remaining, 1), 16);
        }
    }

    @Test public void doesNotWaitForeverAfterAnInterruptedFollowUp() {
        DashboardModeState state = applied(need(FULL, METHOD_LAUNCHER, WAZE));
        state.onShown(1, 1, true, 4);
        ops(state.onReleased(1, 1, 4, 1), 1);
        state.onShown(2, 1, true, 0);
        ops(state.onReleased(2, 4, 0, 2));
        assertFalse(state.waitsForExtend());
    }

    @Test public void doubtsAFullThatItsOwnCommandMayHaveCovered() {
        DashboardModeState state = new DashboardModeState();
        state.onNoDecision(state.setNeed(PARTIAL_CONTAINER));
        assertTrue(state.mayContinue(17));
        state.onShown(1, 1, true, 16);
        state.onOperation(17, true);
        long seq = state.setNeed(FULL_CONTAINER);
        ops(state.onReleased(1, 1, 16, 1));
        assertEquals(0, state.snapshot().container);
        state.onShown(2, 1, true, 0);
        state.onDecision(seq, WAIT, 0);
        ops(state.onReleased(2, 0, 0, 2), 16);
    }

    @Test public void runsOnlyTheSeriesThatIsCurrentNow() {
        DashboardModeState state = applied(FULL_CONTAINER);
        // This release is still queued when the next need gets a series of its own.
        ops(state.onNoDecision(state.setNeed(NOTHING)), 18);
        ops(state.onNoDecision(state.setNeed(ROUTE)), 18, 1, 2);
        state.beginDispatch();
        for (int expected : new int[]{18, 1, 2}) {
            assertEquals(expected, state.nextOperation());
            state.onOperation(expected, true);
        }
        assertEquals(0, state.nextOperation());

        state = applied(PARTIAL_CONTAINER);
        ops(state.onNoDecision(state.setNeed(ROUTE)), 18, 1, 2);
        state.beginDispatch();
        assertEquals(18, state.nextOperation());
        state.onOperation(18, true);
        ops(state.pending(), 1, 2);
        state.onShown(1, 1, true, 16);
        assertEquals(0, state.nextOperation());
        ops(state.pending());
    }

    @Test public void acceptsALateReleaseForANeedThatWaits() {
        DashboardModeState state = applied(ROUTE);
        state.onShown(1, 1, true, 16);
        assertTrue(state.endRoute());
        state.onHidden(1);
        ops(state.onReleaseTimeout(1));
        // Extend is still returning the mode when the next route starts.
        ops(state.onDecision(state.setNeed(ROUTE), WAIT, 0));
        ops(state.onReleased(1, 2, 0, 1), 1, 2);
        assertEquals(0, state.held().container);
        run(state, new int[]{1, 2});
        ops(state.onReleased(1, 2, 0, 1));
    }
}
