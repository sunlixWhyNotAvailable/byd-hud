package com.bydhud.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class WazeReconcileGateTest {
    @Test public void recoveryKeepsItsEpochUntilTheWorkerConsumesIt() {
        WazeStartCoordinator.ReconcileGate gate = new WazeStartCoordinator.ReconcileGate();
        assertTrue(gate.request("adb-recovered", 7));
        WazeStartCoordinator.ReconcileGate.Request request = gate.next();
        assertTrue(request.appliesTo(7));
        assertFalse(request.appliesTo(8));
        assertNull(gate.next());
        assertTrue(gate.request("adb-recovered", 8));
        assertTrue(gate.next().appliesTo(8));
    }

    @Test public void reconnectDoesNotReplaceAnIndependentWindowEvent() {
        WazeStartCoordinator.ReconcileGate gate = new WazeStartCoordinator.ReconcileGate();
        gate.request("window-opened", -1);
        assertFalse(gate.request("adb-recovered", 7));
        WazeStartCoordinator.ReconcileGate.Request request = gate.next();
        assertEquals("window-opened", request.reason);
        assertTrue(request.appliesTo(8));
    }

    @Test public void coalescingKeepsNewerRecoveryAndLetsUserEventsSupersedeIt() {
        WazeStartCoordinator.ReconcileGate gate = new WazeStartCoordinator.ReconcileGate();
        gate.request("adb-newer", 8);
        gate.request("adb-older", 7);
        assertTrue(gate.next().appliesTo(8));
        gate.request("adb-newer", 8);
        gate.request("accessibility-connected", -1);
        assertEquals("accessibility-connected", gate.next().reason);
        assertNull(gate.next());
    }
}
