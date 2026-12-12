package com.bydhud.app;

import android.content.Context;
import android.util.Log;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.EOFException;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

//Creates cancellable log archives from a stable staging snapshot.
final class LogShareZip {
    private static final String TAG = "BydHudLogShare";
    private static final String SHARE_DIR = "log-shares";
    private static final String ZIP_PREFIX = "BYD-HUD-logs-";
    private static final String CONFIG_ZIP_PREFIX = "BYD-HUD-vehicle-config-";
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final long WRITER_CHECKPOINT_TIMEOUT_MS = 2_000L;
    private static final AtomicBoolean CLEANUP_STARTED = new AtomicBoolean(false);
    private static final ThreadLocal<Consumer<Phase>> PROGRESS_LISTENER = new ThreadLocal<>();

    private LogShareZip() {
    }

    enum Phase {
        WAITING_FOR_WRITES,
        COPYING,
        ARCHIVING
    }

    static void attachProgressListener(Consumer<Phase> listener) {
        if (listener == null) {
            PROGRESS_LISTENER.remove();
        } else {
            PROGRESS_LISTENER.set(listener);
        }
    }

    static void clearProgressListener() {
        PROGRESS_LISTENER.remove();
    }

    private static final Set<String> UNCERTAIN_EXPORT_PINS = ConcurrentHashMap.newKeySet();

    static void releaseResolvedPin(String operationId, List<String> days) {
        if (UNCERTAIN_EXPORT_PINS.remove(operationId)) NavigationLogStorage.unpinExportDays(days);
    }

    enum CollectionOutcome { FULL, PARTIAL, FAILED, UNKNOWN }

    static final class Result {
        final boolean ok;
        final File file;
        final String detail;
        final CollectionOutcome outcome;
        final boolean patchReportsIncomplete;

        Result(boolean ok, File file, String detail) {
            this(ok ? CollectionOutcome.FULL : CollectionOutcome.FAILED, file, detail, false);
        }
        Result(CollectionOutcome outcome, File file, String detail, boolean patchReportsIncomplete) {
            this.outcome = outcome;
            this.ok = outcome == CollectionOutcome.FULL || outcome == CollectionOutcome.PARTIAL;
            this.file = file;
            this.detail = detail == null ? "" : detail;
            this.patchReportsIncomplete = patchReportsIncomplete;
        }
    }

    static final class SelectionSummary {
        final boolean ok;
        final int dayCount;
        final int fileCount;
        final long sourceBytes;
        final String detail;

        SelectionSummary(boolean ok, int dayCount, int fileCount,
                long sourceBytes, String detail) {
            this.ok = ok;
            this.dayCount = Math.max(0, dayCount);
            this.fileCount = Math.max(0, fileCount);
            this.sourceBytes = Math.max(0L, sourceBytes);
            this.detail = detail == null ? "" : detail;
        }
    }

    static final class SnapshotFile {
        final File file;
        final String entryName;
        final long length;
        byte[] captured;

        SnapshotFile(File file, String entryName, long length) {
            this.file = file;
            this.entryName = entryName;
            this.length = length;
        }
    }

    //Describes the current selection before the user chooses an export destination.
    static SelectionSummary summarize(Context context, List<String> selectedDays) {
        if (context == null) {
            return new SelectionSummary(false, 0, 0, 0L, "missing context");
        }
        List<String> days;
        try {
            days = checkedDays(selectedDays);
        } catch (IOException error) {
            return new SelectionSummary(false, 0, 0, 0L, error.getMessage());
        }
        boolean pinned = false;
        try {
            List<String> omissions = new ArrayList<>();
            Map<String, byte[]> incidents = RuntimeIncidentRecorder.snapshot(context, days, omissions);
            List<NavigationLogStorage.StorageRoot> roots = NavigationLogStorage.accessibleRoots(context);
            if (!awaitStorageLock()) return new SelectionSummary(false, days.size(), 0, 0L,
                    "storage busy; retry export when the current operation completes");
            try {
                NavigationLogStorage.pinExportDays(days);
                pinned = true;
            } finally { NavigationLogStorage.unlockTopologyWrite(); }
            NavigatorPatchReportStore.CachedSummary reports =
                    NavigatorPatchReportStore.cachedSummary();
            List<SnapshotFile> files;
            NavigationLogStorage.lockTopologyRead();
            try { files = snapshotFiles(roots, days, reports.days); }
            finally { NavigationLogStorage.unlockTopologyRead(); }
            addIncidentSources(files, incidents);
            long bytes = 0L;
            for (SnapshotFile file : files) {
                bytes += file.length;
            }
            bytes += reports.reportBytes;
            int count = files.size() + 1;
            boolean reportOnlyDay = false;
            for (String day : days) reportOnlyDay |= reports.days.containsKey(day);
            boolean ready = !files.isEmpty() || reportOnlyDay;
            String detail = !ready ? "no readable files or patch reports"
                    : omissions.isEmpty()
                    ? "ready; navigator patch report history will be included"
                    : "ready with omitted incident files: " + omissions;
            return new SelectionSummary(ready, days.size(), count, bytes, detail);
        } catch (IOException | RuntimeException error) {
            return new SelectionSummary(false, days.size(), 0, 0L, error.getMessage());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new SelectionSummary(false, days.size(), 0, 0L, "cancelled");
        } finally {
            if (pinned) NavigationLogStorage.unpinExportDays(days);
        }
    }

    static Result createIndependent(Context context, List<String> days, String uploadId, String operationId,
            LogMailboxSnapshot mailbox) {
        File job = null;
        boolean pinned = false;
        Exception prepareRetryable = null;
        try {
            job = ShellWorkClient.job(context, "log", operationId);
            boolean hasRequest = ShellWorkClient.hasRequest(context, "log", operationId);
            if (hasRequest && UNCERTAIN_EXPORT_PINS.remove(operationId)) {
                pinned = true;
            } else if (!hasRequest && UNCERTAIN_EXPORT_PINS.contains(operationId)) {
                return new Result(CollectionOutcome.UNKNOWN, null,
                        "previous export outcome is still unknown; retry reconciliation", false);
            }
            if (!hasRequest) {
                checkedDays(days);
                List<JSONObject> reportList = NavigatorPatchReportStore.snapshotAll(context);
                Map<String, Long> reportDays = NavigatorPatchReportStore.reportDays(reportList);
                JSONObject reports = NavigatorPatchReportStore.exportSnapshot(reportList);
                boolean checkpoint = WazeCaptureDebugWriter.get().awaitCheckpoint(WRITER_CHECKPOINT_TIMEOUT_MS);
                org.json.JSONArray sources = new org.json.JSONArray();
                List<String> omissions = new ArrayList<>();
                List<NavigationLogStorage.StorageRoot> roots = NavigationLogStorage.accessibleRoots(context);
                if (!awaitStorageLock()) throw new IOException("storage busy: existing files preserved");
                try {
                    NavigationLogStorage.pinExportDays(days);
                    pinned = true;
                } finally { NavigationLogStorage.unlockTopologyWrite(); }
                // Pins prevent removal/rotation; the read gate permits ordinary journal appends.
                List<SnapshotFile> files;
                NavigationLogStorage.lockTopologyRead();
                try { files = snapshotFiles(roots, days, reportDays); }
                finally { NavigationLogStorage.unlockTopologyRead(); }
                for (SnapshotFile file : files) {
                    JSONObject source = new JSONObject().put("path", file.file.getCanonicalPath())
                            .put("entry", file.entryName).put("length", file.length);
                    if (file.file.getName().endsWith(".json")) {
                        File frozen = new File(ShellWorkFiles.directory(new File(job, "metadata")), sources.length() + ".json");
                        if (!awaitStorageLock()) throw new IOException("storage busy: metadata snapshot unavailable");
                        try {
                            long length = file.file.length();
                            Files.copy(file.file.toPath(), frozen.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            if (frozen.length() != length) {
                                Files.deleteIfExists(frozen.toPath());
                                throw new IOException("Mutable metadata changed during snapshot");
                            }
                        } finally { NavigationLogStorage.unlockTopologyWrite(); }
                        source.put("path", frozen.getPath()).put("length", frozen.length());
                    }
                    sources.put(source);
                }
                JSONObject health = freezeIncidentSources(context, days, job, sources, omissions);
                if (mailbox != null) mailbox.writeTo(health);
                JSONObject input = new JSONObject()
                        .put("sources", sources).put("reports", reports).put("health", health)
                        .put("checkpoint", checkpoint).put("days", new org.json.JSONArray(days))
                        .put("omissions", new org.json.JSONArray(omissions))
                        .put("uploadId", uploadId);
                try {
                    ShellWorkClient.prepare(context, "log", operationId, input);
                } catch (InstrumentProxyManager.ShellWorkOutcomeUnknownException unknown) {
                    if (Thread.currentThread().isInterrupted()) throw unknown;
                    prepareRetryable = unknown;
                } catch (InstrumentProxyManager.ShellWorkNotDispatchedException busy) {
                    if (Thread.currentThread().isInterrupted()) throw busy;
                    prepareRetryable = busy;
                }
            } else {
                if (!pinned) {
                    NavigationLogStorage.withWriteLock(
                            () -> NavigationLogStorage.pinExportDays(days));
                    pinned = true;
                }
            }
            JSONObject result;
            try {
                result = awaitExport(context, job, operationId);
            } catch (Exception awaitFailure) {
                if (prepareRetryable != null) awaitFailure.addSuppressed(prepareRetryable);
                throw awaitFailure;
            }
            return new Result(CollectionOutcome.valueOf(result.getString("outcome")),
                    new File(result.getString("file")), result.optString("detail"), result.optBoolean("incompleteReports"));
        } catch (InstrumentProxyManager.ShellWorkOutcomeUnknownException error) {
            Log.e(TAG, "shell export result unknown id=" + operationId, error);
            if (pinned && !ShellWorkClient.exportDetached(context)) {
                UNCERTAIN_EXPORT_PINS.add(operationId);
                pinned = false;
            }
            return new Result(CollectionOutcome.UNKNOWN, null, error.toString(), false);
        } catch (InterruptedException | InterruptedIOException error) {
            Thread.currentThread().interrupt();
            boolean retain = job != null;
            if (retain) {
                try { retain = ShellWorkClient.hasRequest(context, "log", operationId); }
                catch (InstrumentProxyManager.ShellWorkOutcomeUnknownException unknown) {
                    error.addSuppressed(unknown);
                }
            }
            if (retain) {
                Log.e(TAG, "shell export interrupted with persisted request id=" + operationId, error);
                if (pinned && !ShellWorkClient.exportDetached(context)) {
                    UNCERTAIN_EXPORT_PINS.add(operationId);
                    pinned = false;
                }
                return new Result(CollectionOutcome.UNKNOWN, null, error.toString(), false);
            }
            return failure(error.toString());
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            return failure(error.toString());
        } finally {
            // The persistent job also pins its sources across application death.
            if (pinned) NavigationLogStorage.unpinExportDays(days);
        }
    }

    private static JSONObject awaitExport(Context context, File job, String operationId) throws Exception {
        return ShellWorkClient.await(context, job, current -> {
            String stage = current.optString("phase");
            if ("COPYING".equals(stage) || "ARCHIVING".equals(stage)) phase(Phase.valueOf(stage), 0);
        });
    }

    static JSONObject runInShell(Context context, JSONObject input) throws Exception {
        List<SnapshotFile> sources = new ArrayList<>();
        org.json.JSONArray values = input.getJSONArray("sources");
        for (int i = 0; i < values.length(); i++) {
            JSONObject value = values.getJSONObject(i);
            SnapshotFile file = new SnapshotFile(new File(value.getString("path")),
                    zipRelative(value.getString("entry")), value.getLong("length"));
            if (value.has("captured")) file.captured = android.util.Base64.decode(value.getString("captured"), android.util.Base64.DEFAULT);
            sources.add(file);
        }
        File shares = writableShareDir(context);
        if (shares == null) throw new IOException("Share cache unavailable");
        File output = new File(shares, ZIP_PREFIX + ShellWorkEntryPoint.request.getString("id") + ".zip");
        File part = new File(shares, output.getName() + ".part");
        File staging = new File(shares, output.getName() + ".staging");
        List<String> omissions = new ArrayList<>();
        List<String> corruptions = new ArrayList<>();
        org.json.JSONArray priorOmissions = input.optJSONArray("omissions");
        if (priorOmissions != null) {
            for (int i = 0; i < priorOmissions.length(); i++) {
                String omission = priorOmissions.optString(i, "");
                if (!omission.isEmpty()) omissions.add(omission);
            }
        }
        try {
            ShellWorkFiles.directory(staging);
            ShellWorkEntryPoint.progress(new JSONObject().put("phase", "COPYING"));
            List<SnapshotFile> files = copySnapshotToStaging(staging, sources, omissions, corruptions);
            JSONObject reports = input.getJSONObject("reports");
            if (files.isEmpty() && !reportsCoverSelectedDay(reports, input.optJSONArray("days"))) {
                throw new IOException("No recording files or selected-day patch reports copied: " + omissions);
            }
            boolean incomplete = addWriterStatus(staging, files, ShellWorkEntryPoint.strings(input.getJSONArray("days")),
                    input.getBoolean("checkpoint"), true, reports, omissions, corruptions,
                    input.getJSONObject("health"));
            ShellWorkEntryPoint.progress(new JSONObject().put("phase", "ARCHIVING"));
            NavigatorPatchReportStore.ExportResult exported = writeZip(part, files, context, reports);
            checkCancelled();
            if (!part.renameTo(output)) throw new IOException("Final archive rename failed");
            return new JSONObject().put("file", output.getPath()).put("outcome", incomplete ? "PARTIAL" : "FULL")
                    .put("incompleteReports", exported.incomplete).put("detail", "files=" + files.size() + " bytes=" + output.length());
        } finally { deleteTree(staging); deleteArtifact(part); }
    }

    private static boolean awaitStorageLock() throws InterruptedException, IOException {
        long start = System.nanoTime(), lastProgressAt = start;
        long completed = WazeCaptureDebugWriter.completedTaskCount() + NavigationLogStorage.completedOperations();
        while (System.nanoTime() - start < java.util.concurrent.TimeUnit.SECONDS.toNanos(30)) {
            checkCancelled();
            if (NavigationLogStorage.tryLockTopologyWrite(100)) return true;
            long progress = WazeCaptureDebugWriter.completedTaskCount() + NavigationLogStorage.completedOperations();
            if (progress != completed) { completed = progress; lastProgressAt = System.nanoTime(); }
            if (System.nanoTime() - lastProgressAt >= java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) return false;
        }
        return false;
    }

    private static void addIncidentSources(List<SnapshotFile> files, Map<String, byte[]> incidents) {
        for (Map.Entry<String, byte[]> entry : incidents.entrySet()) {
            SnapshotFile file = new SnapshotFile(new File(entry.getKey()), entry.getKey(), entry.getValue().length);
            file.captured = entry.getValue();
            files.add(file);
        }
    }

    static JSONObject freezeIncidentSources(Context context, List<String> days, File job,
            org.json.JSONArray sources) throws Exception {
        return freezeIncidentSources(context, days, job, sources, new ArrayList<>());
    }

    static JSONObject freezeIncidentSources(Context context, List<String> days, File job,
            org.json.JSONArray sources, List<String> omissions) throws Exception {
        for (Map.Entry<String, byte[]> entry : RuntimeIncidentRecorder.snapshot(context, days, omissions).entrySet()) {
            File frozen = new File(ShellWorkFiles.directory(new File(job, "metadata")),
                    sources.length() + "-incidents.jsonl");
            Files.write(frozen.toPath(), entry.getValue());
            sources.put(new JSONObject().put("path", frozen.getCanonicalPath())
                    .put("entry", entry.getKey()).put("length", frozen.length()));
        }
        // Failures observed while waiting/copying must travel with the frozen shell request.
        return WazeCaptureDebugWriter.healthSnapshot();
    }

    private static boolean reportsCoverSelectedDay(JSONObject snapshot, org.json.JSONArray selectedDays) {
        if (snapshot == null || selectedDays == null) return false;
        Set<String> selected = new HashSet<>();
        for (int i = 0; i < selectedDays.length(); i++) {
            String day = selectedDays.optString(i, "");
            if (day.matches("[0-9]{8}")) selected.add(day);
        }
        org.json.JSONArray reports = snapshot.optJSONArray("reports");
        if (reports == null) return false;
        for (int i = 0; i < reports.length(); i++) {
            JSONObject report = reports.optJSONObject(i);
            if (report != null && selected.contains(report.optString("day"))) return true;
        }
        return false;
    }

    private static JSONObject incidentSummary(List<SnapshotFile> files) throws IOException {
        List<byte[]> incidents = new ArrayList<>();
        for (SnapshotFile file : files) {
            if (file.entryName.endsWith("/diagnostics/" + RuntimeIncidentRecorder.FILE_NAME)) {
                incidents.add(Files.readAllBytes(file.file.toPath()));
            }
        }
        try { return RuntimeIncidentRecorder.summarize(incidents); }
        catch (Exception error) { throw new IOException("cannot summarize incident history", error); }
    }

    private static boolean addWriterStatus(File staging, List<SnapshotFile> files,
            List<String> days, boolean checkpoint, boolean storageReady,
            JSONObject reportSnapshot, List<String> omissions) throws IOException {
        try { return addWriterStatus(staging, files, days, checkpoint, storageReady, reportSnapshot,
                omissions, Collections.emptyList(), WazeCaptureDebugWriter.healthSnapshot()); }
        catch (JSONException error) { throw new IOException(error); }
    }

    static boolean addWriterStatus(File staging, List<SnapshotFile> files,
            List<String> days, boolean checkpoint, boolean storageReady,
            JSONObject reportSnapshot, List<String> omissions, List<String> corruptions,
            JSONObject health) throws IOException {
        try {
            boolean reportsIncomplete = reportSnapshot.optBoolean("incompleteReports");
            JSONObject history = incidentSummary(files);
            boolean uncertain = history.optBoolean("coverageUncertain")
                    || health.optBoolean("incidentPersistenceUncertain");
            boolean confirmedIncomplete = !checkpoint || !storageReady
                    || health.getBoolean("lossObserved") || history.optBoolean("lossObserved")
                    || !omissions.isEmpty() || !corruptions.isEmpty();
            boolean incomplete = confirmedIncomplete || uncertain;
            JSONObject transferDiagnostics = transferDiagnosticSummary(files);
            health.put("selectedDays", new org.json.JSONArray(days))
                    .put("incidentHistory", history)
                    .put("omittedOrTruncatedFiles", new org.json.JSONArray(omissions))
                    .put("corruptedFiles", new org.json.JSONArray(corruptions))
                    .put("collectionOutcome", incomplete ? "PARTIAL" : "FULL")
                    .put("writerCheckpointReady", checkpoint).put("storageSnapshotReady", storageReady)
                    .put("navigatorPatchReportCount", reportSnapshot.optInt("reportCount"))
                    .put("navigatorPatchReportsIncluded", true)
                    .put("navigatorPatchReportsIncomplete", reportsIncomplete)
                    .put("transferDiagnostics", transferDiagnostics)
                    .put("recordingStatus", confirmedIncomplete ? "INCOMPLETE"
                            : uncertain ? "UNCERTAIN" : "snapshot_ready")
                    .put("note", "Writer counters cover this process; incidentHistory covers selected days across restarts. A stall alone does not prove loss.");
            String directory = NavigatorPatchReportStore.exportDirectory(reportSnapshot);
            String statusEntry = directory + "recording-status.json";
            addStatusFile(staging, files, statusEntry, health.toString(2));
            String transferOutcome = transferDiagnostics.optString("outcome", "none");
            if (!"none".equals(transferOutcome) && !"COMPLETE".equals(transferOutcome)) {
                addStatusFile(staging, files, directory + "INCOMPLETE-TRANSFER-DIAGNOSTICS.txt",
                        "Additional display-transfer diagnostics are not complete.\n"
                                + "This status is separate from continuous Logcat completeness.\n"
                                + transferDiagnostics.toString(2) + "\n"
                                + "See each dated Logcat session's diagnostics/denza-transfer/"
                                + " operation status.json and command output files.\n");
            }
            if (incomplete) addStatusFile(staging, files, directory + "INCOMPLETE-RECORDING.txt",
                    "This archive may be missing diagnostic records.\n"
                    + "writerCheckpointReady=" + checkpoint + "\n"
                    + "storageSnapshotReady=" + storageReady + "\n"
                    + "lossObservedInCurrentProcess=" + health.getBoolean("lossObserved") + "\n"
                    + "historicalIncidents=" + history + "\n"
                    + "omittedOrTruncatedFiles=" + omissions + "\n"
                    + "corruptedFiles=" + corruptions + "\n"
                    + (storageReady ? "Available files were copied.\n" : "Storage lock timed out; diagnostic status only, no log files copied.\n")
                    + "See " + statusEntry + " for writer progress, pending work and errors.\n");
            return incomplete;
        } catch (JSONException error) {
            throw new IOException("cannot serialize recording status", error);
        }
    }

    private static JSONObject transferDiagnosticSummary(List<SnapshotFile> files)
            throws JSONException {
        List<JSONObject> records = new ArrayList<>();
        org.json.JSONArray unreadable = new org.json.JSONArray();
        for (SnapshotFile file : files) {
            if (!file.entryName.contains("/diagnostics/denza-transfer/")
                    || !file.entryName.endsWith("/status.json")) continue;
            try {
                records.add(new JSONObject(new String(
                        Files.readAllBytes(file.file.toPath()), StandardCharsets.UTF_8)));
            } catch (IOException | JSONException error) {
                records.add(new JSONObject().put("status", "unreadable"));
                unreadable.put(new JSONObject().put("file", file.entryName)
                        .put("error", error.getClass().getSimpleName() + ": " + error.getMessage()));
            }
        }
        return DenzaTransferDiagnostics.summarizeForExport(records)
                .put("unreadableMetadata", unreadable);
    }

    private static void addStatusFile(File staging, List<SnapshotFile> files, String name,
            String text) throws IOException {
        File file = new File(staging, name);
        Files.createDirectories(file.toPath().getParent());
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
        files.add(new SnapshotFile(file, name, file.length()));
    }

    static void cleanupStaleArtifactsAsync(Context context) {
        if (context == null || !CLEANUP_STARTED.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            try {
                Set<String> retained = ShellWorkClient.retainedArchives(app);
                ExportArtifactFiles.Removed removed = new ExportArtifactFiles.Removed();
                Set<String> visited = new HashSet<>();
                List<File> parents = new ArrayList<>();
                if (app.getExternalCacheDir() != null) parents.add(new File(app.getExternalCacheDir(), SHARE_DIR));
                parents.add(new File(app.getCacheDir(), SHARE_DIR));
                for (File parent : parents) {
                    if (!visited.add(parent.getAbsolutePath())) continue;
                    try { ExportArtifactFiles.logArchives(parent, retained, System.currentTimeMillis(), removed); }
                    catch (IOException error) {
                        AppEventLogger.event(app, "storage_share_cleanup_deferred reason="
                                + ShellExportCleanup.failure(error));
                    }
                }
                if (removed.files > 0) AppEventLogger.event(app, "storage_share_cleanup files="
                        + removed.files + " bytes=" + removed.bytes);
                ShellWorkClient.retireExports(app, true);
            } catch (InstrumentProxyManager.ShellWorkOutcomeUnknownException error) {
                CLEANUP_STARTED.set(false);
                String diagnostic = FailureDiagnostics.formatBounded(error,
                        "log-export", "retirement", 4096).replace('\n', ' ').replace('\r', ' ');
                AppEventLogger.event(app, "shell_export_cleanup_deferred stage=retirement reason="
                        + diagnostic);
            } catch (Exception error) {
                String diagnostic = FailureDiagnostics.formatBounded(error,
                        "log-export", "startup-cleanup", 4096).replace('\n', ' ').replace('\r', ' ');
                AppEventLogger.event(app, "shell_export_cleanup_deferred stage=startup reason="
                        + diagnostic);
            }
        }, "BydHudExportCleanup");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    private static List<String> checkedDays(List<String> selectedDays) throws IOException {
        if (selectedDays == null || selectedDays.isEmpty()) {
            throw new IOException("no selected days");
        }
        List<String> days = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        for (String value : selectedDays) {
            String day = value == null ? "" : value.trim();
            if (!day.matches("\\d{8}")) {
                throw new IOException("invalid day");
            }
            if (!unique.add(day)) {
                throw new IOException("duplicate day");
            }
            days.add(day);
        }
        return days;
    }

    private static List<SnapshotFile> snapshotFiles(List<NavigationLogStorage.StorageRoot> roots,
            List<String> days, Map<String, Long> reportDays) throws IOException {
        rejectDuplicateRoots(roots);
        List<SnapshotFile> files = new ArrayList<>();
        Set<String> canonicalFiles = new HashSet<>();
        Set<String> entryNames = new HashSet<>();
        for (String day : days) {
            List<NavigationLogStorage.StorageRoot> fragments = new ArrayList<>();
            for (NavigationLogStorage.StorageRoot root : roots) {
                File fragment = new File(root.dir, day);
                if (!fragment.exists()) {
                    continue;
                }
                requireSafeRelative(root.dir, fragment, true);
                if (!fragment.isDirectory()) {
                    throw new IOException("day is not a directory");
                }
                fragments.add(root);
            }
            if (fragments.isEmpty()) {
                if (reportDays.containsKey(day)) continue;
                throw new IOException("selected day missing: " + day);
            }
            boolean split = fragments.size() > 1;
            for (NavigationLogStorage.StorageRoot root : fragments) {
                File fragment = new File(root.dir, day);
                String prefix = split ? root.archivePrefix + "/" + day : day;
                collectFiles(fragment, prefix, files, canonicalFiles, entryNames);
            }
        }
        files.sort((left, right) -> left.entryName.compareTo(right.entryName));
        return files;
    }

    static void collectFiles(
            File dayRoot,
            String prefix,
            List<SnapshotFile> output,
            Set<String> canonicalFiles,
            Set<String> entryNames) throws IOException {
        List<File> pending = new ArrayList<>();
        pending.add(dayRoot);
        while (!pending.isEmpty()) {
            File current = pending.remove(pending.size() - 1);
            String relative = requireSafeRelative(dayRoot, current, false);
            if (current.isDirectory()) {
                File[] children = current.listFiles();
                if (children == null) {
                    throw new IOException("directory unreadable");
                }
                Collections.addAll(pending, children);
                continue;
            }
            if (!current.isFile()) {
                throw new IOException("non-regular file");
            }
            if (current.getName().startsWith(".") || current.getName().endsWith(".tmp")
                    || (current.getName().endsWith(".part") && !current.getName().equals("logcat.log.part"))) continue;
            String canonical = current.getCanonicalPath();
            if (!canonicalFiles.add(canonical)) {
                throw new IOException("duplicate source file");
            }
            String entryName = prefix + "/" + zipRelative(relative);
            if (!entryNames.add(entryName)) {
                throw new IOException("duplicate ZIP entry");
            }
            output.add(new SnapshotFile(current, entryName, Math.max(0L, current.length())));
        }
    }

    private static String requireSafeRelative(File root, File candidate, boolean direct)
            throws IOException {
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
            throw new IOException("path traversal");
        }
        if (direct && (relative.isEmpty() || relative.contains(File.separator))) {
            throw new IOException("day traversal");
        }
        File canonicalRoot = absoluteRoot.getCanonicalFile();
        File expected = relative.isEmpty()
                ? canonicalRoot
                : new File(canonicalRoot, relative).getAbsoluteFile();
        if (!absoluteCandidate.getCanonicalFile().equals(expected)) {
            throw new IOException("symlink or canonical escape");
        }
        return relative;
    }

    private static String zipRelative(String relative) throws IOException {
        String path = relative.replace(File.separatorChar, '/');
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\")) {
            throw new IOException("invalid ZIP path");
        }
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IOException("ZIP traversal");
            }
        }
        return path;
    }

    private static void rejectDuplicateRoots(List<NavigationLogStorage.StorageRoot> roots)
            throws IOException {
        Set<String> canonical = new HashSet<>();
        for (NavigationLogStorage.StorageRoot root : roots) {
            if (root == null || root.dir == null || !canonical.add(root.dir.getCanonicalPath())) {
                throw new IOException("duplicate storage root");
            }
        }
    }

    static List<SnapshotFile> copySnapshotToStaging(File staging, List<SnapshotFile> sources,
            List<String> omissions, List<String> corruptions) throws IOException {
        List<SnapshotFile> copied = new ArrayList<>(sources.size());
        for (SnapshotFile source : sources) {
            checkCancelled();
            File target = new File(staging,
                    source.entryName.replace('/', File.separatorChar));
            File parent = target.getParentFile();
            if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
                throw new IOException("cannot create staging path");
            }
            try {
                String corruption = copyFile(source, target);
                if (corruption != null) corruptions.add(source.entryName + ": " + corruption);
                else if (appendLog(source.file)) trimIncompleteLine(target, source.entryName, omissions);
                target.setLastModified(source.file.lastModified());
                copied.add(new SnapshotFile(target, source.entryName, target.length()));
            } catch (InterruptedIOException cancelled) { throw cancelled; }
            catch (IOException failed) {
                deleteArtifact(target);
                omissions.add(source.entryName + ": " + failed.getMessage());
            }
        }
        return copied;
    }

    private static String copyFile(SnapshotFile source, File target) throws IOException {
        byte[] buffer = new byte[BUFFER_BYTES];
        boolean textLog = appendLog(source.file);
        long offset = 0L, firstNul = -1L, nulBytes = 0L;
        try (InputStream input = source.captured == null ? openSnapshotSource(source.file)
                     : new ByteArrayInputStream(source.captured);
             FileOutputStream output = new FileOutputStream(target, false)) {
            long remaining = source.captured == null ? source.length : source.captured.length;
            while (remaining > 0L) {
                checkCancelled();
                int read = input.read(buffer, 0,
                        (int) Math.min((long) buffer.length, remaining));
                if (read < 0) {
                    throw new EOFException("source truncated: " + source.entryName);
                }
                output.write(buffer, 0, read);
                if (textLog) {
                    for (int i = 0; i < read; i++) if (buffer[i] == 0) {
                        if (firstNul < 0L) firstNul = offset + i;
                        nulBytes++;
                    }
                }
                offset += read;
                remaining -= read;
            }
        }
        return nulBytes == 0L ? null : "NUL bytes=" + nulBytes + " firstByteOffset=" + firstNul
                + "; original snapshot bytes preserved";
    }

    private static FileInputStream openSnapshotSource(File file) throws IOException {
        try { return new FileInputStream(file); }
        catch (java.io.FileNotFoundException error) {
            // The live logcat journal can finalize after the inventory snapshot. It is
            // append-only, and finish only renames this same file (never overwrites).
            if (!file.getName().equals("logcat.log.part")) throw error;
            return new FileInputStream(new File(file.getParentFile(), "logcat.log"));
        }
    }
    static boolean appendLog(File file) {
        return file.getName().matches("(?i).+\\.(log|jsonl)(\\.\\d+|\\.part-\\d+)?")
                || file.getName().equals("logcat.log.part") || file.getName().equals("logcat.txt");
    }
    private static void trimIncompleteLine(File file, String name, List<String> omissions) throws IOException {
        try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(file, "rw")) {
            long length = input.length(), position = length;
            if (length == 0) return;
            byte[] tail = new byte[BUFFER_BYTES];
            while (position > 0) {
                checkCancelled();
                int count = (int) Math.min(position, tail.length);
                position -= count; input.seek(position); input.readFully(tail, 0, count);
                for (int i = count - 1; i >= 0; i--) if (tail[i] == '\n') {
                    long complete = position + i + 1;
                    if (complete != length) { input.setLength(complete); omissions.add(name + ": incomplete trailing record omitted"); }
                    return;
                }
            }
            input.setLength(0); omissions.add(name + ": no complete record at snapshot boundary");
        }
    }

    static NavigatorPatchReportStore.ExportResult writeZip(
            File part, List<SnapshotFile> files, Context context, JSONObject reportSnapshot)
            throws IOException {
        byte[] buffer = new byte[BUFFER_BYTES];
        try (FileOutputStream fileOut = new FileOutputStream(part, false);
             ZipOutputStream zip = new ZipOutputStream(fileOut)) {
            for (SnapshotFile source : files) {
                checkCancelled();
                ZipEntry entry = new ZipEntry(source.entryName);
                entry.setTime(source.file.lastModified());
                zip.putNextEntry(entry);
                try (FileInputStream input = new FileInputStream(source.file)) {
                    long remaining = source.length;
                    while (remaining > 0L) {
                        checkCancelled();
                        int read = input.read(buffer, 0,
                                (int) Math.min((long) buffer.length, remaining));
                        if (read < 0) {
                            throw new EOFException("source truncated: " + source.entryName);
                        }
                        zip.write(buffer, 0, read);
                        remaining -= read;
                    }
                }
                zip.closeEntry();
            }
            return NavigatorPatchReportStore.writeReports(context, zip, reportSnapshot);
        }
    }

    private static void phase(Phase phase, int pendingTasks) {
        Log.i(TAG, "share_phase phase=" + phase + " pending=" + pendingTasks);
        Consumer<Phase> listener = PROGRESS_LISTENER.get();
        if (listener == null) return;
        try {
            listener.accept(phase);
        } catch (RuntimeException error) {
            Log.w(TAG, "share progress callback failed", error);
        }
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("share cancelled");
        }
    }

    static File writableShareDir(Context context) {
        File dir = new File(context.getCacheDir(), SHARE_DIR);
        return (dir.isDirectory() || dir.mkdirs()) && dir.canWrite() ? dir : null;
    }

    private static boolean isShareArtifact(String name) {
        return name != null
                && name.startsWith(ZIP_PREFIX)
                && (name.endsWith(".zip") || name.endsWith(".zip.part")
                || name.endsWith(".zip.staging") || name.endsWith(".zip.source.part"));
    }

    static void deleteArtifact(File file) {
        try {
            if (file != null && file.isFile()) file.delete();
        } catch (RuntimeException ignored) {
            //The share result still reports failure if cache cleanup is denied by the platform.
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        file.delete();
    }

    private static Result failure(String detail) {
        return new Result(false, null, detail == null ? "share failed" : detail);
    }
}
