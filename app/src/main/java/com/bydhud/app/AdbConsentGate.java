package com.bydhud.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admits new background ADB handshakes only while no prompt-capable RSA request owns the consent
 * window. Each request releases only its own token, so a superseded request's completion cannot
 * reopen admission for a newer one. A verified handshake satisfies every request begun before it,
 * and each token carries its own deadline so a lost release cannot block background work forever.
 */
final class AdbConsentGate {
    private static final int DEADLINE_MS = 0;
    private static final int VERIFIED_REVISION_AT_BEGIN = 1;
    private final Map<Long, long[]> owners = new HashMap<>();
    private final Map<Object, Runnable> pending = new LinkedHashMap<>();
    private long nextToken;
    private long verifiedRevision;

    /** Opens one consent window ending at {@code nowMs + holdMs}; returns its owner token. */
    synchronized long begin(long nowMs, long holdMs) {
        long token = ++nextToken;
        owners.put(token, new long[]{nowMs + Math.max(0L, holdMs), verifiedRevision});
        return token;
    }

    /** Releases one owner's window. Unknown, expired, already released or zero tokens return false. */
    synchronized boolean end(long token) {
        if (owners.remove(token) == null) return false;
        notifyAll();
        return true;
    }

    /** Release requests that predate this successful handshake. */
    synchronized void authorizationVerified() {
        verifiedRevision++;
        notifyAll();
    }

    synchronized void enqueue(Object owner, Runnable retry) {
        pending.put(owner, retry);
    }

    synchronized boolean hasPending() {
        return !pending.isEmpty();
    }

    synchronized List<Runnable> takeReady(long nowMs) {
        if (pending.isEmpty() || !admitsBackground(nowMs)) return java.util.Collections.emptyList();
        List<Runnable> ready = new ArrayList<>(pending.values());
        pending.clear();
        return ready;
    }

    synchronized boolean admitsBackground(long nowMs) {
        return remainingHoldMs(nowMs) == 0L;
    }

    synchronized long remainingHoldMs(long nowMs) {
        long remaining = 0L;
        Iterator<long[]> iterator = owners.values().iterator();
        while (iterator.hasNext()) {
            long[] owner = iterator.next();
            if (nowMs >= owner[DEADLINE_MS]) {
                iterator.remove();
            } else if (owner[VERIFIED_REVISION_AT_BEGIN] == verifiedRevision) {
                remaining = Math.max(remaining, owner[DEADLINE_MS] - nowMs);
            }
        }
        return remaining;
    }
}
