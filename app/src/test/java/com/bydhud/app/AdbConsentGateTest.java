package com.bydhud.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AdbConsentGateTest {
    private static final long HOLD_MS = 83_000L;

    @Test public void pendingPromptDefersUntilItsOwnerReleasesAfterRejectionOrCancellation() {
        AdbConsentGate gate = new AdbConsentGate();
        assertTrue(gate.admitsBackground(1_000L));
        long prompt = gate.begin(1_000L, HOLD_MS);
        assertFalse(gate.admitsBackground(1_000L));
        assertFalse(gate.admitsBackground(60_000L));
        assertTrue(gate.end(prompt));
        assertTrue(gate.admitsBackground(60_000L));
        assertFalse(gate.end(prompt));
    }

    @Test public void verifiedHandshakeReadmitsBeforeItsOwnerReleases() {
        AdbConsentGate gate = new AdbConsentGate();
        long prompt = gate.begin(0L, HOLD_MS);
        gate.authorizationVerified();
        assertTrue(gate.admitsBackground(1L));
        long later = gate.begin(2L, HOLD_MS);
        assertFalse(gate.admitsBackground(3L));
        assertTrue(gate.end(prompt));
        assertFalse(gate.admitsBackground(3L));
        assertTrue(gate.end(later));
        assertTrue(gate.admitsBackground(3L));
    }

    @Test public void timeoutBackstopReleasesALostOwnerExactlyAtItsDeadline() {
        AdbConsentGate gate = new AdbConsentGate();
        long prompt = gate.begin(10_000L, HOLD_MS);
        assertFalse(gate.admitsBackground(10_000L + HOLD_MS - 1L));
        assertTrue(gate.admitsBackground(10_000L + HOLD_MS));
        assertFalse(gate.end(prompt));
        long next = gate.begin(10_000L + HOLD_MS, HOLD_MS);
        assertFalse(gate.admitsBackground(10_000L + HOLD_MS));
        assertTrue(gate.end(next));
    }

    @Test public void replacementKeepsDeferralWhenTheCancelledRequestFinishesLate() {
        AdbConsentGate gate = new AdbConsentGate();
        long older = gate.begin(0L, HOLD_MS);
        long newer = gate.begin(5L, HOLD_MS);
        assertTrue(gate.end(older));
        assertFalse(gate.admitsBackground(6L));
        assertTrue(gate.end(newer));
        assertTrue(gate.admitsBackground(6L));
    }

    @Test public void supersededOrUnknownTokenCannotReleaseTheActiveRequest() {
        AdbConsentGate gate = new AdbConsentGate();
        long active = gate.begin(0L, HOLD_MS);
        long superseded = gate.begin(1L, HOLD_MS);
        assertTrue(gate.end(superseded));
        assertFalse(gate.admitsBackground(2L));
        assertFalse(gate.end(0L));
        assertFalse(gate.end(superseded + 100L));
        assertFalse(gate.admitsBackground(2L));
        assertTrue(gate.end(active));
        assertTrue(gate.admitsBackground(2L));
    }

    @Test public void bridgeBackstopOutlastsTheLongestLegitimateConsentWait() {
        long start = 1_000_000L;
        long token = LocalAdbBridge.beginForegroundAuthorization(start);
        try {
            assertFalse(LocalAdbBridge.admitsBackgroundAdbHandshake(start));
            // Connect 3 s, two handshake reads 10 s and the 60 s RSA consent wait.
            assertFalse(LocalAdbBridge.admitsBackgroundAdbHandshake(start + 73_000L));
            assertTrue(LocalAdbBridge.admitsBackgroundAdbHandshake(start + 90_000L));
        } finally {
            LocalAdbBridge.endForegroundAuthorization(token);
        }
    }
}
