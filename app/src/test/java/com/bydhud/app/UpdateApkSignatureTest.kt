package com.bydhud.app

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateApkSignatureTest {
    @Suppress("DEPRECATION")
    @Test fun asksForTheSignerInTheWayAndroid10Understands() {
        // Android 10 reads the certificates of an APK file only for the older flag.
        assertTrue(UpdateApkSignature.ARCHIVE_FLAGS and PackageManager.GET_SIGNATURES != 0)
        assertTrue(UpdateApkSignature.ARCHIVE_FLAGS and PackageManager.GET_SIGNING_CERTIFICATES != 0)
    }

    @Test fun tellsAnUnreadableSignerFromAForeignOne() {
        assertNull(UpdateApkSignature.error(setOf("aa"), setOf("aa")))
        assertEquals("Downloaded APK signature mismatch",
            UpdateApkSignature.error(setOf("aa"), setOf("bb")))
        assertEquals("Downloaded APK signature mismatch",
            UpdateApkSignature.error(setOf("aa"), setOf("aa", "bb")))
        assertEquals("Downloaded APK signature could not be read",
            UpdateApkSignature.error(setOf("aa"), emptySet()))
        assertEquals("Installed app signature could not be read",
            UpdateApkSignature.error(emptySet(), setOf("aa")))
        assertEquals("Installed app signature could not be read",
            UpdateApkSignature.error(emptySet(), emptySet()))
    }
}
