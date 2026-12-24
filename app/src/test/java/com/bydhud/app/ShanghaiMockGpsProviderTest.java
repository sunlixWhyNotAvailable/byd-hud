package com.bydhud.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.bydhud.app.ShanghaiMockGps.ProviderKind;
import com.bydhud.app.ShanghaiMockGps.ProviderState;
import com.bydhud.app.ShanghaiMockGps.RecoveryAction;

import org.junit.Test;

public class ShanghaiMockGpsProviderTest {
    // Recorded on DiLink 3.0, Android 10.
    private static final String ANDROID_10_MOCK = "  fused provider:\n"
            + "    useable=true\n"
            + "  gps provider [mock]:\n"
            + "    useable=true\n"
            + "    properties=com.android.internal.location.ProviderProperties@eaf0577\n"
            + " last location=null\n";

    @Test
    public void removesOurMockWhenAndroid10DoesNotNameItsOwner() {
        ProviderState state = parse(ANDROID_10_MOCK);

        assertEquals(ProviderKind.UNNAMED_MOCK, state.kind);
        assertTrue(state.active);
        assertTrue(state.sessionMock());
        assertEquals(RecoveryAction.REMOVE_OWNED,
                ShanghaiMockGps.recoveryAction("owned", state.kind));
        assertEquals(RecoveryAction.RESTORE_PERMISSION_ONLY,
                ShanghaiMockGps.recoveryAction("permission", state.kind));
    }

    @Test
    public void recognizesRealGpsAfterRemovalOnAndroid10() {
        ProviderState state = parse(ANDROID_10_MOCK.replace(" [mock]", ""));

        assertEquals(ProviderKind.REAL, state.kind);
        assertFalse(state.sessionMock());
    }

    @Test
    public void keepsOwnerChecksWhereAndroidNamesTheOwner() {
        String mock = "    gps provider [mock]:\n"
                + "      last mock location=Location[gps 31.230400,121.473700]\n"
                + "      enabled=true\n"
                + "      allowed=true\n"
                + "      identity=%s\n";

        assertEquals(ProviderKind.OWNED_MOCK,
                parse(String.format(mock, "10091/com.bydhud.app")).kind);
        ProviderState foreign = parse(String.format(mock, "10276/app.azimutgps.web"));
        assertEquals(ProviderKind.FOREIGN_MOCK, foreign.kind);
        assertFalse(foreign.sessionMock());
    }

    @Test
    public void waitsWhenTheProviderCouldNotBeRead() {
        assertEquals(ProviderKind.UNKNOWN, parse("").kind);
        assertEquals(RecoveryAction.WAIT_FOR_EVIDENCE,
                ShanghaiMockGps.recoveryAction("owned", ProviderKind.UNKNOWN));
    }

    private static ProviderState parse(String dump) {
        return ShanghaiMockGps.parseProviderState(dump, "com.bydhud.app", 10091);
    }
}
