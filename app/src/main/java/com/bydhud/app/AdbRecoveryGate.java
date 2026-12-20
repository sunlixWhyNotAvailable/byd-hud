package com.bydhud.app;

/** Coalesces a pending observation with actual connection recovery, including an in-flight recovery. */
final class AdbRecoveryGate {
    private boolean available;
    private long revision;
    private long pendingEpoch = -1L;
    private long consentEpoch = -1L;
    private long deliveredEpoch = -1L;
    private long deliveredRevision = -1L;

    synchronized long revision() { return revision; }

    synchronized void disconnected() { available = false; }

    synchronized long connected() {
        if (available) return -1L;
        available = true;
        revision++;
        long epoch = pendingEpoch;
        pendingEpoch = -1L;
        if (epoch >= 0L) {
            deliveredEpoch = epoch;
            deliveredRevision = revision;
        }
        return epoch;
    }

    synchronized boolean awaitRecovery(long epoch, long observedRevision) {
        consentEpoch = -1L;
        if (available && revision > observedRevision
                && (deliveredEpoch != epoch || deliveredRevision != revision)) {
            pendingEpoch = -1L;
            deliveredEpoch = epoch;
            deliveredRevision = revision;
            return true;
        }
        pendingEpoch = epoch;
        return false;
    }

    synchronized void awaitConsent(long epoch) {
        pendingEpoch = -1L;
        consentEpoch = epoch;
    }

    synchronized boolean consumeConsentRetry(long epoch) {
        if (epoch < 0L || consentEpoch != epoch) return false;
        consentEpoch = -1L;
        return true;
    }

    synchronized void retainEpoch(long epoch) {
        if (consentEpoch != epoch) consentEpoch = -1L;
        if (pendingEpoch != epoch) pendingEpoch = -1L;
    }

    synchronized void clear(long epoch) {
        if (consentEpoch == epoch) consentEpoch = -1L;
        if (pendingEpoch == epoch) pendingEpoch = -1L;
    }
}
