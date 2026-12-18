package com.bydhud.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AdbRecoveryGateTest {
    @Test public void consentRetryNeedsNoDisconnectAndExpiresWithTheObservation() {
        AdbRecoveryGate gate = new AdbRecoveryGate();
        gate.connected();
        gate.awaitConsent(7);
        assertEquals(-1L, gate.connected());
        assertTrue(gate.consumeConsentRetry(7));
        assertFalse(gate.consumeConsentRetry(7));
        gate.awaitConsent(7);
        gate.clear(7);
        assertFalse(gate.consumeConsentRetry(7));
        gate.awaitConsent(7);
        gate.retainEpoch(8);
        assertFalse(gate.consumeConsentRetry(7));
    }

    @Test public void recoveryReleasesOnePendingCheck() {
        AdbRecoveryGate gate = new AdbRecoveryGate();
        assertFalse(gate.awaitRecovery(7, gate.revision()));
        assertEquals(7, gate.connected());
        assertEquals(-1, gate.connected());
        gate.disconnected();
        assertEquals(-1, gate.connected());
    }

    @Test public void connectionDuringAnObservationRequestsOneFollowUp() {
        AdbRecoveryGate gate = new AdbRecoveryGate();
        long before = gate.revision();
        assertEquals(-1, gate.connected());
        assertTrue(gate.awaitRecovery(7, before));
        assertFalse(gate.awaitRecovery(7, gate.revision()));
        assertEquals(-1, gate.connected());
        gate.disconnected();
        assertEquals(7, gate.connected());
    }

    @Test public void invalidationAndCompletionDiscardPendingRequests() {
        AdbRecoveryGate gate = new AdbRecoveryGate();
        gate.awaitRecovery(7, gate.revision());
        gate.retainEpoch(8);
        assertEquals(-1, gate.connected());
        gate.disconnected();
        gate.awaitRecovery(8, gate.revision());
        gate.clear(7);
        gate.clear(8);
        assertEquals(-1, gate.connected());
    }

    @Test public void latestEpochReplacesOlderPendingWork() {
        AdbRecoveryGate gate = new AdbRecoveryGate();
        gate.awaitRecovery(7, gate.revision());
        gate.awaitRecovery(8, gate.revision());
        gate.retainEpoch(8);
        assertEquals(8, gate.connected());
    }

    @Test public void joinedOlderObservationsCannotRepeatTheSameRecovery() {
        AdbRecoveryGate gate = new AdbRecoveryGate();
        long queryRevision = gate.revision();
        gate.connected();
        assertTrue(gate.awaitRecovery(7, queryRevision));
        assertFalse(gate.awaitRecovery(7, queryRevision));
        gate.disconnected();
        assertEquals(7, gate.connected());
        assertFalse(gate.awaitRecovery(7, queryRevision));
    }
}
