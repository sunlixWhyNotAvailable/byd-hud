package com.bydhud.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class WazeStartAdmissionTest {
    @Test public void lateConsentWaiterCannotEraseFreshProcessEvidence() {
        WazeStartAdmission admission = new WazeStartAdmission();
        admission.updateRuntime(true, 10, false);
        long epoch = admission.epoch();
        admission.observedWindow(epoch, 100);
        WazeStartCoordinator.ProcessObservation deferred = new WazeStartCoordinator.ProcessObservation(
                WazeStartCoordinator.Presence.DEFERRED, epoch, 100);
        deferred.publish(admission, epoch, 100);
        assertNull(admission.acquire(100));
        admission.observedProcess(epoch, true, 100);
        deferred.publish(admission, epoch, 101);
        assertEquals(WazeStartAdmission.Source.LEGACY_WINDOW, admission.acquire(101).source);
    }

    @Test public void processPresenceNeedsFreshWindowEvidence() {
        WazeStartAdmission admission = new WazeStartAdmission();
        admission.updateRuntime(true, 10, false);
        long epoch = admission.epoch();
        admission.observedProcess(epoch, true, 100);
        assertNull(admission.acquire(100));
        admission.observedWindow(epoch, 100);
        assertNotNull(admission.acquire(5_100));
        assertNull(admission.acquire(5_101));
    }

    @Test public void establishedLiveRouteRemainsRecoverableWhileConsumersAreEnabled() {
        WazeStartAdmission admission = new WazeStartAdmission();
        admission.updateRuntime(true, 10, true);
        admission.acceptedRoute(true, true, false, 100);
        WazeStartAdmission.Permit permit = admission.acquire(100);
        assertNotNull(permit);
        admission.established(permit, true);
        assertEquals(WazeStartAdmission.Source.ACTIVE_RECOVERY, admission.acquire(60_000).source);
        admission.updateRuntime(false, 10, true);
        assertNull(admission.acquire(60_000));
        assertFalse(admission.isCurrent(permit));
    }

    @Test public void packageAndTerminalChangesInvalidateOlderWork() {
        WazeStartAdmission admission = new WazeStartAdmission();
        admission.updateRuntime(true, 10, false);
        long epoch = admission.epoch();
        admission.observedWindow(epoch, 100);
        admission.observedProcess(epoch, true, 100);
        WazeStartAdmission.Permit permit = admission.acquire(100);
        admission.updateRuntime(true, 11, false);
        assertFalse(admission.isCurrent(permit));
        assertFalse(admission.observedWindow(epoch, 101));
        assertNull(admission.acquire(101));
        admission.acceptedRoute(true, true, false, 102);
        assertNotNull(admission.acquire(102));
        admission.acceptedRoute(false, false, true, 103);
        assertNull(admission.acquire(103));
    }

    @Test public void negativeWindowObservationRetiresEarlierLegacyProof() {
        WazeStartAdmission admission = new WazeStartAdmission();
        admission.updateRuntime(true, 10, false);
        long epoch = admission.epoch();
        admission.observedWindow(epoch, 100);
        admission.observedProcess(epoch, true, 100);
        assertNotNull(admission.acquire(100));
        assertFalse(admission.observedWindow(epoch, -1));
        admission.observedProcess(epoch, true, 101);
        assertNull(admission.acquire(101));
    }

    @Test public void windowLossPreservesAnEstablishedNavigationRoute() {
        WazeStartAdmission admission = new WazeStartAdmission();
        admission.updateRuntime(true, 10, false);
        long epoch = admission.epoch();
        admission.observedWindow(epoch, 100);
        admission.observedProcess(epoch, true, 100);
        admission.established(admission.acquire(100), true);
        assertFalse(admission.observedWindow(epoch, -1));
        assertEquals(WazeStartAdmission.Source.ACTIVE_RECOVERY, admission.acquire(60_000).source);
    }
}
