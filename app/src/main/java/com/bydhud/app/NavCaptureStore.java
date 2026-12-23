package com.bydhud.app;

//writes navigation evidence to dated folders so parser regressions can be reproduced from field data.

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

//defines the NavCaptureStore module boundary so related behavior stays readable inside one unit.
final class NavCaptureStore {
    private static final String TAG = "BydHudNavCapture";
    private static final String RAW_EVENTS_FILE = "raw_nav_events.jsonl";
    private static final String SNAPSHOTS_FILE = "nav_snapshots.jsonl";
    private static final String SOMEIP_TX_FILE = "someip_tx.jsonl";
    private static final String TBT_TX_FILE = "tbt_tx.jsonl";
    private static final SimpleDateFormat LOCAL_TS_FORMAT =
            new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
    static final long MAX_LOG_BYTES = 2L * 1024L * 1024L;
    private static final Object ARTIFACT_LOCK = new Object();

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private NavCaptureStore() {
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static File logDir(Context context) {
        return NavigationLogStorage.logsDir(context);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static String todayDir() {
        return todayDir(System.currentTimeMillis());
    }

    static String todayDir(long wallClockMs) {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date(wallClockMs));
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static void rawEvent(Context context, String channel, String packageName, String payload) {
        WazeCaptureDebugWriter.get().rawEvent(context, channel, packageName, payload);
    }

    static boolean directRawEvent(
            Context context,
            DirectSessionLog session,
            String channel,
            String packageName,
            String payload,
            long eventElapsedMs,
            long eventWallClockMs) {
        if (session != null && session.raw(
                channel, packageName, payload, eventElapsedMs, eventWallClockMs)) {
            return true;
        }
        return WazeCaptureDebugWriter.get().rawEvent(
                context, channel, packageName, payload, eventElapsedMs, eventWallClockMs);
    }

    static void writeRawEvent(Context context, String channel, String packageName, String payload,
            long eventElapsedMs, long eventWallClockMs, String targetDay) {
        append(context, targetDay, RAW_EVENTS_FILE, "{"
                + timeFields(eventElapsedMs, eventWallClockMs)
                + ",\"channel\":\"" + esc(channel) + "\""
                + ",\"package\":\"" + esc(packageName) + "\""
                + ",\"payload\":\"" + esc(payload) + "\""
                + "}");
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static void snapshot(Context context, NavSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        WazeCaptureDebugWriter.get().snapshot(context, snapshot);
    }

    static void writeSnapshot(
            Context context,
            NavSnapshot snapshot,
            long eventElapsedMs,
            long eventWallClockMs,
            String targetDay) {
        append(context, targetDay, SNAPSHOTS_FILE, "{"
                + timeFields(eventElapsedMs, eventWallClockMs)
                + ",\"source\":\"" + snapshot.sourceApp + "\""
                + ",\"package\":\"" + esc(snapshot.packageName) + "\""
                + ",\"maneuver\":\"" + snapshot.maneuver + "\""
                + ",\"distanceMeters\":" + snapshot.distanceMeters
                + ",\"street\":\"" + esc(snapshot.streetName) + "\""
                + ",\"roundaboutExit\":" + snapshot.roundaboutExitNumber
                + ",\"lanes\":\"" + esc(snapshot.laneString) + "\""
                + ",\"confidence\":" + snapshot.confidence
                + ",\"reason\":\"" + esc(snapshot.rawReason) + "\""
                + "}");
    }

    static void writeSomeIpTx(Context context, String targetDay, String line) {
        append(context, targetDay, SOMEIP_TX_FILE, line);
    }

    static void writeTbtTx(Context context, String targetDay, String line) {
        append(context, targetDay, TBT_TX_FILE, line);
    }

    static void writeUserSettings(Context context, String targetDay, String line) {
        append(context, targetDay, UserSettingsDiagnostics.FILE_NAME, line);
    }

    //keeps elapsed and wall-clock times together so pulled raw logs can be correlated without anchor math.
    static String timeFields(long elapsedRealtimeMs, long wallMs) {
        return "\"t\":" + Math.max(0L, elapsedRealtimeMs)
                + ",\"ts\":" + wallMs
                + ",\"localTs\":\"" + esc(localTimestamp(wallMs)) + "\"";
    }

    //keeps SimpleDateFormat behind one lock because navigation events can arrive from multiple services.
    private static String localTimestamp(long wallMs) {
        synchronized (LOCAL_TS_FORMAT) {
            return LOCAL_TS_FORMAT.format(new Date(wallMs));
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void append(
            Context context,
            String targetDay,
            String fileName,
            String line) {
        if (WazeCaptureDebugWriter.captureNavigationText(context, targetDay, fileName, line)) return;
        writeBatch(context, targetDay, fileName, Collections.singletonList(line + '\n'), false);
    }

    static boolean writeBatch(
            Context context, String targetDay, String fileName, List<String> lines, boolean durable) {
        if (context == null || fileName == null || lines == null || lines.isEmpty()) return false;
        int index = 0;
        boolean allWritten = true;
        while (index < lines.size()) {
            final int start = index;
            BatchAppend append = NavigationLogStorage.withReadLock(() -> {
                File directory;
                try { directory = NavigationLogStorage.logsDir(context, targetDay); }
                catch (RuntimeException error) {
                    NavigationLogStorage.invalidatePublicRootCache();
                    WazeCaptureDebugWriter.recordWriteFailure("append target: " + Log.getStackTraceString(error));
                    Log.e(TAG, "append target failed", error);
                    return new BatchAppend(null, start + 1, false);
                }
                // Images acquire topology before this monitor; rotation must happen after both are released.
                synchronized (NavCaptureStore.class) {
                    int next = start;
                    File target = null;
                    try {
                        target = new File(directory, fileName);
                        long projectedLength = target.isFile() ? target.length() : 0L;
                        List<String> chunk = new ArrayList<>();
                        while (next < lines.size()) {
                            String line = lines.get(next++);
                            chunk.add(line);
                            projectedLength += JournalTextBatch.byteCount(line);
                            if (projectedLength > MAX_LOG_BYTES) break;
                        }
                        JournalTextBatch.append(target, chunk, durable);
                        return new BatchAppend(target, next, true);
                    } catch (IOException | RuntimeException error) {
                        NavigationLogStorage.invalidatePublicRootCache();
                        WazeCaptureDebugWriter.recordWriteFailure("append: " + Log.getStackTraceString(error));
                        Log.e(TAG, "append failed "
                                + (target == null ? fileName : target.getAbsolutePath()), error);
                        return new BatchAppend(target, Math.max(start + 1, next), false);
                    }
                }
            });
            if (append.written) {
                WazeCaptureDebugWriter.recordWriteSuccess();
            } else {
                allWritten = false;
            }
            index = append.nextIndex;
            if (append.written && append.file != null && rotateIfNeeded(append.file)) {
                NavigationLogStorage.enforceNavCaptureRetention(context);
            }
        }
        return allWritten;
    }

    private static final class BatchAppend {
        final File file;
        final int nextIndex;
        final boolean written;

        BatchAppend(File file, int nextIndex, boolean written) {
            this.file = file;
            this.nextIndex = nextIndex;
            this.written = written;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static boolean rotateIfNeeded(File file) {
        if (!shouldRotate(file.length()) || NavigationLogStorage.holdsTopologyRead()) {
            return false;
        }
        return rotate(file);
    }

    static String directArtifactFileName(String kind, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        String hash = sha256(bytes);
        if (hash.isEmpty()) {
            return "";
        }
        String safeKind = kind == null ? "artifact"
                : kind.replaceAll("[^A-Za-z0-9_-]", "_");
        return safeKind + "-" + hash + ".png";
    }

    static String writeDirectArtifactFileIfAbsent(
            File dir, String fileName, byte[] bytes) {
        if (dir == null || fileName == null
                || !fileName.matches("[A-Za-z0-9_-]+-[0-9a-f]{64}\\.png")
                || bytes == null || bytes.length == 0) {
            return "";
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            WazeCaptureDebugWriter.recordWriteFailure("artifact directory unavailable: " + dir);
            return "";
        }
        File file = new File(dir, fileName);
        try {
            synchronized (ARTIFACT_LOCK) {
                AtomicArtifactFile.publish(file, bytes);
            }
            WazeCaptureDebugWriter.recordWriteSuccess();
            return fileName;
        } catch (IOException | RuntimeException e) {
            NavigationLogStorage.invalidatePublicRootCache();
            WazeCaptureDebugWriter.recordWriteFailure("artifact: " + Log.getStackTraceString(e));
            Log.e(TAG, "direct artifact failed " + file.getAbsolutePath(), e);
            return "";
        } finally {
            NavigationLogStorage.markStorageFileChanged(file);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                out.append(String.format(Locale.US, "%02x", value & 0xff));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    //preserves every same-day shard; the dated parent directory resets the sequence naturally.
    static boolean rotate(File file) {
        return NavigationLogStorage.withWriteLock(() -> rotateLocked(file));
    }

    private static boolean rotateLocked(File file) {
        // A caller that waited for the lock may find the file already rotated and empty.
        if (file == null || file.length() == 0L || file.getParentFile() == null) {
            return false;
        }
        if (NavigationLogStorage.deferExportRotation(file, () -> rotate(file))) return false;
        final long highestSuffix;
        try {
            highestSuffix = highestRotatedSuffix(file);
        } catch (IOException | RuntimeException error) {
            WazeCaptureDebugWriter.recordWriteFailure("rotate suffix scan failed: " + error);
            Log.e(TAG, "rotate suffix scan failed: " + file.getAbsolutePath(), error);
            return false;
        }
        if (highestSuffix == Long.MAX_VALUE) {
            WazeCaptureDebugWriter.recordWriteFailure("rotate suffix exhausted");
            Log.w(TAG, "rotate suffix exhausted: " + file.getAbsolutePath());
            return false;
        }
        long suffix = highestSuffix + 1L;
        File rotated;
        while (true) {
            rotated = rotatedFile(file, suffix);
            try {
                Files.move(file.toPath(), rotated.toPath());
                NavigationLogStorage.markStoragePathMoved(file, rotated);
                break;
            } catch (FileAlreadyExistsException collision) {
                if (suffix == Long.MAX_VALUE) {
                    WazeCaptureDebugWriter.recordWriteFailure("rotate suffix exhausted");
                    Log.e(TAG, "rotate suffix exhausted: " + file.getAbsolutePath(), collision);
                    return false;
                }
                suffix++;
            } catch (IOException | RuntimeException error) {
                NavigationLogStorage.markStorageFileChanged(file);
                NavigationLogStorage.markStorageFileChanged(rotated);
                WazeCaptureDebugWriter.recordWriteFailure(
                        "rotate shard failed: " + rotated.getName() + ": " + error);
                Log.e(TAG, "rotate shard failed " + file.getAbsolutePath()
                        + " -> " + rotated.getAbsolutePath(), error);
                return false;
            }
        }
        try {
            if (!file.createNewFile() && !file.exists()) {
                WazeCaptureDebugWriter.recordWriteFailure("create active log failed");
                Log.w(TAG, "create active log failed: " + file.getAbsolutePath());
            }
        } catch (IOException e) {
            WazeCaptureDebugWriter.recordWriteFailure("create active log: " + e);
            Log.e(TAG, "create active log failed " + file.getAbsolutePath(), e);
        } finally {
            NavigationLogStorage.markStorageFileChanged(file);
        }
        return true;
    }

    private static long highestRotatedSuffix(File file) throws IOException {
        String prefix = file.getName() + ".part-";
        File[] siblings = file.getParentFile().listFiles();
        if (siblings == null) {
            throw new IOException("cannot enumerate rotation directory: "
                    + file.getParentFile().getAbsolutePath());
        }
        long highest = 0L;
        for (File sibling : siblings) {
            if (sibling == null || !sibling.isFile()) {
                continue;
            }
            String name = sibling.getName();
            if (!name.startsWith(prefix)) {
                continue;
            }
            String suffix = name.substring(prefix.length());
            try {
                long value = Long.parseLong(suffix);
                if (value > highest) {
                    highest = value;
                }
            } catch (NumberFormatException ignored) {
                // Ignore non-numeric artifacts such as manual backups.
            }
        }
        return highest;
    }

    private static File rotatedFile(File file, long suffix) {
        return new File(file.getParentFile(), file.getName() + ".part-" + suffix);
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    static boolean shouldRotate(long byteCount) {
        return byteCount > MAX_LOG_BYTES;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static String esc(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    builder.append("\\\\");
                    break;
                case '"':
                    builder.append("\\\"");
                    break;
                case '\b':
                    builder.append("\\b");
                    break;
                case '\f':
                    builder.append("\\f");
                    break;
                case '\n':
                    builder.append("\\n");
                    break;
                case '\r':
                    builder.append("\\r");
                    break;
                case '\t':
                    builder.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        appendHexControl(builder, c);
                    } else {
                        builder.append(c);
                    }
                    break;
            }
        }
        return builder.toString();
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void appendHexControl(StringBuilder builder, char c) {
        final String hex = "0123456789ABCDEF";
        builder.append("\\u00");
        builder.append(hex.charAt((c >> 4) & 0x0F));
        builder.append(hex.charAt(c & 0x0F));
    }
}
