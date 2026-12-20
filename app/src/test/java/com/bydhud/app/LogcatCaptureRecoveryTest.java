package com.bydhud.app;

import static org.junit.Assert.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class LogcatCaptureRecoveryTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void newBootFinalizesRealPartialFileAndReopensInterruptedManifest() throws Exception {
        File directory = files.newFolder();
        byte[] evidence = "saved log before reboot\n".getBytes(StandardCharsets.UTF_8);
        File part = new File(directory, "logcat.log.part");
        Files.write(part.toPath(), evidence);
        assertTrue(LogcatCaptureRecovery.sameBoot(20, 20));
        assertFalse(LogcatCaptureRecovery.sameBoot(-1, -1));
        LogcatCaptureRecovery.finishInterrupted(directory, "original", new JSONObject().put("captureId", "original"), 20, 21, 1_000);
        assertFalse(part.exists());
        assertArrayEquals(evidence, Files.readAllBytes(new File(directory, "logcat.log").toPath()));
        JSONObject reopened = reopen(directory);
        assertEquals("original", reopened.getString("captureId"));
        assertEquals("android_boot_changed", reopened.getString("recoveryReason"));
        assertEquals("interrupted", reopened.getString("status"));
        assertFalse(reopened.getBoolean("streamComplete"));
        assertEquals(evidence.length, reopened.getLong("bytes"));
        assertFalse(LogcatCaptureRecovery.finishInterrupted(directory, "original", reopened, 20, 22, 1_001));
        assertEquals(1_000, reopen(directory).getLong("endedWallMs"));
        assertEquals(21, reopen(directory).getInt("recoveredBoot"));
        assertArrayEquals(evidence, Files.readAllBytes(new File(directory, "logcat.log").toPath()));
    }

    @Test public void staleCheckpointCannotRewriteCompletedEvidenceAfterReboot() throws Exception {
        File directory = files.newFolder();
        File file = new File(directory, "manifest.json");
        byte[] saved = new JSONObject().put("captureId", "finished").put("status", "saved")
                .put("streamComplete", true).put("endedElapsedMs", 890).toString().getBytes(StandardCharsets.UTF_8);
        AtomicArtifactFile.publish(file, saved);
        Files.write(new File(directory, "logcat.log").toPath(), new byte[]{1, 2, 3});
        assertFalse(LogcatCaptureRecovery.finishInterrupted(directory, "finished", reopen(directory), 7, 8, 1_000));
        assertArrayEquals(saved, Files.readAllBytes(file.toPath()));
    }

    @Test public void unknownMissingEvidenceIsExplicitAndRealPublishFailureKeepsRecoverableFile() throws Exception {
        File directory = files.newFolder();
        LogcatCaptureRecovery.finishInterrupted(directory, "unknown", new JSONObject().put("captureId", "unknown"), -1, 21, 1_000);
        assertTrue(reopen(directory).getBoolean("captureFilesMissing"));
        assertEquals("capture_boot_unknown", reopen(directory).getString("recoveryReason"));
        File blocked = files.newFolder();
        Files.write(new File(blocked, "logcat.log.part").toPath(), new byte[]{1,2,3});
        assertTrue(new File(blocked, "manifest.json").mkdir());
        Files.write(new File(blocked, "manifest.json/occupied").toPath(), new byte[]{4});
        try {
            LogcatCaptureRecovery.finishInterrupted(blocked, "blocked", new JSONObject().put("captureId", "blocked"), 1, 2, 1_000);
            fail("Publishing over a real nonempty directory must fail");
        } catch (java.io.IOException expected) {
            assertArrayEquals(new byte[]{1,2,3}, Files.readAllBytes(new File(blocked, "logcat.log").toPath()));
        }
        Files.delete(new File(blocked, "manifest.json/occupied").toPath());
        Files.delete(new File(blocked, "manifest.json").toPath());
        LogcatCaptureRecovery.finishInterrupted(blocked, "blocked", new JSONObject().put("captureId", "blocked"), 1, 2, 1_001);
        assertEquals(3, reopen(blocked).getLong("bytes"));
    }

    private static JSONObject reopen(File directory) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(new File(directory, "manifest.json").toPath()), StandardCharsets.UTF_8));
    }
}
