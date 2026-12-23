package com.bydhud.app;

import android.content.Context;

/** User intent or recovery of an existing session; saved output choices do not start one. */
final class UserRuntimeSession {
    static final UserRuntimeSession PROCESS = new UserRuntimeSession();

    private volatile boolean active;
    private long generation;
    private long nextChannelRequest;
    private long pendingChannelRequest;

    synchronized void activate() {
        if (!active) generation++;
        active = true;
    }

    synchronized void shutdown() {
        generation++;
        active = false;
        pendingChannelRequest = 0;
    }

    // Activity start and resume can both arrive before the service initializes.
    synchronized long awaitChannelStart() {
        if (!active || pendingChannelRequest != 0) return 0;
        pendingChannelRequest = ++nextChannelRequest;
        return pendingChannelRequest;
    }

    synchronized long pendingChannelStart() {
        return pendingChannelRequest;
    }

    synchronized boolean consumeChannelStart() {
        if (pendingChannelRequest == 0) return false;
        pendingChannelRequest = 0;
        return true;
    }

    synchronized boolean takeChannelFallback(long request) {
        return request == pendingChannelRequest && consumeChannelStart();
    }

    synchronized long shutdownToken() {
        return active ? -1L : generation;
    }

    synchronized boolean isCurrentShutdown(long token) {
        return token > 0L && !active && generation == token;
    }

    boolean allowsRuntime(boolean bootEnabled, boolean userShutdown) {
        return !userShutdown && (active || bootEnabled);
    }

    static boolean allowsRuntime(Context context) {
        return PROCESS.allowsRuntime(
                HudPrefs.isBootEnabled(context), HudPrefs.isUserShutdownActive(context));
    }
}
