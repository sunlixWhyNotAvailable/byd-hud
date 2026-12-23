package com.bydhud.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class UserRuntimeSessionTest {
    @Test public void manualStartupAndFallbackCannotBothClaimTheSameRecovery() {
        UserRuntimeSession session = new UserRuntimeSession();
        assertFalse(session.allowsRuntime(false, false));
        session.activate();
        assertTrue(session.allowsRuntime(false, false));
        long cold = session.awaitChannelStart();
        assertNotEquals(0L, cold);
        assertEquals(0L, session.awaitChannelStart());
        assertEquals(cold, session.pendingChannelStart());
        assertTrue(session.consumeChannelStart());
        assertFalse(session.takeChannelFallback(cold));

        long interrupted = session.awaitChannelStart();
        session.shutdown();
        assertFalse(session.allowsRuntime(true, true));
        assertFalse(session.takeChannelFallback(interrupted));
        session.activate();
        long reopened = session.awaitChannelStart();
        assertFalse(session.takeChannelFallback(interrupted));
        assertTrue(session.takeChannelFallback(reopened));
        assertFalse(session.takeChannelFallback(reopened));
        assertFalse(session.consumeChannelStart());
    }
}
