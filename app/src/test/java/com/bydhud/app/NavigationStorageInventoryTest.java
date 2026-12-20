package com.bydhud.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class NavigationStorageInventoryTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void realFilesUseFullBaselineAndChangedPathAccounting() throws Exception {
        File publicRoot = temporary.newFolder("public");
        File privateRoot = temporary.newFolder("private");
        File day = new File(publicRoot, "20261025");
        File privateDay = new File(privateRoot, "20261024");
        File tombstone = new File(publicRoot, ".delete-20261023-123-0");
        File legacy = new File(publicRoot, "legacy");
        assertTrue(day.mkdir());
        assertTrue(privateDay.mkdir());
        assertTrue(tombstone.mkdir());
        assertTrue(legacy.mkdir());

        File growing = new File(day, "active.part");
        File finished = new File(day, "active.log");
        File moved = new File(privateDay, "session.log");
        File tombstoneFile = new File(tombstone, "retired.log");
        File legacyFile = new File(legacy, "old.log");
        write(growing, "abc", false);
        write(moved, "12345", false);
        write(tombstoneFile, "t", false);
        write(legacyFile, "ignored legacy data", false);
        for (int i = 0; i < 70; i++) {
            Files.write(new File(day, "history-" + i + ".bin").toPath(), new byte[0]);
        }

        NavigationStorageInventory inventory = new NavigationStorageInventory();
        NavigationStorageInventory.Snapshot baseline = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertTrue(baseline.fullScan);
        assertEquals(73L, baseline.visitedFiles);
        assertEquals(9L, baseline.totalBytes);
        assertEquals(3L, baseline.bytes(growing));
        assertEquals(1L, baseline.bytes(tombstone));
        assertEquals(0L, baseline.bytes(legacy));
        long firstFullCompletion = baseline.lastFullCompletedNanos;

        File newDay = new File(publicRoot, "20261026");
        assertTrue(newDay.mkdir());
        File newDayFile = new File(newDay, "new.log");
        write(newDayFile, "12", false);
        inventory.markChanged(newDay);
        NavigationStorageInventory.Snapshot rootChildAdded = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertFalse(rootChildAdded.fullScan);
        assertEquals(11L, rootChildAdded.totalBytes);
        assertEquals(1L, rootChildAdded.visitedFiles);
        assertTrue(newDayFile.delete());
        assertTrue(newDay.delete());
        inventory.markChanged(newDay);
        NavigationStorageInventory.Snapshot rootChildRemoved = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertFalse(rootChildRemoved.fullScan);
        assertEquals(9L, rootChildRemoved.totalBytes);

        write(growing, "de", true);
        inventory.markChanged(growing);
        NavigationStorageInventory.Snapshot appended = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertFalse(appended.fullScan);
        assertEquals(1L, appended.visitedFiles);
        assertEquals(11L, appended.totalBytes);
        assertEquals(5L, appended.bytes(day));
        assertEquals(firstFullCompletion, appended.lastFullCompletedNanos);
        assertEquals(3L, baseline.bytes(growing));

        Files.move(growing.toPath(), finished.toPath());
        inventory.markChanged(growing);
        inventory.markChanged(finished);
        NavigationStorageInventory.Snapshot renamed = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertEquals(11L, renamed.totalBytes);
        assertEquals(1L, renamed.visitedFiles);
        assertEquals(0L, renamed.bytes(growing));
        assertEquals(5L, renamed.bytes(finished));

        write(finished, "x", false);
        inventory.markChanged(finished);
        assertEquals(7L, inventory.refresh(Arrays.asList(publicRoot, privateRoot), false).totalBytes);

        File created = new File(day, "created.log");
        write(created, "more", false);
        inventory.markChanged(created);
        assertEquals(11L, inventory.refresh(Arrays.asList(publicRoot, privateRoot), false).totalBytes);

        assertTrue(created.delete());
        inventory.markChanged(created);
        assertEquals(7L, inventory.refresh(Arrays.asList(publicRoot, privateRoot), false).totalBytes);

        File external = new File(day, "external.log");
        write(external, "outside", false);
        NavigationStorageInventory.Snapshot forced = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), true);
        assertTrue(forced.fullScan);
        assertEquals(14L, forced.totalBytes);
        assertEquals(7L, forced.bytes(external));
        assertTrue(forced.lastFullCompletedNanos >= firstFullCompletion);

        write(finished, "!", true);
        inventory.markChanged(day);
        inventory.markChanged(finished);
        NavigationStorageInventory.Snapshot directoryUpdate = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertFalse(directoryUpdate.fullScan);
        assertEquals(72L, directoryUpdate.visitedFiles);
        assertEquals(15L, directoryUpdate.totalBytes);

        File retiredSession = new File(day, "retired-session");
        assertTrue(retiredSession.mkdir());
        File retiredA = new File(retiredSession, "a.log");
        File retiredB = new File(retiredSession, "b.log");
        write(retiredA, "12", false);
        write(retiredB, "345", false);
        inventory.markChanged(retiredSession);
        NavigationStorageInventory.Snapshot addedDirectory = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertEquals(20L, addedDirectory.totalBytes);
        assertEquals(2L, addedDirectory.visitedFiles);

        assertTrue(retiredA.delete());
        assertTrue(retiredB.delete());
        assertTrue(retiredSession.delete());
        inventory.markChanged(retiredSession);
        NavigationStorageInventory.Snapshot removedDirectory = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertEquals(15L, removedDirectory.totalBytes);
        assertEquals(0L, removedDirectory.bytes(retiredSession));

        NavigationStorageInventory.Snapshot idle = inventory.refresh(
                Arrays.asList(publicRoot, privateRoot), false);
        assertFalse(idle.fullScan);
        assertEquals(0L, idle.visitedFiles);
        assertEquals(15L, idle.totalBytes);
        assertEquals(removedDirectory.lastFullCompletedNanos, idle.lastFullCompletedNanos);
    }

    @Test public void missingRootCountsZeroAndExistingNonDirectoryInvalidates() throws Exception {
        File root = new File(temporary.getRoot(), "optional-root");
        NavigationStorageInventory inventory = new NavigationStorageInventory();
        NavigationStorageInventory.Snapshot absent = inventory.refresh(
                Collections.singletonList(root), false);
        assertTrue(absent.fullScan);
        assertEquals(0L, absent.totalBytes);

        assertTrue(root.mkdir());
        File day = new File(root, "20261027");
        assertTrue(day.mkdir());
        File data = new File(day, "data.log");
        write(data, "real", false);
        NavigationStorageInventory.Snapshot restored = inventory.refresh(
                Collections.singletonList(root), false);
        assertTrue(restored.fullScan);
        assertEquals(4L, restored.totalBytes);

        File notDirectory = new File(temporary.getRoot(), "not-a-directory");
        write(notDirectory, "file", false);
        try {
            inventory.refresh(Collections.singletonList(notDirectory), false);
            fail("an existing file cannot be an inventory root");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("not a directory"));
        }
        assertNull(inventory.currentSnapshot());
    }

    @Test public void restartReusesHistoryButMeasuresCurrentAndKnownChanges() throws Exception {
        File index = new File(temporary.getRoot(), "usage.bin");
        File root = temporary.newFolder("public");
        File other = temporary.newFolder("private");
        List<File> roots = Arrays.asList(root, other);
        List<IOException> errors = new ArrayList<>();
        File old = temporary.newFolder("public", "20261214", "logs");
        File past = new File(old, "session");
        File marked = new File(temporary.newFolder("private", "20261214"), "a");
        File today = new File(temporary.newFolder("public", "20261216", "logs"), "today");
        write(past, "123", false);
        for (int i = 0; i < 100; i++) write(new File(old, "log-" + i), "a", false);
        write(marked, "ab", false);
        write(today, "z", false);
        NavigationStorageInventory first = new NavigationStorageInventory();
        assertEquals(103L, first.refresh(roots, false, index, "20261216", false, errors::add).visitedFiles);
        write(today, "z", true);
        write(marked, "c", true);
        NavigationStorageInventory next = new NavigationStorageInventory();
        next.markChanged(marked);
        NavigationStorageInventory.Snapshot restored =
                next.refresh(roots, false, index, "20261216", false, errors::add);
        assertEquals("restored", restored.mode());
        assertEquals(2L, restored.visitedFiles);
        assertEquals(108L, restored.totalBytes);
        assertEquals(103L, restored.bytes(old.getParentFile()));
        write(past, "!", true);
        next.markChanged(past);
        assertEquals(109L, next.refresh(roots, false, index, "20261216", false, errors::add).totalBytes);
        write(past, "!", true);
        next.markChanged(past);
        NavigationStorageInventory.Snapshot changed =
                next.refresh(roots, false, index, "20261216", false, errors::add);
        assertEquals(1L, changed.visitedFiles);
        assertEquals(110L, changed.totalBytes);
        assertTrue(errors.toString(), errors.isEmpty());
    }

    @Test public void oneDayPerReviewFindsSilentChangesAndResumesAcrossRestarts() throws Exception {
        File index = new File(temporary.getRoot(), "usage.bin");
        List<File> roots = Collections.singletonList(temporary.newFolder("logs"));
        List<IOException> errors = new ArrayList<>();
        File a = new File(temporary.newFolder("logs", "20261213", "logs"), "a");
        File b = new File(temporary.newFolder("logs", "20261214", "logs"), "b");
        write(a, "aa", false);
        write(b, "bbb", false);
        NavigationStorageInventory inventory = new NavigationStorageInventory();
        inventory.refresh(roots, false, index, "20261216", false, errors::add);
        write(a, "!", true);
        write(b, "!!", true);
        NavigationStorageInventory.Snapshot first =
                inventory.refresh(roots, false, index, "20261216", true, errors::add);
        assertEquals("review", first.mode());
        assertEquals(1L, first.visitedFiles);
        assertEquals(6L, first.totalBytes);
        inventory = new NavigationStorageInventory();
        assertEquals(0L, inventory.refresh(roots, false, index, "20261216", false, errors::add).visitedFiles);
        assertEquals(8L, inventory.refresh(roots, false, index, "20261216", true, errors::add).totalBytes);
        File c = new File(temporary.newFolder("logs", "20261215"), "c");
        write(c, "123", false);
        assertEquals(11L, inventory.refresh(roots, false, index, "20261216", true, errors::add).totalBytes);
        assertTrue(a.delete());
        assertTrue(a.getParentFile().delete());
        assertTrue(a.getParentFile().getParentFile().delete());
        assertEquals(8L, inventory.refresh(roots, false, index, "20261216", true, errors::add).totalBytes);
        assertTrue(errors.toString(), errors.isEmpty());
    }

    @Test public void corruptCacheAndForcedQuotaCheckRemeasureActualFiles() throws Exception {
        File index = new File(temporary.getRoot(), "usage.bin");
        List<File> roots = Collections.singletonList(temporary.newFolder("logs"));
        List<IOException> errors = new ArrayList<>();
        File file = new File(temporary.newFolder("logs", "20261213", "logs"), "a");
        write(file, "123456", false);
        NavigationStorageInventory inventory = new NavigationStorageInventory();
        inventory.refresh(roots, false, index, "20261216", false, errors::add);
        write(file, "x", false);
        inventory = new NavigationStorageInventory();
        assertEquals(6L, inventory.refresh(roots, false, index, "20261216", false, errors::add).totalBytes);
        NavigationStorageInventory.Snapshot verified =
                inventory.refresh(roots, true, index, "20261216", false, errors::add);
        assertTrue(verified.fullScan);
        assertEquals(1L, verified.totalBytes);
        assertEquals(1L, verified.bytes(file));
        assertTrue(errors.toString(), errors.isEmpty());
        byte[] damaged = Files.readAllBytes(index.toPath());
        damaged[damaged.length - 1] ^= 1;
        Files.write(index.toPath(), damaged);
        write(file, "yz", true);
        inventory = new NavigationStorageInventory();
        NavigationStorageInventory.Snapshot repaired =
                inventory.refresh(roots, false, index, "20261216", false, errors::add);
        assertTrue(repaired.fullScan);
        assertEquals(3L, repaired.totalBytes);
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).getCause().getMessage().contains("checksum"));
        assertTrue(new NavigationStorageInventory().refresh(
                roots, false, index, "20261216", false, errors::add).restored);
        assertEquals(1, errors.size());
    }

    @Test public void startupOnlyFindsRetiredDaysSessionsAndLegacyCropFrames() throws Exception {
        File root = temporary.newFolder("storage");
        String day = "20261213";
        String retired = ".delete-" + day + "-123-0";
        File oldDay = temporary.newFolder("storage", retired);
        File direct = temporary.newFolder("storage", day, "waze-direct", retired);
        File maps = temporary.newFolder("storage", day, "gmaps-direct", retired + "-1");
        File crop = temporary.newFolder("storage", day, "waze-crop", retired);
        File live = temporary.newFolder("storage", day, "waze-crop", "session");
        File frame = new File(live, retired);
        write(frame, "a", false);
        File copy = new File(temporary.newFolder("storage", day, "waze-crop", "session", "missing-lanes"), retired);
        write(copy, "b", false);
        temporary.newFolder("storage", day, "waze-direct", "live", "frames", retired);
        temporary.newFolder("storage", day, "logs", retired);
        temporary.newFolder("storage", ".delete-invalid");
        List<File> found = NavigationLogStorage.findRetiredTombstones(root);
        assertEquals(6, found.size());
        assertTrue(found.containsAll(Arrays.asList(oldDay, direct, maps, crop, frame, copy)));
    }

    private static void write(File file, String value, boolean append) throws Exception {
        try (FileOutputStream output = new FileOutputStream(file, append)) {
            output.write(value.getBytes(StandardCharsets.UTF_8));
        }
    }
}
