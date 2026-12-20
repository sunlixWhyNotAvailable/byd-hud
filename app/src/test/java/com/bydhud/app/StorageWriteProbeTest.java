package com.bydhud.app;

import static org.junit.Assert.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class StorageWriteProbeTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void repeatedRealProbeKeepsTheFileAndLogCollectionExcludesIt() throws Exception {
        File directory = files.newFolder();
        File probe = new File(directory, ".write_probe");
        assertTrue(NavigationLogStorage.probeWritable(directory));
        assertTrue(probe.isFile());
        Object identity = Files.readAttributes(probe.toPath(), BasicFileAttributes.class).fileKey();
        Files.write(probe.toPath(), "old probe content".getBytes(StandardCharsets.UTF_8));
        assertTrue(NavigationLogStorage.probeWritable(directory));
        assertEquals(identity, Files.readAttributes(probe.toPath(), BasicFileAttributes.class).fileKey());
        assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(probe.toPath()));
        File log = new File(directory, "events.log");
        Files.write(log.toPath(), "real log data".getBytes(StandardCharsets.UTF_8));
        List<LogShareZip.SnapshotFile> collected = new ArrayList<>();
        LogShareZip.collectFiles(directory, "20261127", collected, new HashSet<>(), new HashSet<>());
        assertEquals(1, collected.size());
        assertEquals(log.getCanonicalFile(), collected.get(0).file.getCanonicalFile());
        assertEquals("20261127/events.log", collected.get(0).entryName);
    }

    @Test public void realIoFailureReturnsFalseWithoutDeletingTheConflictingPath() throws Exception {
        File directory = files.newFolder();
        File conflict = new File(directory, ".write_probe");
        assertTrue(conflict.mkdir());
        assertFalse(NavigationLogStorage.probeWritable(directory));
        assertTrue(conflict.isDirectory());
        File parentFile = files.newFile();
        assertFalse(NavigationLogStorage.probeWritable(parentFile));
        assertTrue(parentFile.isFile());
    }
}
