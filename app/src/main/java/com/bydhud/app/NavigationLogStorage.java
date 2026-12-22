package com.bydhud.app;

//rotates navigation logs so long trips and idle runtime do not exhaust device storage.

import android.Manifest;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

//defines the NavigationLogStorage module boundary so related behavior stays readable inside one unit.
final class NavigationLogStorage {
    static final String ROOT_DIR = "BYD-HUD";
    static final String LOGS_DIR = "logs";
    static final String LOGCAT_DIR = "logcat";
    static final String WAZE_CROP_DIR = "waze-crop";
    static final String WAZE_DIRECT_DIR = "waze-direct";
    static final String GMAPS_DIRECT_DIR = "gmaps-direct";

    private static final String TAG = "BydHudLogStorage";
    private static final String PUBLIC_ROOT = "/sdcard/Documents/" + ROOT_DIR;
    private static final String WRITE_PROBE = ".write_probe";
    private static final Object PUBLIC_DIR_CACHE_LOCK = new Object();
    private static final Map<String, CachedDir> PUBLIC_DIR_CACHE = new HashMap<>();
    private static final Object RETENTION_WORKER_LOCK = new Object();
    private static final NavigationStorageInventory USAGE = new NavigationStorageInventory();
    private static final Object USAGE_REFRESH_LOCK = new Object();
    private static final Object TOMBSTONE_CLEANUP_LOCK = new Object();
    private static final Object ACTIVE_DIRECT_SESSION_LOCK = new Object();
    private static final Set<String> ACTIVE_DIRECT_SESSIONS = new HashSet<>();
    private static final ReentrantReadWriteLock TOPOLOGY_GATE =
            new ReentrantReadWriteLock(true);
    private static final Map<String, Integer> EXPORT_PINS = new HashMap<>();
    private static final Map<File, Runnable> DEFERRED_ROTATIONS = new LinkedHashMap<>();
    private static final Map<Thread, LockHold> LOCK_OWNERS = new LinkedHashMap<>();
    private static final class LockHold {
        final long started = System.nanoTime();
        final String operation = WazeCaptureDebugWriter.currentOperation();
        int depth = 1;
    }
    private static final java.util.concurrent.atomic.AtomicLong COMPLETED_OPERATIONS = new java.util.concurrent.atomic.AtomicLong();

    // Call under the topology writer lock; appends remain free after the inventory snapshot.
    static void pinExportDays(List<String> days) {
        for (String day : days) EXPORT_PINS.put(day, EXPORT_PINS.getOrDefault(day, 0) + 1);
    }
    static void unpinExportDays(List<String> days) {
        withWriteLock(() -> {
            for (String day : days) {
                int count = EXPORT_PINS.getOrDefault(day, 0);
                if (count <= 1) EXPORT_PINS.remove(day); else EXPORT_PINS.put(day, count - 1);
            }
            List<Runnable> ready = new ArrayList<>();
            java.util.Iterator<Map.Entry<File, Runnable>> it = DEFERRED_ROTATIONS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<File, Runnable> item = it.next();
                if (!pinnedFile(item.getKey())) { ready.add(item.getValue()); it.remove(); }
            }
            for (Runnable rotation : ready) rotation.run();
        });
    }
    private static boolean pinnedFile(File file) {
        for (File part = file; part != null; part = part.getParentFile())
            if (EXPORT_PINS.containsKey(part.getName()) || ShellWorkClient.pinsDay(part.getName())) return true;
        return false;
    }
    static boolean deferExportRotation(File file, Runnable rotation) {
        if (!pinnedFile(file)) return false;
        DEFERRED_ROTATIONS.put(file, rotation);
        return true;
    }
    private static void trackLock() {
        synchronized (LOCK_OWNERS) {
            LockHold owner = LOCK_OWNERS.get(Thread.currentThread());
            if (owner == null) LOCK_OWNERS.put(Thread.currentThread(), new LockHold());
            else owner.depth++;
        }
    }
    private static void trackUnlock() {
        synchronized (LOCK_OWNERS) {
            LockHold owner = LOCK_OWNERS.get(Thread.currentThread());
            if (owner != null && --owner.depth == 0) {
                LOCK_OWNERS.remove(Thread.currentThread()); COMPLETED_OPERATIONS.incrementAndGet();
            }
        }
    }
    static long completedOperations() { return COMPLETED_OPERATIONS.get(); }
    static org.json.JSONArray lockDiagnostics() throws org.json.JSONException {
        org.json.JSONArray owners = new org.json.JSONArray();
        synchronized (LOCK_OWNERS) {
            for (Map.Entry<Thread, LockHold> owner : LOCK_OWNERS.entrySet()) {
                owners.put(new org.json.JSONObject().put("thread", owner.getKey().getName())
                        .put("heldMs", (System.nanoTime() - owner.getValue().started) / 1000000)
                        .put("depth", owner.getValue().depth).put("operation", owner.getValue().operation));
            }
        }
        return owners;
    }
    private static final long BYTES_PER_GB = 1024L * 1024L * 1024L;
    private static final long RETENTION_MIN_INTERVAL_MS = 30000L;
    private static long lastDayReviewNanos; // guarded by USAGE_REFRESH_LOCK
    private static final long RETENTION_BATCH_FILE_LIMIT = 64L;
    private static final long RETENTION_BATCH_TIME_MS = 150L;
    private static final long RETENTION_BATCH_PAUSE_MS = 20L;
    private static final long PUBLIC_DIR_CACHE_TTL_MS = 30000L;
    private static boolean retentionWorkerRunning;
    private static RetentionRequest pendingRetentionRequest;
    private static long lastRetentionCompletedMs;
    private static boolean tombstoneCleanupRunning;

    //stores resolved public/fallback roots briefly so hot paths avoid repeated storage probing.
    private static final class CachedDir {
        final File dir;
        final boolean publicStorage;
        final boolean publicPermission;
        final long checkedMs;
        final Object fileKey;

        CachedDir(
                File dir,
                boolean publicStorage,
                boolean publicPermission,
                long checkedMs) {
            this.dir = dir;
            this.publicStorage = publicStorage;
            this.publicPermission = publicPermission;
            this.checkedMs = checkedMs;
            this.fileKey = publicStorage ? publicDirectoryKey(dir) : null;
        }
    }

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private NavigationLogStorage() {
    }

    interface LockedSupplier<T> {
        T get();
    }

    static <T> T withReadLock(LockedSupplier<T> work) {
        lockTopologyRead();
        try {
            return work.get();
        } finally {
            unlockTopologyRead();
        }
    }

    static void withReadLock(Runnable work) {
        withReadLock(() -> {
            work.run();
            return null;
        });
    }

    static <T> T withWriteLock(LockedSupplier<T> work) {
        lockTopologyWrite();
        try {
            return work.get();
        } finally {
            unlockTopologyWrite();
        }
    }

    static void withWriteLock(Runnable work) {
        withWriteLock(() -> {
            work.run();
            return null;
        });
    }

    static void lockTopologyRead() {
        TOPOLOGY_GATE.readLock().lock();
        trackLock();
    }

    static void unlockTopologyRead() {
        trackUnlock();
        TOPOLOGY_GATE.readLock().unlock();
    }

    static void lockTopologyWrite() {
        TOPOLOGY_GATE.writeLock().lock();
        trackLock();
    }

    static boolean tryLockTopologyWrite(long timeoutMs) throws InterruptedException {
        boolean acquired = TOPOLOGY_GATE.writeLock().tryLock(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (acquired) trackLock();
        return acquired;
    }

    static void unlockTopologyWrite() {
        trackUnlock();
        TOPOLOGY_GATE.writeLock().unlock();
    }

    static boolean holdsTopologyRead() {
        return TOPOLOGY_GATE.getReadHoldCount() > 0;
    }

    static final class StorageRoot {
        final File dir;
        final boolean publicStorage;
        final String archivePrefix;

        StorageRoot(File dir, boolean publicStorage, String archivePrefix) {
            this.dir = dir;
            this.publicStorage = publicStorage;
            this.archivePrefix = archivePrefix;
        }
    }

    static final class StorageDay {
        final String name;
        final long lastModified;
        final int cropSessions;
        final long bytes;
        final boolean active;
        final boolean hasPublicStorage;
        final boolean hasPrivateStorage;

        StorageDay(
                String name,
                long lastModified,
                int cropSessions,
                long bytes,
                boolean active,
                boolean hasPublicStorage,
                boolean hasPrivateStorage) {
            this.name = name;
            this.lastModified = lastModified;
            this.cropSessions = cropSessions;
            this.bytes = bytes;
            this.active = active;
            this.hasPublicStorage = hasPublicStorage;
            this.hasPrivateStorage = hasPrivateStorage;
        }
    }

    static final class StorageSnapshot {
        final List<StorageRoot> roots;
        final List<StorageDay> days;
        final long totalBytes;
        final int totalSessions;

        StorageSnapshot(
                List<StorageRoot> roots,
                List<StorageDay> days,
                long totalBytes,
                int totalSessions) {
            this.roots = roots;
            this.days = days;
            this.totalBytes = totalBytes;
            this.totalSessions = totalSessions;
        }
    }

    static final class DayRetirement {
        final boolean ok;
        final String day;
        final boolean active;
        final List<File> tombstones;
        final String detail;
        final File incidentRoot;
        final List<File> roots;

        DayRetirement(
                boolean ok,
                String day,
                boolean active,
                List<File> tombstones,
                String detail) {
            this(ok, day, active, tombstones, detail, null, Collections.emptyList());
        }

        DayRetirement(
                boolean ok,
                String day,
                boolean active,
                List<File> tombstones,
                String detail,
                File incidentRoot,
                List<File> roots) {
            this.ok = ok;
            this.day = day == null ? "" : day;
            this.active = active;
            this.tombstones = Collections.unmodifiableList(new ArrayList<>(tombstones));
            this.detail = detail == null ? "" : detail;
            this.incidentRoot = incidentRoot;
            this.roots = Collections.unmodifiableList(new ArrayList<>(roots));
        }
    }

    private static final class MutableStorageDay {
        final String name;
        long lastModified;
        int cropSessions;
        long bytes;
        boolean hasPublicStorage;
        boolean hasPrivateStorage;

        MutableStorageDay(String name) {
            this.name = name;
        }
    }

    private static final class RenamedFragment {
        final File source;
        final File tombstone;

        RenamedFragment(File source, File tombstone) {
            this.source = source;
            this.tombstone = tombstone;
        }
    }

    //defines the SessionPath module boundary so related behavior stays readable inside one unit.
    static final class SessionPath {
        final File localDir;
        final String shellDir;
        final boolean shellWritable;

        SessionPath(File localDir, String shellDir, boolean shellWritable) {
            this.localDir = localDir;
            this.shellDir = shellDir == null ? "" : shellDir;
            this.shellWritable = shellWritable;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static File storageRootDir(Context context) {
        return withReadLock(() -> publicFirstDir(context, ""));
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static File dayDir(Context context, String day) {
        return withReadLock(() -> {
            String safeDay = day != null && day.matches("\\d{8}") ? day : activeNavCaptureDay();
            File dir = new File(publicFirstDir(context, ""), safeDay);
            ensureDir(dir);
            return dir;
        });
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static File logsDir(Context context) {
        return logsDir(context, activeNavCaptureDay());
    }

    static File logsDir(Context context, String targetDay) {
        return withReadLock(() -> {
            String safeDay = targetDay != null && targetDay.matches("\\d{8}")
                    ? targetDay
                    : activeNavCaptureDay();
            File day = new File(publicFirstDir(context, ""), safeDay);
            File dir = new File(day, LOGS_DIR);
            ensureDir(dir);
            return dir;
        });
    }

    static File directCaptureDir(Context context) {
        return directCaptureDir(context, activeNavCaptureDay());
    }

    static File directCaptureDir(Context context, String targetDay) {
        return withReadLock(() -> {
            String safeDay = targetDay != null && targetDay.matches("\\d{8}")
                    ? targetDay
                    : activeNavCaptureDay();
            File day = new File(publicFirstDir(context, ""), safeDay);
            File dir = new File(day, WAZE_DIRECT_DIR);
            ensureDir(dir);
            return dir;
        });
    }

    //creates the logcat child only when LogcatRecorder explicitly starts recording.
    static File logcatDir(Context context, String startDay) {
        return withReadLock(() -> {
            String safeDay = startDay != null && startDay.matches("\\d{8}")
                    ? startDay
                    : activeNavCaptureDay();
            File dir = new File(publicFirstDir(context, ""),
                    safeDay + "/" + LOGS_DIR + "/" + LOGCAT_DIR);
            ensureDir(dir);
            return dir;
        });
    }

    //Returns roots visible to storage UI/share without creating either root or dated folders.
    static List<StorageRoot> accessibleRoots(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        return withReadLock(() -> Collections.unmodifiableList(
                new ArrayList<>(accessibleRootsLocked(context.getApplicationContext()))));
    }

    //Enumerates one consistent logical-day view; same-name fragments are merged across roots.
    static StorageSnapshot snapshotAccessibleStorage(Context context, boolean forceInventory) {
        if (context == null) {
            return new StorageSnapshot(
                    Collections.emptyList(), Collections.emptyList(), 0L, 0);
        }
        Map<String, Long> reportDays;
        try {
            reportDays = NavigatorPatchReportStore.reportDays(context.getApplicationContext());
        } catch (IOException error) {
            throw new IllegalStateException("navigator patch report days unavailable", error);
        }
        String activeDay = activeNavCaptureDay();
        String activeLogcatDay = LogcatRecorder.activeStartDay();
        Context app = context.getApplicationContext();
        List<StorageRoot> roots = withWriteLock(() -> accessibleRootsLocked(app));
        NavigationStorageInventory.Snapshot usage;
        try {
            usage = refreshUsage(app, rootFiles(roots), forceInventory, "storage");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("storage inventory interrupted", error);
        } catch (IOException error) {
            throw new IllegalStateException("storage inventory unavailable", error);
        }
        return withReadLock(() -> snapshotAccessibleStorageLocked(
                roots, activeDay, activeLogcatDay, reportDays, usage));
    }

    static void markStorageFileChanged(File path) {
        if (path != null) USAGE.markChanged(path);
    }

    static void markStoragePathMoved(File from, File to) {
        markStorageFileChanged(from);
        markStorageFileChanged(to);
    }

    private static NavigationStorageInventory.Snapshot refreshUsage(
            Context context, List<File> roots, boolean force, String reason)
            throws IOException, InterruptedException {
        long started = SystemClock.elapsedRealtime();
        long cpuStarted = SystemClock.currentThreadTimeMillis();
        try {
            NavigationStorageInventory.Snapshot result;
            synchronized (USAGE_REFRESH_LOCK) {
                markStorageFileChanged(LogcatRecorder.retentionActiveFile(context));
                markStorageFileChanged(ShanghaiTestController.retentionActiveDirectory(context));
                NavigationStorageInventory.Snapshot previous = USAGE.currentSnapshot();
                boolean review = !force && previous != null
                        && ("general".equals(reason) || "storage".equals(reason))
                        && !HudRuntimeService.isPeriodicMaintenancePaused()
                        && System.nanoTime() - lastDayReviewNanos >= previous.reviewIntervalNanos();
                File dir = ownsIndex(context) ? context.getNoBackupFilesDir() : null;
                File index = dir == null ? null : new File(dir, "navigation-day-index.bin");
                result = USAGE.refresh(roots, force, index, activeNavCaptureDay(), review,
                        failure -> logRetention(context, "storage_index_failed reason=" + reason
                                + " cause=" + Log.getStackTraceString(failure)));
                if (result.fullScan || result.restored || review) lastDayReviewNanos = System.nanoTime();
            }
            if (result.fullScan || result.restored || result.reviewed) {
                logRetention(context, "storage_inventory reason=" + reason
                        + " mode=" + result.mode() + " bytes=" + result.totalBytes
                        + " visitedFiles=" + result.visitedFiles
                        + " elapsedMs=" + (SystemClock.elapsedRealtime() - started)
                        + " cpuMs=" + (SystemClock.currentThreadTimeMillis() - cpuStarted));
            }
            return result;
        } catch (IOException | InterruptedException | RuntimeException error) {
            USAGE.invalidate();
            invalidatePublicRootCache();
            throw error;
        }
    }

    //Atomically disconnects every accessible fragment before any recursive deletion begins.
    static DayRetirement retireStorageDay(Context context, String day) {
        String safeDay = day == null ? "" : day.trim();
        if (context == null || !safeDay.matches("\\d{8}")) {
            return new DayRetirement(false, safeDay, false,
                    Collections.emptyList(), "invalid day");
        }
        Context app = context.getApplicationContext();
        boolean active = isActiveNavCaptureDay(safeDay);
        withWriteLock(() -> { });
        if (!WazeCaptureDebugWriter.get().awaitIdle()) {
            return new DayRetirement(false, safeDay, active,
                    Collections.emptyList(), "capture writer interrupted");
        }
        return withWriteLock(() -> retireStorageDayLocked(app, safeDay, active));
    }

    //Deletes only hidden tombstones produced by a successful retirement.
    static boolean deleteRetiredStorageDayAsync(
            DayRetirement retirement,
            Runnable onComplete) {
        if (retirement == null || !retirement.ok || retirement.tombstones.isEmpty()) {
            return false;
        }
        Thread worker = new Thread(() -> {
            try {
                for (File tombstone : retirement.tombstones) {
                    if (isSafeTombstone(tombstone)) {
                        deleteRecursively(tombstone, tombstone.getParentFile(), null);
                    }
                }
                boolean logsRemoved = true;
                for (File tombstone : retirement.tombstones) {
                    logsRemoved &= tombstone != null && !tombstone.exists();
                }
                if (logsRemoved && !hasLiveStorageDay(retirement.roots, retirement.day)
                        && !isProtectedStorageDay(retirement.day)) {
                    RuntimeIncidentRecorder.deleteDay(retirement.incidentRoot, retirement.day);
                }
            } finally {
                if (onComplete != null) {
                    onComplete.run();
                }
            }
        }, "BydHudDayDelete");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
        return true;
    }

    //Resumes deletions that were atomically retired before a previous process was killed.
    static void cleanupRetiredStorageDaysAsync(Context context) {
        if (context == null) {
            return;
        }
        synchronized (TOMBSTONE_CLEANUP_LOCK) {
            if (tombstoneCleanupRunning) {
                return;
            }
            tombstoneCleanupRunning = true;
        }
        Context app = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            boolean changed = false;
            try {
                List<File> tombstones = new ArrayList<>();
                for (File root : rootFiles(accessibleRootsLocked(app))) {
                    tombstones.addAll(findRetiredTombstones(root));
                }
                changed = !tombstones.isEmpty();
                for (File tombstone : tombstones) {
                    deleteRecursively(tombstone, tombstone.getParentFile(), null);
                }
            } finally {
                synchronized (TOMBSTONE_CLEANUP_LOCK) {
                    tombstoneCleanupRunning = false;
                }
                if (changed) {
                    MainActivity.requestStorageRefreshAfterMutation(
                            app, "retired-day-cleanup");
                }
            }
        }, "BydHudTombstoneCleanup");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static String publicRootPath() {
        return PUBLIC_ROOT;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static String publicLogsPath() {
        return PUBLIC_ROOT + "/<yyyymmdd>/" + LOGS_DIR;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static String publicLogcatPath() {
        return publicLogsPath() + "/" + LOGCAT_DIR;
    }

    //keeps historical crop sessions discoverable after their runtime was retired.
    static String publicWazeCropPath() {
        return PUBLIC_ROOT + "/<yyyymmdd>/" + WAZE_CROP_DIR
                + "/<session>/screen_*.png";
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static String activeNavCaptureDay() {
        return NavCaptureStore.todayDir();
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    static boolean isActiveNavCaptureDay(String day) {
        return isActiveNavCaptureDayForTest(
                day,
                activeNavCaptureDay(),
                LogcatRecorder.activeStartDay());
    }

    static boolean isActiveNavCaptureDayForTest(
            String day,
            String currentDay,
            String activeLogcatDay) {
        return day != null && (day.equals(currentDay)
                || day.equals(activeLogcatDay)
                || hasActiveDirectSessionForDay(day, activeDirectSessionsSnapshot()));
    }

    private static final java.util.concurrent.atomic.AtomicBoolean INDEX_CALLER_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static boolean ownsIndex(Context context) {
        int uid = android.os.Process.myUid();
        int owner = context.getApplicationInfo().uid;
        boolean local = uid == owner && uid != 2000 && !(context instanceof ShellWorkContext);
        if (INDEX_CALLER_LOGGED.compareAndSet(false, true)) {
            Log.i(TAG, "storage_index pid=" + android.os.Process.myPid()
                    + " uid=" + uid + " appUid=" + owner + " local=" + local);
        }
        return local;
    }

    static void reconcileShellWrites(Context context, long startedAt) {
        try {
            if (!ownsIndex(context)) return;
            RetentionRequest request = new RetentionRequest(context.getApplicationContext(),
                    retentionLimitBytes(context), "shell-work", false, null);
            request.shellDays.add(activeNavCaptureDay());
            if (startedAt > 0) request.shellDays.add(NavCaptureStore.todayDir(startedAt));
            scheduleNavCaptureRetention(request);
        } catch (RuntimeException error) {
            Log.e(TAG, "Cannot schedule shell log reconciliation", error);
        }
    }

    static void enforceNavCaptureRetention(Context context) {
        if (context == null || !ownsIndex(context)) return;
        if (!shouldRunRetentionNow()) {
            return;
        }
        scheduleNavCaptureRetention(new RetentionRequest(
                context.getApplicationContext(),
                retentionLimitBytes(context),
                "general",
                false,
                null));
    }

    //runs an explicit user-requested retention pass without blocking the UI caller.
    static void forceNavCaptureRetention(Context context, String reason, Runnable onComplete) {
        if (context == null || !ownsIndex(context)) {
            if (onComplete != null) onComplete.run();
            return;
        }
        scheduleNavCaptureRetention(new RetentionRequest(
                context.getApplicationContext(),
                retentionLimitBytes(context),
                safePathSegment(reason, "manual"),
                true,
                onComplete));
    }

    //captures one coalesced retention request so worker threads do not touch UI or capture state.
    private static final class RetentionRequest {
        final Context context;
        final long maxBytes;
        final String reason;
        final boolean force;
        final List<Runnable> completions = new ArrayList<>();
        final java.util.Set<String> shellDays = new java.util.HashSet<>();

        RetentionRequest(
                Context context,
                long maxBytes,
                String reason,
                boolean force,
                Runnable onComplete) {
            this.context = context;
            this.maxBytes = maxBytes;
            this.reason = safePathSegment(reason, "unknown");
            this.force = force;
            if (onComplete != null) completions.add(onComplete);
        }
    }

    //records coarse retention progress without per-file verbose logging.
    private static final class RetentionStats {
        final Context context;
        final long beforeBytes;
        final long maxBytes;
        final long startMs = SystemClock.elapsedRealtime();
        long deletedFiles;
        long deletedBytes;
        private long batchFiles;
        private long batchStartMs = startMs;

        RetentionStats(Context context, long beforeBytes, long maxBytes) {
            this.context = context;
            this.beforeBytes = beforeBytes;
            this.maxBytes = maxBytes;
        }

        void recordDelete(long bytes) {
            deletedFiles++;
            deletedBytes += Math.max(0L, bytes);
            batchFiles++;
            long now = SystemClock.elapsedRealtime();
            if (batchFiles >= RETENTION_BATCH_FILE_LIMIT
                    || now - batchStartMs >= RETENTION_BATCH_TIME_MS) {
                logInfo("retention_progress files=" + deletedFiles
                        + " bytesDeleted=" + deletedBytes
                        + " beforeBytes=" + beforeBytes
                        + " maxBytes=" + maxBytes
                        + " elapsedMs=" + elapsedMs());
                batchFiles = 0L;
                batchStartMs = now;
                sleepQuietly(RETENTION_BATCH_PAUSE_MS);
            }
        }

        long elapsedMs() {
            return Math.max(0L, SystemClock.elapsedRealtime() - startMs);
        }
    }

    private static final class RetentionCandidate {
        final File root;
        final List<File> members;
        final String day;
        final String kind;
        final String directSessionKey;
        final long estimatedBytes;
        final long lastModified;

        RetentionCandidate(
                File root,
                List<File> members,
                String day,
                String kind,
                String directSessionKey,
                long estimatedBytes,
                long lastModified) {
            this.root = root;
            this.members = Collections.unmodifiableList(new ArrayList<>(members));
            this.day = day == null ? "" : day;
            this.kind = kind == null ? "" : kind;
            this.directSessionKey = directSessionKey == null ? "" : directSessionKey;
            this.estimatedBytes = Math.max(0L, estimatedBytes);
            this.lastModified = lastModified;
        }

        File primary() {
            return members.isEmpty() ? null : members.get(0);
        }
    }

    private static final class DetachedCandidate {
        final List<File> tombstones;

        DetachedCandidate(List<File> tombstones) {
            this.tombstones = Collections.unmodifiableList(new ArrayList<>(tombstones));
        }
    }

    private static final class ActiveRetentionState {
        final String activeDay;
        final String activeLogcatDay;
        final Set<String> activeDirectSessions;

        ActiveRetentionState(
                String activeDay,
                String activeLogcatDay,
                Set<String> activeDirectSessions) {
            this.activeDay = activeDay == null ? "" : activeDay;
            this.activeLogcatDay = activeLogcatDay == null ? "" : activeLogcatDay;
            this.activeDirectSessions = activeDirectSessions == null
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(new HashSet<>(activeDirectSessions));
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static SessionPath navCaptureSessionDir(Context context, String sessionDir, String sessionName) {
        return withReadLock(() -> {
            String dayDir = activeNavCaptureDay();
            String safeSessionDir = safePathSegment(sessionDir, "session");
            String safeSessionName = safePathSegment(sessionName, "unknown");
            File dir = new File(publicFirstDir(context, ""),
                    dayDir + "/" + safeSessionDir + "/" + safeSessionName);
            ensureDir(dir);
            if (isUnderPublicRoot(dir)) {
                return new SessionPath(
                        dir,
                        publicRootPath() + "/" + dayDir + "/"
                                + safeSessionDir + "/" + safeSessionName,
                        true);
            }
            String shellPath = shellPathForFallback(context, dir);
            return new SessionPath(dir, shellPath, !shellPath.isEmpty());
        });
    }

    static SessionPath openDirectSession(Context context, String sessionDir, String sessionName) {
        return withReadLock(() -> {
            SessionPath path = navCaptureSessionDir(context, sessionDir, sessionName);
            String key = directSessionKey(path.localDir);
            if (!key.isEmpty()) {
                synchronized (ACTIVE_DIRECT_SESSION_LOCK) {
                    ACTIVE_DIRECT_SESSIONS.add(key);
                }
            }
            return path;
        });
    }

    static void closeDirectSession(File sessionDir) {
        withReadLock(() -> {
            String key = directSessionKey(sessionDir);
            if (!key.isEmpty()) {
                synchronized (ACTIVE_DIRECT_SESSION_LOCK) {
                    ACTIVE_DIRECT_SESSIONS.remove(key);
                }
            }
        });
    }

    //schedules retention off the capture path so parser timing is not blocked by recursive deletion.
    private static void scheduleNavCaptureRetention(RetentionRequest request) {
        if (request == null) {
            return;
        }
        synchronized (RETENTION_WORKER_LOCK) {
            if (!request.force && request.shellDays.isEmpty()
                    && (retentionWorkerRunning || !retentionIntervalElapsed())) {
                return;
            }
            if (retentionWorkerRunning) {
                if (pendingRetentionRequest != null) {
                    if (!request.force) {
                        pendingRetentionRequest.shellDays.addAll(request.shellDays);
                        return;
                    }
                    request.completions.addAll(pendingRetentionRequest.completions);
                    request.shellDays.addAll(pendingRetentionRequest.shellDays);
                }
                pendingRetentionRequest = request;
                return;
            }
            pendingRetentionRequest = request;
            retentionWorkerRunning = true;
        }
        Thread worker = new Thread(NavigationLogStorage::drainRetentionRequests,
                "BydHudNavRetention");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    //drains the latest pending retention request and coalesces bursts from capture/log writers.
    private static void drainRetentionRequests() {
        while (true) {
            RetentionRequest request;
            synchronized (RETENTION_WORKER_LOCK) {
                request = pendingRetentionRequest;
                pendingRetentionRequest = null;
                if (request == null) {
                    retentionWorkerRunning = false;
                    return;
                }
            }
            try {
                runScheduledRetention(request);
            } catch (IOException | InterruptedException | RuntimeException error) {
                USAGE.invalidate();
                logRetention(request.context, "retention_failed reason=" + request.reason
                        + " cause=" + Log.getStackTraceString(error));
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            } finally {
                synchronized (RETENTION_WORKER_LOCK) {
                    lastRetentionCompletedMs = SystemClock.elapsedRealtime();
                }
                runRetentionCompletion(request);
            }
        }
    }

    //returns UI cache refresh to the caller after worker retention finishes or defers.
    private static void runRetentionCompletion(RetentionRequest request) {
        for (Runnable completion : request.completions) {
            try {
                completion.run();
            } catch (RuntimeException error) {
                logRetention(request.context, "retention_completion_failed reason=" + request.reason
                        + " cause=" + Log.getStackTraceString(error));
            }
        }
    }

    //runs one retention pass only when storage is over limit and parser-critical work is quiet.
    private static void runScheduledRetention(RetentionRequest request)
            throws IOException, InterruptedException {
        if (request.context == null || request.maxBytes <= 0L) {
            return;
        }
        long started = SystemClock.elapsedRealtime();
        long cpuStarted = SystemClock.currentThreadTimeMillis();
        List<File> roots = rootFiles(accessibleRootsLocked(request.context,
                !request.force && request.shellDays.isEmpty()));
        for (String day : request.shellDays) {
            for (File root : roots) markStorageFileChanged(new File(root, day));
        }
        NavigationStorageInventory.Snapshot usage = refreshUsage(
                request.context, roots, request.force, request.reason);
        long visited = usage.visitedFiles;
        boolean fullInventory = usage.fullScan;
        if (usage.totalBytes > request.maxBytes) {
            roots = rootFiles(accessibleRootsLocked(request.context));
            // Recheck root identity even after a full scan; unchanged roots need no second full walk.
            usage = refreshUsage(request.context, roots, !fullInventory, "pre-delete");
            visited += usage.visitedFiles;
            fullInventory |= usage.fullScan;
        }
        long beforeBytes = usage.totalBytes;
        RetentionStats stats = new RetentionStats(request.context, beforeBytes, request.maxBytes);
        if (beforeBytes > request.maxBytes) {
            runNavCaptureRetention(
                    roots, usage,
                    activeNavCaptureDay(),
                    LogcatRecorder.retentionActiveStartDay(),
                    activeDirectSessionsSnapshot(),
                    request.maxBytes,
                    stats,
                    new File(request.context.getFilesDir(), "runtime-incidents"));
        }
        NavigationStorageInventory.Snapshot after = beforeBytes > request.maxBytes
                ? refreshUsage(request.context, roots, false, "post-delete") : usage;
        logRetention(request.context, "retention_end reason=" + request.reason
                + " mode=" + (fullInventory ? "full" : usage.mode())
                + " visitedFiles=" + visited + " filesDeleted=" + stats.deletedFiles
                + " bytesDeleted=" + stats.deletedBytes + " beforeBytes=" + beforeBytes
                + " afterBytes=" + after.totalBytes + " maxBytes=" + request.maxBytes
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - started)
                + " cpuMs=" + (SystemClock.currentThreadTimeMillis() - cpuStarted));
        if (beforeBytes > request.maxBytes && request.completions.isEmpty())
            MainActivity.requestStorageRefreshAfterMutation(request.context, "retention-" + request.reason);
    }

    private static void runNavCaptureRetention(
            List<File> roots,
            NavigationStorageInventory.Snapshot usage,
            String activeDay,
            String activeLogcatDay,
            Set<String> activeDirectSessions,
            long maxBytes,
            RetentionStats stats,
            File incidentRoot) {
        if (roots == null || roots.isEmpty() || maxBytes <= 0L) {
            return;
        }
        long beforeBytes = usage.totalBytes;
        if (beforeBytes <= maxBytes) {
            return;
        }
        List<RetentionCandidate> candidates = collectRetentionCandidates(
                roots,
                activeDay,
                activeLogcatDay,
                activeDirectSessions, usage);
        long accountedBytes = beforeBytes;
        for (RetentionCandidate candidate : candidates) {
            if (accountedBytes <= maxBytes) {
                return;
            }
            if (candidate.estimatedBytes <= 0L) continue;
            DetachedCandidate detached = detachRetentionCandidate(candidate);
            if (detached == null) {
                continue;
            }
            long deletedBefore = stats.deletedBytes;
            for (File tombstone : detached.tombstones) {
                deleteRecursively(tombstone, tombstone.getParentFile(), stats);
            }
            boolean removed = true;
            for (File tombstone : detached.tombstones) removed &= !tombstone.exists();
            if (removed && "day".equals(candidate.kind)
                    && !hasLiveStorageDay(roots, candidate.day)
                    && !isProtectedStorageDay(candidate.day)) {
                RuntimeIncidentRecorder.deleteDay(incidentRoot, candidate.day);
            }
            long deleted = Math.max(0L, stats.deletedBytes - deletedBefore);
            if (deleted > 0L) {
                logRetention(stats.context, "retention detached reason=quota kind=" + candidate.kind
                        + " path=" + candidate.primary().getAbsolutePath()
                        + " bytes=" + deleted);
                accountedBytes = Math.max(0L, accountedBytes - deleted);
            }
        }
    }

    private static List<RetentionCandidate> collectRetentionCandidates(
            List<File> roots,
            String activeDay,
            String activeLogcatDay,
            Set<String> activeDirectSessions,
            NavigationStorageInventory.Snapshot usage) {
        String safeActiveDay = safePathSegment(activeDay, "");
        String safeActiveLogcatDay = safePathSegment(activeLogcatDay, "");
        List<RetentionCandidate> days = new ArrayList<>();
        List<RetentionCandidate> directSessions = new ArrayList<>();
        List<RetentionCandidate> cropSessions = new ArrayList<>();

        for (File root : roots) {
            File[] children = root == null ? null : root.listFiles();
            if (children == null) {
                continue;
            }
            for (File child : children) {
                if (child == null || !child.isDirectory() || !isDayFolder(child)
                        || !isCanonicalDescendant(root, child, true)
                        || child.getName().equals(safeActiveDay)
                        || child.getName().equals(safeActiveLogcatDay)
                        || hasActiveDirectSessionForDay(child.getName(), activeDirectSessions)) {
                    continue;
                }
                days.add(candidateForDirectory(root, child, child.getName(), "day", "", usage));
            }

            for (File day : children) {
                if (day == null || !day.isDirectory() || !isDayFolder(day)
                        || !isCanonicalDescendant(root, day, true)) {
                    continue;
                }
                collectDirectSessionCandidates(
                        root, day, WAZE_DIRECT_DIR, activeDirectSessions, directSessions, usage);
                collectDirectSessionCandidates(
                        root, day, GMAPS_DIRECT_DIR, activeDirectSessions, directSessions, usage);
                collectHistoricalCropSessionCandidates(root, day, cropSessions, usage);
            }
        }

        Comparator<RetentionCandidate> oldestFirst = Comparator
                .comparingLong((RetentionCandidate candidate) -> candidate.lastModified)
                .thenComparing(candidate -> candidate.primary().getAbsolutePath());
        days.sort(oldestFirst);
        directSessions.sort(oldestFirst);
        cropSessions.sort(oldestFirst);

        List<RetentionCandidate> result = new ArrayList<>(
                days.size() + directSessions.size() + cropSessions.size());
        result.addAll(days);
        result.addAll(directSessions);
        result.addAll(cropSessions);
        return result;
    }

    private static void collectDirectSessionCandidates(
            File root,
            File day,
            String directDir,
            Set<String> activeDirectSessions,
            List<RetentionCandidate> candidates,
            NavigationStorageInventory.Snapshot usage) {
        File parent = new File(day, directDir);
        File[] sessions = parent.listFiles();
        if (sessions == null || !isCanonicalDescendant(day, parent, true)) {
            return;
        }
        for (File session : sessions) {
            if (session == null || !session.isDirectory()
                    || !isCanonicalDescendant(parent, session, true)) {
                continue;
            }
            String key = directSessionKey(day.getName(), directDir, session.getName());
            if (key.isEmpty() || activeDirectSessions.contains(key)) {
                continue;
            }
            candidates.add(candidateForDirectory(
                    root, session, day.getName(), "direct-session", key, usage));
        }
    }

    private static void collectHistoricalCropSessionCandidates(
            File root,
            File day,
            List<RetentionCandidate> candidates,
            NavigationStorageInventory.Snapshot usage) {
        File parent = new File(day, WAZE_CROP_DIR);
        File[] sessions = parent.listFiles();
        if (sessions == null || !isCanonicalDescendant(day, parent, true)) {
            return;
        }
        for (File session : sessions) {
            if (session == null || !session.isDirectory()
                    || !isCanonicalDescendant(parent, session, true)) {
                continue;
            }
            candidates.add(candidateForDirectory(
                    root, session, day.getName(), "crop-session", "", usage));
        }
    }

    private static RetentionCandidate candidateForDirectory(
            File root,
            File directory,
            String day,
            String kind,
            String directSessionKey,
            NavigationStorageInventory.Snapshot usage) {
        return new RetentionCandidate(
                root,
                Collections.singletonList(directory),
                day,
                kind,
                directSessionKey,
                usage.bytes(directory),
                directory.lastModified());
    }

    private static DetachedCandidate detachRetentionCandidate(
            RetentionCandidate candidate) {
        if (candidate == null || candidate.members.isEmpty()) {
            return null;
        }
        return withWriteLock(() -> {
            ActiveRetentionState active = currentActiveRetentionState();
            if (EXPORT_PINS.containsKey(candidate.day) || ShellWorkClient.pinsDay(candidate.day) || isProtectedRetentionCandidate(candidate, active)) {
                return null;
            }
            List<RenamedFragment> renamed = new ArrayList<>();
            long stamp = System.currentTimeMillis();
            for (int i = 0; i < candidate.members.size(); i++) {
                File source = candidate.members.get(i);
                if (!source.exists()) {
                    continue;
                }
                if (!isCanonicalDescendant(candidate.root, source, false)) {
                    rollbackRenamedFragments(renamed);
                    return null;
                }
                File tombstone = uniqueTombstone(
                        source.getParentFile(), candidate.day, stamp, i);
                if (!source.renameTo(tombstone)) {
                    rollbackRenamedFragments(renamed);
                    return null;
                }
                markStoragePathMoved(source, tombstone);
                renamed.add(new RenamedFragment(source, tombstone));
            }
            if (renamed.isEmpty()) {
                return null;
            }
            List<File> tombstones = new ArrayList<>();
            for (RenamedFragment fragment : renamed) {
                tombstones.add(fragment.tombstone);
            }
            return new DetachedCandidate(tombstones);
        });
    }

    private static ActiveRetentionState currentActiveRetentionState() {
        return new ActiveRetentionState(
                activeNavCaptureDay(),
                LogcatRecorder.retentionActiveStartDay(),
                activeDirectSessionsSnapshot());
    }

    private static boolean hasLiveStorageDay(List<File> roots, String day) {
        if (roots == null || day == null || !day.matches("[0-9]{8}")) return false;
        for (File root : roots) {
            File live = new File(root, day);
            if (live.isDirectory()) return true;
        }
        return false;
    }

    private static boolean isProtectedStorageDay(String day) {
        if (day == null || !day.matches("[0-9]{8}")) return true;
        return withReadLock(() -> isProtectedStorageDayLocked(day));
    }

    private static boolean isProtectedStorageDayLocked(String day) {
        return day.equals(activeNavCaptureDay())
                || day.equals(LogcatRecorder.retentionActiveStartDay())
                || hasActiveDirectSessionForDay(day, activeDirectSessionsSnapshot())
                || EXPORT_PINS.containsKey(day)
                || ShellWorkClient.pinsDay(day)
                || ShanghaiTestController.protectsStorageDay(day);
    }

    private static boolean isProtectedRetentionCandidate(
            RetentionCandidate candidate,
            ActiveRetentionState active) {
        if (ShanghaiTestController.protectsStorageDay(candidate.day)) return true;
        if ("day".equals(candidate.kind)) {
            return candidate.day.equals(active.activeDay)
                    || candidate.day.equals(active.activeLogcatDay)
                    || hasActiveDirectSessionForDay(
                            candidate.day, active.activeDirectSessions);
        }
        if ("direct-session".equals(candidate.kind)) {
            return active.activeDirectSessions.contains(candidate.directSessionKey);
        }
        return false;
    }

    //guard recursive folder scans so capture frames do not pay retention cost every time.
    private static boolean shouldRunRetentionNow() {
        synchronized (RETENTION_WORKER_LOCK) {
            return !retentionWorkerRunning && retentionIntervalElapsed();
        }
    }

    private static boolean retentionIntervalElapsed() {
        return lastRetentionCompletedMs == 0L
                || SystemClock.elapsedRealtime() - lastRetentionCompletedMs >= RETENTION_MIN_INTERVAL_MS;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static boolean deleteRecursively(
            File file,
            File allowedRoot,
            RetentionStats stats) {
        try {
            return deleteTree(file, allowedRoot, stats);
        } finally {
            markStorageFileChanged(file);
        }
    }

    private static boolean deleteTree(File file, File allowedRoot, RetentionStats stats) {
        if (file == null || !file.exists()) {
            return false;
        }
        if (!isCanonicalDescendant(allowedRoot, file, false)) {
            logWarn("refusing recursive delete outside root: " + file.getAbsolutePath());
            return false;
        }
        boolean wasFile = file.isFile();
        long length = wasFile ? Math.max(0L, file.length()) : 0L;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child, allowedRoot, stats);
                }
            }
        }
        boolean deleted = file.delete();
        if (deleted && wasFile && stats != null) {
            stats.recordDelete(length);
        }
        return deleted;
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    private static boolean isDayFolder(File file) {
        return file != null && file.getName().matches("\\d{8}");
    }

    private static Set<String> activeDirectSessionsSnapshot() {
        synchronized (ACTIVE_DIRECT_SESSION_LOCK) {
            return new HashSet<>(ACTIVE_DIRECT_SESSIONS);
        }
    }

    private static boolean hasActiveDirectSessionForDay(
            String day, Set<String> activeDirectSessions) {
        if (day == null || activeDirectSessions == null) {
            return false;
        }
        String prefix = day + "/";
        for (String session : activeDirectSessions) {
            if (session != null && session.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String directSessionKey(File session) {
        File parent = session == null ? null : session.getParentFile();
        File day = parent == null ? null : parent.getParentFile();
        return directSessionKey(
                day == null ? "" : day.getName(),
                parent == null ? "" : parent.getName(),
                session == null ? "" : session.getName());
    }

    private static String directSessionKey(
            String day, String sessionDir, String sessionName) {
        if (day == null || !day.matches("\\d{8}")
                || (!WAZE_DIRECT_DIR.equals(sessionDir)
                && !GMAPS_DIRECT_DIR.equals(sessionDir))) {
            return "";
        }
        String safeSessionName = safePathSegment(sessionName, "");
        return safeSessionName.isEmpty()
                ? ""
                : day + "/" + sessionDir + "/" + safeSessionName;
    }

    private static List<StorageRoot> accessibleRootsLocked(Context context) {
        return accessibleRootsLocked(context, false);
    }

    private static List<StorageRoot> accessibleRootsLocked(Context context, boolean reuseProbe) {
        File publicRoot = publicRootDir();
        File privateRoot = privateRootDir(context);
        List<StorageRoot> roots = new ArrayList<>();
        boolean publicPermission = hasPublicWritePermission(context);
        boolean cachedProbe = publicPermission && reuseProbe && hasFreshPublicProbe(publicRoot);
        if (!publicPermission || (!cachedProbe && !probeExistingWritable(publicRoot))) {
            invalidatePublicRootCache();
            roots.add(new StorageRoot(privateRoot, false, "private"));
            return roots;
        }
        if (!cachedProbe) {
            cachePublicFirstDir("", publicRoot, true, true, SystemClock.elapsedRealtime());
        }
        roots.add(new StorageRoot(publicRoot, true, "public"));
        if (hasDatedSessions(privateRoot)) {
            roots.add(new StorageRoot(privateRoot, false, "private"));
        }
        return roots;
    }

    private static StorageSnapshot snapshotAccessibleStorageLocked(
            List<StorageRoot> roots,
            String activeDay,
            String activeLogcatDay,
            Map<String, Long> reportDays,
            NavigationStorageInventory.Snapshot usage) {
        Set<String> activeDirectSessions = activeDirectSessionsSnapshot();
        Map<String, MutableStorageDay> merged = new LinkedHashMap<>();
        long totalBytes = 0L;
        int totalSessions = 0;
        for (StorageRoot root : roots) {
            File[] children = root.dir == null ? null : root.dir.listFiles();
            if (children == null) {
                continue;
            }
            for (File child : children) {
                if (child == null
                        || !child.isDirectory()
                        || !isDayFolder(child)
                        || !isCanonicalDescendant(root.dir, child, true)) {
                    continue;
                }
                long bytes = usage.bytes(child);
                int sessions = countSessions(child);
                MutableStorageDay day = merged.get(child.getName());
                if (day == null) {
                    day = new MutableStorageDay(child.getName());
                    merged.put(child.getName(), day);
                }
                day.lastModified = Math.max(day.lastModified, child.lastModified());
                day.cropSessions += sessions;
                day.bytes = saturatedAdd(day.bytes, bytes);
                day.hasPublicStorage |= root.publicStorage;
                day.hasPrivateStorage |= !root.publicStorage;
                totalBytes = saturatedAdd(totalBytes, bytes);
                totalSessions += sessions;
            }
        }
        for (Map.Entry<String, Long> reportDay : reportDays.entrySet()) {
            String name = reportDay.getKey();
            if (!name.matches("\\d{8}")) continue;
            MutableStorageDay day = merged.get(name);
            if (day == null) {
                day = new MutableStorageDay(name);
                merged.put(name, day);
            }
            day.lastModified = Math.max(day.lastModified, reportDay.getValue());
            day.hasPrivateStorage = true;
        }
        List<StorageDay> days = new ArrayList<>();
        for (MutableStorageDay day : merged.values()) {
            days.add(new StorageDay(
                    day.name,
                    day.lastModified,
                    day.cropSessions,
                    day.bytes,
                    day.name.equals(activeDay)
                            || day.name.equals(activeLogcatDay)
                            || hasActiveDirectSessionForDay(
                                    day.name, activeDirectSessions),
                    day.hasPublicStorage,
                    day.hasPrivateStorage));
        }
        days.sort((left, right) -> right.name.compareTo(left.name));
        return new StorageSnapshot(
                Collections.unmodifiableList(new ArrayList<>(roots)),
                Collections.unmodifiableList(days),
                totalBytes,
                totalSessions);
    }

    static int countSessions(File day) {
        return countSessions(day, WAZE_CROP_DIR)
                + countSessions(day, WAZE_DIRECT_DIR)
                + countSessions(day, GMAPS_DIRECT_DIR);
    }

    private static int countSessions(File day, String sessionDir) {
        File parent = new File(day, sessionDir);
        File[] sessions = parent.listFiles();
        if (sessions == null) {
            return 0;
        }
        int count = 0;
        for (File session : sessions) {
            if (session != null
                    && session.isDirectory()
                    && isCanonicalDescendant(parent, session, true)) {
                count++;
            }
        }
        return count;
    }

    private static DayRetirement retireStorageDayLocked(
            Context context,
            String day,
            boolean active) {
        if (EXPORT_PINS.containsKey(day) || ShellWorkClient.pinsDay(day)) return new DayRetirement(false, day, active,
                Collections.emptyList(), "log export is using this day");
        if (active || isActiveNavCaptureDayForTest(
                day, activeNavCaptureDay(), LogcatRecorder.retentionActiveStartDay())) {
            return new DayRetirement(false, day, true,
                    Collections.emptyList(), "active capture is using this day");
        }
        if (ShanghaiTestController.protectsStorageDay(day)) {
            return new DayRetirement(false, day, active,
                    Collections.emptyList(), "Shanghai capture is using this day");
        }
        List<File> sources = new ArrayList<>();
        List<File> roots = new ArrayList<>();
        for (StorageRoot root : accessibleRootsLocked(context)) {
            roots.add(root.dir);
            File source = new File(root.dir, day);
            if (!source.exists()) {
                continue;
            }
            if (!source.isDirectory() || !isCanonicalDescendant(root.dir, source, true)) {
                return new DayRetirement(false, day, active,
                        Collections.emptyList(), "unsafe day fragment");
            }
            sources.add(source);
        }
        if (sources.isEmpty()) {
            return new DayRetirement(false, day, active,
                    Collections.emptyList(), "day not found");
        }

        List<RenamedFragment> renamed = new ArrayList<>();
        long stamp = System.currentTimeMillis();
        for (int i = 0; i < sources.size(); i++) {
            File source = sources.get(i);
            File tombstone = uniqueTombstone(source.getParentFile(), day, stamp, i);
            if (!source.renameTo(tombstone)) {
                boolean rolledBack = rollbackRenamedFragments(renamed);
                return new DayRetirement(false, day, active,
                        Collections.emptyList(), rolledBack ? "rename failed" : "rollback failed");
            }
            markStoragePathMoved(source, tombstone);
            renamed.add(new RenamedFragment(source, tombstone));
        }

        File writeRoot = publicFirstDir(context, "");
        String liveDayName = activeNavCaptureDay();
        File liveDay = new File(writeRoot, liveDayName);
        File liveLogs = new File(liveDay, LOGS_DIR);
        boolean dayExisted = liveDay.exists();
        boolean logsExisted = liveLogs.exists();
        if (!ensureDir(liveLogs)) {
            if (!logsExisted) {
                liveLogs.delete();
            }
            if (!dayExisted) {
                liveDay.delete();
            }
            boolean rolledBack = rollbackRenamedFragments(renamed);
            return new DayRetirement(false, day, active,
                    Collections.emptyList(), rolledBack
                            ? "live logs recreate failed"
                            : "live logs recreate and rollback failed");
        }

        List<File> tombstones = new ArrayList<>();
        for (RenamedFragment fragment : renamed) {
            tombstones.add(fragment.tombstone);
        }
        return new DayRetirement(true, day, active, tombstones,
                "retired fragments=" + tombstones.size(),
                new File(context.getFilesDir(), "runtime-incidents"), roots);
    }

    private static File uniqueTombstone(File root, String day, long stamp, int index) {
        String base = ".delete-" + day + "-" + stamp + "-" + index;
        File tombstone = new File(root, base);
        int suffix = 1;
        while (tombstone.exists()) {
            tombstone = new File(root, base + "-" + suffix++);
        }
        return tombstone;
    }

    private static boolean rollbackRenamedFragments(List<RenamedFragment> renamed) {
        boolean ok = true;
        for (int i = renamed.size() - 1; i >= 0; i--) {
            RenamedFragment fragment = renamed.get(i);
            if (fragment.tombstone.exists()
                    && (fragment.source.exists()
                    || !fragment.tombstone.renameTo(fragment.source))) {
                ok = false;
            }
            markStoragePathMoved(fragment.tombstone, fragment.source);
        }
        return ok;
    }

    private static boolean isSafeTombstone(File file) {
        return file != null
                && file.getName().startsWith(".delete-")
                && file.getName().matches("\\.delete-\\d{8}-\\d+-\\d+(?:-\\d+)?")
                && file.exists()
                && file.getParentFile() != null
                && isCanonicalDescendant(file.getParentFile(), file, true);
    }

    static List<File> findRetiredTombstones(File root) {
        List<File> tombstones = new ArrayList<>();
        File[] entries = root == null ? null : root.listFiles();
        if (entries == null) return tombstones;
        for (File child : entries) {
            if (isSafeTombstone(child)) {
                tombstones.add(child);
            } else if (isDayFolder(child) && child.isDirectory() && isCanonicalDescendant(root, child, true)) {
                // Retiring a day or session renames it in its parent. Never descend into
                // live Direct sessions to look for their retired siblings.
                collectRetiredSessions(child, WAZE_DIRECT_DIR, tombstones);
                collectRetiredSessions(child, GMAPS_DIRECT_DIR, tombstones);
                collectRetiredSessions(child, WAZE_CROP_DIR, tombstones);
            }
        }
        return tombstones;
    }

    private static void collectRetiredSessions(File day, String kind, List<File> tombstones) {
        File parent = new File(day, kind);
        if (!parent.isDirectory() || !isCanonicalDescendant(day, parent, true)) return;
        File[] sessions = parent.listFiles();
        if (sessions == null) return;
        for (File session : sessions) {
            if (isSafeTombstone(session)) {
                tombstones.add(session);
            } else if (WAZE_CROP_DIR.equals(kind) && session.isDirectory()
                    && isCanonicalDescendant(parent, session, true)) {
                // Legacy crop retention also retired single frames and their two artifact buckets.
                collectRetiredFrames(session, session, tombstones);
                collectRetiredFrames(session, new File(session, "missing-lanes"), tombstones);
                collectRetiredFrames(session, new File(session, "missing-maneuvers"), tombstones);
            }
        }
    }

    private static void collectRetiredFrames(File session, File directory, List<File> tombstones) {
        if (!isCanonicalDescendant(session, directory, false)) return;
        File[] entries = directory.listFiles((parent, name) -> name.startsWith(".delete-"));
        if (entries == null) return;
        for (File file : entries) {
            if (isSafeTombstone(file)) tombstones.add(file);
        }
    }

    private static List<File> rootFiles(List<StorageRoot> roots) {
        List<File> files = new ArrayList<>();
        for (StorageRoot root : roots) {
            if (root != null && root.dir != null) {
                files.add(root.dir);
            }
        }
        return files;
    }

    private static boolean hasDatedSessions(File root) {
        File[] children = root == null ? null : root.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            if (child != null
                    && child.isDirectory()
                    && (isDayFolder(child) || isSafeTombstone(child))
                    && isCanonicalDescendant(root, child, true)) {
                return true;
            }
        }
        return false;
    }

    private static long saturatedAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    private static boolean isCanonicalDescendant(File root, File candidate, boolean direct) {
        if (root == null || candidate == null) {
            return false;
        }
        try {
            File absoluteRoot = root.getAbsoluteFile();
            File absoluteCandidate = candidate.getAbsoluteFile();
            String rootPath = absoluteRoot.getPath();
            String candidatePath = absoluteCandidate.getPath();
            String prefix = rootPath.endsWith(File.separator)
                    ? rootPath
                    : rootPath + File.separator;
            String relative;
            if (candidatePath.equals(rootPath)) {
                relative = "";
            } else if (candidatePath.startsWith(prefix)) {
                relative = candidatePath.substring(prefix.length());
            } else {
                return false;
            }
            if (direct && (relative.isEmpty() || relative.contains(File.separator))) {
                return false;
            }
            File canonicalRoot = absoluteRoot.getCanonicalFile();
            File expected = relative.isEmpty()
                    ? canonicalRoot
                    : new File(canonicalRoot, relative).getAbsoluteFile();
            return absoluteCandidate.getCanonicalFile().equals(expected);
        } catch (IOException e) {
            return false;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static long retentionLimitBytes(Context context) {
        return HudPrefs.storageLimitGb(context) * BYTES_PER_GB;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void logInfo(String message) {
        try {
            Log.i(TAG, message);
        } catch (RuntimeException | NoClassDefFoundError ignored) {
            //keeps host-side probes quiet because java-only tests do not provide android logging.
        }
    }

    //writes retention telemetry to the same field log stream used by runtime/capture diagnostics.
    private static void logRetention(Context context, String message) {
        logInfo(message);
        if (context == null) {
            return;
        }
        try {
            AppEventLogger.retentionEvent(context, "nav_capture " + message);
        } catch (RuntimeException error) {
            logWarn("retention diagnostic failed: " + Log.getStackTraceString(error));
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void logWarn(String message) {
        try {
            Log.w(TAG, message);
        } catch (RuntimeException | NoClassDefFoundError ignored) {
            //keeps host-side probes quiet because java-only tests do not provide android logging.
        }
    }

    //pauses retention batches briefly so UI/capture threads can regain CPU while deleting many files.
    private static void sleepQuietly(long delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static File publicFirstDir(Context context, String childDir) {
        long now = SystemClock.elapsedRealtime();
        synchronized (PUBLIC_DIR_CACHE_LOCK) {
            CachedDir cached = PUBLIC_DIR_CACHE.get(childDir);
            if (cached != null
                    && cached.dir != null
                    && (!cached.publicStorage || (cached.publicPermission && cached.fileKey != null))
                    && now - cached.checkedMs < PUBLIC_DIR_CACHE_TTL_MS) {
                return cached.dir;
            }
        }
        boolean publicPermission = hasPublicWritePermission(context);
        File publicRoot = publicRootDir();
        File publicDir = childDir.isEmpty() ? publicRoot : new File(publicRoot, childDir);
        if (publicPermission && ensureWritable(publicDir)) {
            cachePublicFirstDir(childDir, publicDir, true, publicPermission, now);
            return publicDir;
        }

        File fallbackRoot = privateRootDir(context);
        File fallback = childDir.isEmpty() ? fallbackRoot : new File(fallbackRoot, childDir);
        ensureDir(fallback);
        Log.w(TAG, "public storage unavailable; fallback=" + fallback.getAbsolutePath());
        cachePublicFirstDir(childDir, fallback, false, publicPermission, now);
        return fallback;
    }

    //logs only cache misses or root changes so storage evidence does not spam frame logs.
    private static void cachePublicFirstDir(
            String childDir,
            File dir,
            boolean publicStorage,
            boolean publicPermission,
            long checkedMs) {
        CachedDir next = new CachedDir(dir, publicStorage, publicPermission, checkedMs);
        synchronized (PUBLIC_DIR_CACHE_LOCK) {
            CachedDir previous = PUBLIC_DIR_CACHE.put(childDir, next);
            String previousPath = previous == null || previous.dir == null
                    ? ""
                    : previous.dir.getAbsolutePath();
            String nextPath = dir == null ? "" : dir.getAbsolutePath();
            if (previous == null || !previousPath.equals(nextPath)) {
                logInfo("storage_root_cache hit=false child=" + safePathSegment(childDir, "unknown")
                        + " public=" + publicStorage
                        + " root=" + nextPath);
            }
        }
    }

    private static File publicRootDir() {
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOCUMENTS), ROOT_DIR);
    }

    private static File privateRootDir(Context context) {
        File externalFiles = context.getExternalFilesDir(null);
        if (externalFiles != null) {
            return new File(externalFiles, ROOT_DIR);
        }
        return new File(context.getFilesDir(), ROOT_DIR);
    }

    private static boolean hasPublicWritePermission(Context context) {
        try {
            if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED
                    || !Environment.isExternalStorageLegacy()) {
                return false;
            }
            AppOpsManager manager = context.getSystemService(AppOpsManager.class);
            if (manager == null) {
                return false;
            }
            int mode = manager.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_WRITE_EXTERNAL_STORAGE,
                    context.getApplicationInfo().uid,
                    context.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static void invalidatePublicRootCache() {
        synchronized (PUBLIC_DIR_CACHE_LOCK) {
            PUBLIC_DIR_CACHE.clear();
        }
    }

    private static boolean hasFreshPublicProbe(File root) {
        synchronized (PUBLIC_DIR_CACHE_LOCK) {
            CachedDir cached = PUBLIC_DIR_CACHE.get("");
            return cached != null && cached.publicStorage && cached.publicPermission
                    && root.equals(cached.dir) && root.isDirectory() && root.canWrite()
                    && SystemClock.elapsedRealtime() - cached.checkedMs < PUBLIC_DIR_CACHE_TTL_MS
                    && cached.fileKey != null && cached.fileKey.equals(publicDirectoryKey(root));
        }
    }

    private static Object publicDirectoryKey(File dir) {
        try {
            java.nio.file.attribute.BasicFileAttributes attributes = java.nio.file.Files.readAttributes(
                    dir.toPath(), java.nio.file.attribute.BasicFileAttributes.class);
            return attributes.isDirectory() ? attributes.fileKey() : null;
        } catch (IOException | RuntimeException error) {
            logWarn("storage root identity unavailable: " + dir + " cause=" + Log.getStackTraceString(error));
            return null;
        }
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    private static boolean isUnderPublicRoot(File dir) {
        return isCanonicalDescendant(publicRootDir(), dir, false);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String shellPathForFallback(Context context, File dir) {
        if (dir == null) {
            return "";
        }
        String path = dir.getAbsolutePath().replace('\\', '/');
        String externalFiles = "";
        File externalRoot = context.getExternalFilesDir(null);
        if (externalRoot != null) {
            externalFiles = externalRoot.getAbsolutePath().replace('\\', '/');
        }
        if (!externalFiles.isEmpty() && path.startsWith(externalFiles)) {
            String relative = path.substring(externalFiles.length());
            return "/sdcard/Android/data/" + context.getPackageName() + "/files" + relative;
        }
        return "";
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String safePathSegment(String value, String fallback) {
        String safe = value == null ? "" : value.trim();
        if (safe.isEmpty()) {
            safe = fallback;
        }
        return safe.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    //starts or schedules work here so lifecycle recovery follows one controlled path.
    private static boolean ensureWritable(File dir) {
        if (!ensureDir(dir)) {
            return false;
        }
        return probeWritable(dir);
    }

    private static boolean probeExistingWritable(File dir) {
        return dir != null && dir.isDirectory() && probeWritable(dir);
    }

    static boolean probeWritable(File dir) {
        synchronized (PUBLIC_DIR_CACHE_LOCK) {
            File probe = new File(dir, WRITE_PROBE);
            try (FileWriter writer = new FileWriter(probe, false)) {
                writer.write("ok");
            } catch (IOException e) {
                logWarn(FailureDiagnostics.format(e, "storage-write-probe", dir.getAbsolutePath()));
                return false;
            }
            if (!readProbe(probe)) {
                logWarn("storage read probe failed: " + dir.getAbsolutePath());
                return false;
            }
            // MediaProvider may open this path after the probe returns; keep the inode alive.
            return true;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static boolean readProbe(File probe) {
        if (probe == null || !probe.exists()) {
            return false;
        }
        byte[] buffer = new byte[2];
        try (FileInputStream in = new FileInputStream(probe)) {
            int read = in.read(buffer);
            return read == 2 && buffer[0] == 'o' && buffer[1] == 'k';
        } catch (IOException e) {
            logWarn(FailureDiagnostics.format(e, "storage-read-probe", probe.getAbsolutePath()));
            return false;
        }
    }

    //starts or schedules work here so lifecycle recovery follows one controlled path.
    private static boolean ensureDir(File dir) {
        return dir.exists() || dir.mkdirs();
    }
}
