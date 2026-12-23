package com.bydhud.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Exercises journal batching and rotation against ordinary temporary files. */
public final class JournalTextBatchTest {
    @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test public void durableAppendFlushesFullRecordsAndPreservesExistingFile() throws Exception {
        File file = new File(temporaryFolder.newFolder(), "durable.jsonl");
        assertTrue(JournalTextBatch.append(file, Collections.singletonList("earlier\n")));
        String large = repeat('d', 70 * 1024) + "\n";
        assertTrue(JournalTextBatch.append(file, Arrays.asList(large, "last\n"), true));
        assertArrayEquals(("earlier\n" + large + "last\n").getBytes(Charset.defaultCharset()),
                Files.readAllBytes(file.toPath()));
    }

    @Test(expected = java.io.IOException.class)
    public void durableAppendPropagatesRealOpenFailure() throws Exception {
        JournalTextBatch.append(temporaryFolder.newFolder(),
                Collections.singletonList("not acknowledged\n"), true);
    }

    @Test public void appendPreservesOrderAndDoesNotTruncateOversizedRecord() throws Exception {
        File file = new File(temporaryFolder.newFolder(), "records.jsonl");
        String oversized = repeat('x', 70 * 1024) + "\n";
        String expected = "first\n" + oversized + "last\n";

        assertTrue(JournalTextBatch.append(file,
                Arrays.asList("first\n", oversized, "last\n")));

        assertArrayEquals(expected.getBytes(Charset.defaultCharset()), Files.readAllBytes(file.toPath()));
    }

    @Test public void rotationKeepsLegacyShardsAndUsesRestartSafePartSequence() throws Exception {
        File directory = temporaryFolder.newFolder();
        File file = new File(directory, AppEventLogger.EVENTS_FILE);
        File legacyOne = new File(directory, file.getName() + ".1");
        File legacyThree = new File(directory, file.getName() + ".3");
        Files.write(legacyOne.toPath(), "legacy one\n".getBytes(Charset.defaultCharset()));
        Files.write(legacyThree.toPath(), "legacy three\n".getBytes(Charset.defaultCharset()));
        String first = repeat('r', (int) AppEventLogger.MAX_FILE_BYTES + 1);
        assertTrue(JournalTextBatch.append(file, Collections.singletonList(first)));
        assertTrue(NavCaptureStore.rotate(file));

        String second = "second\n";
        assertTrue(JournalTextBatch.append(file, Collections.singletonList(second)));
        assertTrue(NavCaptureStore.rotate(file));

        File partSeven = new File(directory, file.getName() + ".part-7");
        Files.write(partSeven.toPath(), "previous process\n".getBytes(Charset.defaultCharset()));
        String third = "third\n";
        assertTrue(JournalTextBatch.append(file, Collections.singletonList(third)));
        assertTrue(NavCaptureStore.rotate(file));

        assertArrayEquals(first.getBytes(Charset.defaultCharset()),
                Files.readAllBytes(new File(directory, file.getName() + ".part-1").toPath()));
        assertArrayEquals(second.getBytes(Charset.defaultCharset()),
                Files.readAllBytes(new File(directory, file.getName() + ".part-2").toPath()));
        assertArrayEquals("previous process\n".getBytes(Charset.defaultCharset()),
                Files.readAllBytes(partSeven.toPath()));
        assertArrayEquals(third.getBytes(Charset.defaultCharset()),
                Files.readAllBytes(new File(directory, file.getName() + ".part-8").toPath()));
        assertArrayEquals("legacy one\n".getBytes(Charset.defaultCharset()),
                Files.readAllBytes(legacyOne.toPath()));
        assertArrayEquals("legacy three\n".getBytes(Charset.defaultCharset()),
                Files.readAllBytes(legacyThree.toPath()));
        assertTrue(file.isFile());
        assertEquals(0L, file.length());
        // A second rotation queued behind the first must not move the new empty file.
        assertFalse(NavCaptureStore.rotate(file));
        assertFalse(new File(directory, file.getName() + ".part-9").exists());
    }

    @Test public void exportCollectorKeepsNumericAndPartJsonlShards() throws Exception {
        File day = temporaryFolder.newFolder("20261026");
        File logs = new File(day, NavigationLogStorage.LOGS_DIR);
        assertTrue(logs.mkdir());
        File active = new File(logs, "raw_nav_events.jsonl");
        File oldShard = new File(logs, "raw_nav_events.jsonl.12");
        File partShard = new File(logs, "raw_nav_events.jsonl.part-13");
        Files.write(active.toPath(), "active\n".getBytes(Charset.defaultCharset()));
        Files.write(oldShard.toPath(), "old\n".getBytes(Charset.defaultCharset()));
        Files.write(partShard.toPath(), "part\n".getBytes(Charset.defaultCharset()));

        java.util.List<LogShareZip.SnapshotFile> files = new java.util.ArrayList<>();
        LogShareZip.collectFiles(day, day.getName(), files,
                new java.util.HashSet<>(), new java.util.HashSet<>());

        assertEquals(3, files.size());
        assertTrue(files.stream().anyMatch(file -> file.entryName.endsWith("raw_nav_events.jsonl")));
        assertTrue(files.stream().anyMatch(file -> file.entryName.endsWith("raw_nav_events.jsonl.12")));
        assertTrue(files.stream().anyMatch(file -> file.entryName.endsWith(
                "raw_nav_events.jsonl.part-13")));
        assertTrue(LogShareZip.appendLog(partShard));
    }

    @Test public void shellRecoveryContextTerminatorDoesNotMarkExportPartial() throws Exception {
        String label = "u:r:shell:s0";
        assertEquals(label, FailureDiagnostics.selinuxContextForLog(label));
        assertEquals("u:r:\0shell:s0\\0", FailureDiagnostics.selinuxContextForLog("u:r:\0shell:s0\0"));
        File source = temporaryFolder.newFile("shell-runtime-recovery-1.log");
        String line = "proxySelinux=" + FailureDiagnostics.selinuxContextForLog(label + "\0") + "\n";
        Files.write(source.toPath(), line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        File staging = temporaryFolder.newFolder();
        String entry = "day/logs/" + source.getName();
        List<String> omissions = new ArrayList<>(), corruptions = new ArrayList<>();
        List<LogShareZip.SnapshotFile> copied = LogShareZip.inspectSnapshotSources(
                Collections.singletonList(new LogShareZip.SnapshotFile(source, entry, source.length())),
                omissions, corruptions, null);
        assertArrayEquals("proxySelinux=u:r:shell:s0\\0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                archiveEntry(copied, entry));
        JSONObject health = new JSONObject().put("lossObserved", false);
        LogShareZip.addWriterStatus(staging, copied, Collections.singletonList("day"), true, true,
                new JSONObject().put("generatedAt", 1_700_000_000_000L), omissions, corruptions, health);
        assertEquals("FULL", health.getString("collectionOutcome"));
    }

    @Test public void exportPreservesNulDamagedLogsAndMarksRecordingIncomplete() throws Exception {
        File source = temporaryFolder.newFile("0001.bin");
        byte[] bytes = (repeat('a', 65_534) + "\0\0\0\0\nlast record").getBytes(Charset.defaultCharset());
        Files.write(source.toPath(), bytes);
        File binary = temporaryFolder.newFile("capture.png");
        Files.write(binary.toPath(), new byte[]{1, 0, 2, 0});
        LogShareZip.SnapshotFile captured = new LogShareZip.SnapshotFile(
                new File(source.getParentFile(), "raw.jsonl"), "day/logs/raw.jsonl", 0);
        captured.captured = "before\0after\n".getBytes(Charset.defaultCharset());
        File staging = temporaryFolder.newFolder();
        List<String> omissions = new ArrayList<>(), corruptions = new ArrayList<>();
        List<LogShareZip.SnapshotFile> copied = LogShareZip.inspectSnapshotSources(
                Arrays.asList(new LogShareZip.SnapshotFile(source, "day/logs/events.log.part-22", source.length()),
                        new LogShareZip.SnapshotFile(binary, "day/capture.png", binary.length()), captured),
                omissions, corruptions, null);

        assertArrayEquals(bytes, archiveEntry(copied, "day/logs/events.log.part-22"));
        assertArrayEquals(bytes, Files.readAllBytes(source.toPath()));
        assertArrayEquals(new byte[]{1, 0, 2, 0}, archiveEntry(copied, "day/capture.png"));
        assertArrayEquals(captured.captured, archiveEntry(copied, "day/logs/raw.jsonl"));
        assertTrue(omissions.isEmpty());
        assertEquals(2, corruptions.size());
        assertTrue(corruptions.get(0).contains("day/logs/events.log.part-22: NUL bytes=4 firstByteOffset=65534"));
        assertTrue(corruptions.get(1).contains("day/logs/raw.jsonl: NUL bytes=1 firstByteOffset=6"));
        JSONObject report = new JSONObject().put("generatedAt", 1_700_000_000_000L);
        assertTrue(LogShareZip.addWriterStatus(staging, copied, Collections.singletonList("day"),
                true, true, report, omissions, corruptions,
                new JSONObject().put("lossObserved", false)));
        File statusFile = new File(staging, NavigatorPatchReportStore.exportDirectory(report) + "recording-status.json");
        JSONObject status = new JSONObject(new String(Files.readAllBytes(statusFile.toPath()),
                java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("PARTIAL", status.getString("collectionOutcome"));
        assertEquals("INCOMPLETE", status.getString("recordingStatus"));
        assertEquals(2, status.getJSONArray("corruptedFiles").length());
        assertEquals(0, status.getJSONArray("omittedOrTruncatedFiles").length());
        assertTrue(new File(statusFile.getParentFile(), "INCOMPLETE-RECORDING.txt").isFile());
    }

    @Test public void exportChecksOnlySnapshotBytesAndStillTrimsIncompleteCleanRecords() throws Exception {
        File source = temporaryFolder.newFile("events.log");
        byte[] original = "complete\npartial\0later\n".getBytes(Charset.defaultCharset());
        Files.write(source.toPath(), original);
        File staging = temporaryFolder.newFolder();
        List<String> omissions = new ArrayList<>(), corruptions = new ArrayList<>();
        List<LogShareZip.SnapshotFile> inspected = LogShareZip.inspectSnapshotSources(
                Collections.singletonList(new LogShareZip.SnapshotFile(source, "events.log", 16)),
                omissions, corruptions, null);
        assertArrayEquals("complete\n".getBytes(Charset.defaultCharset()),
                archiveEntry(inspected, "events.log"));
        assertArrayEquals(original, Files.readAllBytes(source.toPath()));
        assertTrue(corruptions.isEmpty());
        assertEquals(Collections.singletonList("events.log: incomplete trailing record omitted"), omissions);
    }

    @Test public void fileProgressAndSnapshotBoundaryRemainConsistentDuringRotation() throws Exception {
        String dayName = "20261223";
        File day = temporaryFolder.newFolder(dayName);
        File live = new File(day, "events.log");
        byte[] original = "first record\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(live.toPath(), original);
        for (int i = 0; i < 96; i++) {
            Files.write(new File(day, "map-" + i + ".png").toPath(), new byte[]{1, 0, 2, (byte) i});
        }
        List<LogShareZip.SnapshotFile> selected = new ArrayList<>();
        java.util.concurrent.ExecutorService writer = java.util.concurrent.Executors.newSingleThreadExecutor();
        NavigationLogStorage.withWriteLock(() -> NavigationLogStorage.pinExportDays(Collections.singletonList(dayName)));
        try {
            LogShareZip.collectFiles(day, dayName, selected, new java.util.HashSet<>(), new java.util.HashSet<>());
            assertEquals(97, selected.size());
            writer.submit(() -> {
                // The real writer can append and return from the deferred rotation
                // while an export still owns its day pin.
                assertTrue(JournalTextBatch.append(live, Collections.singletonList("later record\n"), true));
                assertTrue(!NavCaptureStore.rotate(live));
                return null;
            }).get(5, java.util.concurrent.TimeUnit.SECONDS);
            List<String> omissions = new ArrayList<>(), corruptions = new ArrayList<>();
            List<Integer> verification = new ArrayList<>(), compression = new ArrayList<>();
            List<LogShareZip.SnapshotFile> inspected = LogShareZip.inspectSnapshotSources(
                    selected, omissions, corruptions, (done, total) -> {
                        assertEquals(selected.size(), total);
                        verification.add(done);
                    });
            assertEquals(Arrays.asList(0, 32, 64, 96, 97), verification);
            assertEquals(selected.size(), inspected.size());
            assertTrue(omissions.isEmpty());
            assertTrue(corruptions.isEmpty());
            File archive = temporaryFolder.newFile();
            LogShareZip.writeZip(archive, inspected, null,
                    new JSONObject().put("generatedAt", 1_700_000_000_000L), (done, total) -> {
                        assertEquals(inspected.size(), total);
                        compression.add(done);
                    });
            assertEquals(verification, compression);
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive);
                 java.io.InputStream input = zip.getInputStream(zip.getEntry(dayName + "/events.log"))) {
                assertArrayEquals(original, input.readAllBytes());
            }
            assertEquals("first record\nlater record\n",
                    new String(Files.readAllBytes(live.toPath()), java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            writer.shutdownNow();
            NavigationLogStorage.unpinExportDays(Collections.singletonList(dayName));
        }
        assertTrue(live.isFile());
        assertEquals(0L, live.length());
        assertArrayEquals("first record\nlater record\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Files.readAllBytes(new File(day, "events.log.part-1").toPath()));
    }

    @Test public void archivesAllSelectedFilesWithoutASecondStagingCopy() throws Exception {
        // Full-day stress mode is opt-in so routine unit tests remain fast.
        boolean full = "1".equals(System.getenv("BYD_HUD_FULL_EXPORT_TEST"));
        int count = full ? 13_300 : 130;
        int smallSize = full ? 15_800 : 64;
        File snapshots = temporaryFolder.newFolder("registered");
        byte[] small = new byte[smallSize];
        new java.util.Random(19).nextBytes(small);
        List<LogShareZip.SnapshotFile> sources = new ArrayList<>();
        for (int i = 0; i < count - 1; i++) {
            File source = new File(snapshots, i + ".bin");
            Files.write(source.toPath(), small);
            sources.add(new LogShareZip.SnapshotFile(source, "day/map/" + i + ".png", small.length));
        }
        File large = new File(snapshots, "large.bin");
        long totalBytes = full ? 819L * 1024 * 1024 : (long) (count - 1) * smallSize + 2_000;
        long largeLength = totalBytes - (long) (count - 1) * smallSize;
        try (java.io.RandomAccessFile out = new java.io.RandomAccessFile(large, "rw")) {
            out.setLength(largeLength);
        }
        sources.add(new LogShareZip.SnapshotFile(large, "day/large.bin", largeLength));
        List<String> omissions = new ArrayList<>(), corruptions = new ArrayList<>();
        List<LogShareZip.SnapshotFile> inspected = LogShareZip.inspectSnapshotSources(
                sources, omissions, corruptions, null);
        assertEquals(count, inspected.size());
        assertTrue(omissions.isEmpty());
        assertTrue(corruptions.isEmpty());
        // No second snapshot or data copy has been created.
        assertEquals(count, snapshots.listFiles().length);
        File archive = temporaryFolder.newFile();
        LogShareZip.writeZip(archive, inspected, null, new JSONObject().put("generatedAt", 1_700_000_000_000L));
        long archivedBytes = 0L;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive)) {
            byte[] buffer = new byte[64 * 1024];
            for (LogShareZip.SnapshotFile source : inspected) {
                java.util.zip.ZipEntry entry = zip.getEntry(source.entryName);
                assertEquals(source.length, entry.getSize());
                try (java.io.InputStream in = zip.getInputStream(entry)) {
                    if (source.file.equals(large)) {
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            for (int i = 0; i < n; i++) if (buffer[i] != 0)
                                throw new AssertionError("Unexpected nonzero byte in large fixture");
                            archivedBytes += n;
                        }
                    } else {
                        byte[] actual = in.readAllBytes();
                        assertArrayEquals(small, actual);
                        archivedBytes += actual.length;
                    }
                }
            }
        }
        assertEquals(totalBytes, archivedBytes);
        System.out.println("Full-day export fixture: " + count + " files, " + archivedBytes + " verified bytes");
    }


    private byte[] archiveEntry(List<LogShareZip.SnapshotFile> files, String name) throws Exception {
        File archive = temporaryFolder.newFile();
        LogShareZip.writeZip(archive, files, null, new JSONObject().put("generatedAt", 1_700_000_000_000L));
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive);
             java.io.InputStream input = zip.getInputStream(zip.getEntry(name))) {
            return input.readAllBytes();
        }
    }

    private static String repeat(char value, int count) {
        char[] characters = new char[count];
        Arrays.fill(characters, value);
        return new String(characters);
    }
}
