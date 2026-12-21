package com.bydhud.app;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;

// Owned by one Instrument worker operation, including its continuations after RSA.
final class InstrumentProxyStop {
    private static final long READBACK_LIMIT_MS = 600L;
    private final Map<String, Long> targets = new LinkedHashMap<>();
    private String name;
    private boolean sent;
    IOException dispatchFailure;

    static long readbackBudget(long remainingMs) throws SocketTimeoutException {
        if (remainingMs <= 0L) throw new SocketTimeoutException("Instrument stop deadline elapsed");
        return Math.min(remainingMs, READBACK_LIMIT_MS);
    }

    boolean awaitingReadback() {
        return sent;
    }

    boolean resume(String processName) throws IOException {
        if (sent) {
            if (!name.equals(processName)) throw new IOException("Instrument stop target changed");
            return true;
        }
        name = processName;
        targets.clear();
        return false;
    }

    void verified(String pid, long startTicks) throws IOException {
        if (sent || !validPid(pid) || startTicks <= 0L)
            throw new IOException("Invalid Instrument stop target pid=" + pid + " startTicks=" + startTicks);
        targets.put(pid, startTicks);
    }

    String dispatchOnce() {
        if (sent || targets.isEmpty()) return null;
        sent = true;
        return "kill -9 " + String.join(" ", targets.keySet());
    }

    // A deferred handshake runs no command. An ambiguous transport failure never takes this path.
    void deferredBeforeDispatch() {
        sent = false;
        targets.clear();
    }

    boolean targets(String pid) {
        return targets.containsKey(pid);
    }

    boolean sameProcess(String pid, long ticks) throws IOException {
        if (ticks <= 0L) throw new IOException("Missing Instrument start time pid=" + pid);
        Long expected = targets.get(pid);
        return expected != null && expected == ticks;
    }

    // Even a replacement with a new PID prevents declaring the legacy namespace clean.
    static boolean mustWait(boolean legacy, boolean originalStillPresent) {
        return legacy || originalStillPresent;
    }

    static boolean validPid(String value) {
        return value != null && value.matches("[1-9][0-9]{0,9}")
                && Long.parseLong(value) <= Integer.MAX_VALUE;
    }
}
