package com.bydhud.app;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.SocketTimeoutException;
import org.junit.Test;

public final class InstrumentProxyStopTest {
    @Test public void readbackNeverExtendsTheCallersDeadline() throws IOException {
        assertEquals(600L, InstrumentProxyStop.readbackBudget(5_000L));
        assertEquals(22L, InstrumentProxyStop.readbackBudget(22L));
        assertThrows(SocketTimeoutException.class, () -> InstrumentProxyStop.readbackBudget(0L));
        assertThrows(SocketTimeoutException.class, () -> InstrumentProxyStop.readbackBudget(-1L));
    }

    @Test public void lostReplyAndRepeatedContinuationsKeepTheOriginalTargets() throws IOException {
        InstrumentProxyStop stop = new InstrumentProxyStop();
        assertFalse(stop.resume("bydh10002"));
        stop.verified("42", 700);
        stop.verified("53", 800);
        assertEquals("kill -9 42 53", stop.dispatchOnce());
        assertTrue(stop.resume("bydh10002"));
        assertNull(stop.dispatchOnce());
        assertThrows(IOException.class, () -> stop.verified("42", 901));
        assertThrows(IOException.class, () -> stop.resume("bydh10003"));
        assertTrue(stop.resume("bydh10002"));
        assertTrue(stop.sameProcess("53", 800));
        assertFalse(stop.sameProcess("42", 901));
        assertNull(stop.dispatchOnce());
    }

    @Test public void deferralBeforeDispatchRequiresFreshOwnershipChecks() throws IOException {
        InstrumentProxyStop stop = new InstrumentProxyStop();
        stop.resume("bydh10002");
        stop.verified("42", 700);
        assertEquals("kill -9 42", stop.dispatchOnce());
        stop.deferredBeforeDispatch();
        assertFalse(stop.resume("bydh10002"));
        assertFalse(stop.targets("42"));
        assertNull(stop.dispatchOnce());
        stop.verified("43", 710);
        assertEquals("kill -9 43", stop.dispatchOnce());
    }

    @Test public void delayedExitAndPidReuseHaveDifferentOutcomes() throws IOException {
        InstrumentProxyStop stop = new InstrumentProxyStop();
        stop.resume("bh10002_abcdef0");
        stop.verified("42", 700);
        stop.dispatchOnce();
        assertTrue(InstrumentProxyStop.mustWait(false, stop.sameProcess("42", 700)));
        assertFalse(InstrumentProxyStop.mustWait(false, stop.sameProcess("42", 701)));
        assertTrue(InstrumentProxyStop.mustWait(true, stop.sameProcess("42", 701)));
        assertFalse(stop.targets("43"));
        assertThrows(IOException.class, () -> stop.sameProcess("42", -1));
    }

    @Test public void invalidIdentityNeverProducesACommand() {
        InstrumentProxyStop stop = new InstrumentProxyStop();
        for (String pid : new String[]{"", "-1", "0", "01", "42 43", "2147483648"}) {
            assertThrows(IOException.class, () -> stop.verified(pid, 1));
        }
        assertThrows(IOException.class, () -> stop.verified("42", 0));
        assertNull(stop.dispatchOnce());
    }
}
