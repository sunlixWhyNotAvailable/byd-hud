package com.bydhud.app;

//keeps diagnostic events centralized so runtime, parser, and capture logs remain comparable across field tests.

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

//defines the AppEventLogger module boundary so related behavior stays readable inside one unit.
final class AppEventLogger {
    private static final String TAG = "BydHudEventLog";
    static final String EVENTS_FILE = "events.log";
    static final long MAX_FILE_BYTES = 5L * 1024L * 1024L;
    private static final Object WRITE_LOCK = new Object();
    private static final SimpleDateFormat FORMAT =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
    private static final RoutineCounts ROUTINE = new RoutineCounts();

    static final class RoutineCounts {
        private final java.util.Set<String> seen = new java.util.HashSet<>();
        private final java.util.Map<String, Long> counts = new java.util.TreeMap<>();
        private long lastSummary = -1L;
        synchronized boolean record(String kind) {
            counts.put(kind, counts.getOrDefault(kind, 0L) + 1L);
            return seen.add(kind);
        }
        synchronized String summary(long now) {
            if (lastSummary < 0L) { lastSummary = now; return ""; }
            if (now - lastSummary < 10000L || counts.isEmpty()) return "";
            String result = counts.toString();
            counts.clear(); lastSummary = now;
            return result;
        }
    }

    /** Call before constructing routine-success detail; first occurrence and errors stay visible. */
    static boolean routine(Context context, String kind) {
        boolean first = ROUTINE.record(kind);
        String counts = ROUTINE.summary(android.os.SystemClock.elapsedRealtime());
        if (!counts.isEmpty()) event(context, "routine_health counts=" + counts);
        return first || HudPrefs.isDetailedDebugArtifactsEnabled(context);
    }

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private AppEventLogger() {
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static void event(Context context, String line) {
        Log.i(TAG, line);
        WazeCaptureDebugWriter.get().appEvent(context, line);
    }

    static void retentionEvent(Context context, String line) {
        Log.i(TAG, line);
        WazeCaptureDebugWriter.get().retentionEvent(context, line);
    }

    static boolean writeEvent(
            Context context,
            String line,
            long wallClockMs,
            String targetDay) {
        return WazeCaptureDebugWriter.get().writeEventSynchronously(
                context, line, wallClockMs, targetDay);
    }

    static boolean writeEventNow(
            Context context,
            String line,
            long wallClockMs,
            String targetDay) {
        return writeBatch(context, targetDay,
                java.util.Collections.singletonList(queuedEvent(line, wallClockMs)), true, true);
    }

    static String queuedEvent(String line, long wallClockMs) {
        return timestamp(wallClockMs) + " " + line + "\n";
    }

    static boolean writeBatch(Context context, String targetDay, List<String> lines) {
        return writeBatch(context, targetDay, lines, true);
    }

    static boolean writeBatch(
            Context context, String targetDay, List<String> lines, boolean requestRetention) {
        return writeBatch(context, targetDay, lines, requestRetention, false);
    }

    static boolean writeBatch(Context context, String targetDay, List<String> lines,
            boolean requestRetention, boolean durable) {
        if (context == null || targetDay == null || lines == null || lines.isEmpty()) return false;
        int index = 0;
        boolean allWritten = true;
        boolean anyWritten = false;
        while (index < lines.size()) {
            final int start = index;
            BatchAppend append = NavigationLogStorage.withReadLock(() -> {
                File destination;
                try { destination = file(context, targetDay, EVENTS_FILE); }
                catch (RuntimeException error) {
                    NavigationLogStorage.invalidatePublicRootCache();
                    WazeCaptureDebugWriter.recordWriteFailure("events target: " + Log.getStackTraceString(error));
                    Log.e(TAG, "event target resolution failed", error);
                    return new BatchAppend(null, start + 1, false);
                }
                synchronized (WRITE_LOCK) {
                    int next = start;
                    try {
                        long projectedLength = destination.isFile() ? destination.length() : 0L;
                        List<String> chunk = new ArrayList<>();
                        while (next < lines.size()) {
                            String line = lines.get(next++);
                            chunk.add(line);
                            projectedLength += JournalTextBatch.byteCount(line);
                            if (projectedLength > MAX_FILE_BYTES) break;
                        }
                        JournalTextBatch.append(destination, chunk, durable);
                        return new BatchAppend(destination, next, true);
                    } catch (IOException | RuntimeException error) {
                        NavigationLogStorage.invalidatePublicRootCache();
                        WazeCaptureDebugWriter.recordWriteFailure("events append: " + Log.getStackTraceString(error));
                        Log.e(TAG, "write failed: " + destination.getAbsolutePath(), error);
                        return new BatchAppend(destination, Math.max(start + 1, next), false);
                    }
                }
            });
            if (!append.written) {
                allWritten = false;
            } else {
                anyWritten = true;
                WazeCaptureDebugWriter.recordWriteSuccess();
            }
            index = append.nextIndex;
            if (append.written && append.file != null
                    && append.file.length() > MAX_FILE_BYTES
                    && !NavigationLogStorage.holdsTopologyRead()) {
                NavCaptureStore.rotate(append.file);
            }
        }
        if (requestRetention && anyWritten) {
            if (context instanceof ShellWorkContext && SHELL_WRITER_LOGGED.compareAndSet(false, true))
                Log.i(TAG, "app_event shell writer pid=" + android.os.Process.myPid() + " uid=" + android.os.Process.myUid());
            NavigationLogStorage.enforceNavCaptureRetention(context);
        }
        return allWritten;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean SHELL_WRITER_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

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
    static File logDir(Context context) {
        return NavigationLogStorage.logsDir(context);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static File file(Context context, String targetDay, String name) {
        return new File(NavigationLogStorage.logsDir(context, targetDay), name);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String timestamp(long wallClockMs) {
        synchronized (FORMAT) {
            return FORMAT.format(new Date(wallClockMs));
        }
    }

}
