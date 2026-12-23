package com.bydhud.app

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

enum class StorageLogSharePhase {
    PREPARING, WAITING_FOR_WRITES, WAITING_FOR_WORKER, COPYING, ARCHIVING, OVERSIZED, WAITING_FOR_SHARE, READY,
    UPLOADING, SENT, FAILED, DELIVERY_UNCONFIRMED, CANCELLING, CANCELLED, OUTCOME_UNKNOWN, ARCHIVE_READY,
    WAITING_FOR_DESTINATION, SAVING_DOCUMENT, SAVE_RESULT
}

enum class ArchiveExportDestination { SHARE, SAVE_AS, DEVELOPER }

data class StorageLogShareSnapshot(
    val operationId: String,
    val phase: StorageLogSharePhase,
    val startedAtEpochMs: Long,
    val startedAtElapsedMs: Long,
    val endedAtElapsedMs: Long = 0L,
    val foundFiles: Int = 0,
    val knownBytes: Long = 0L,
    val archiveBytes: Long = 0L,
    val inventoryComplete: Boolean = false,
    val currentFile: String = "",
    val selectedDays: List<String> = emptyList(),
    val selectionRevision: Int = 0,
    val toDeveloper: Boolean = false,
    val detail: String = "",
    val eventId: String = "",
    val reportTitle: String = "",
    val dismissed: Boolean = false,
    val collectionOutcome: String = "",
    val patchReportsIncomplete: Boolean = false,
    val destination: ArchiveExportDestination = ArchiveExportDestination.SHARE,
    val savedBytes: Long = 0L,
    val saveTotalBytes: Long = 0L,
    val saveStartedAtElapsedMs: Long = 0L,
    val saveSucceeded: Boolean? = null,
    val saveCancelled: Boolean = false,
    val lastPhase: String = "",
    val mailbox: LogMailboxSnapshot? = null,
    val progressFilesDone: Int = 0,
    val progressFilesTotal: Int = 0
)

internal fun storageLogShareElapsedSeconds(
    state: StorageLogShareSnapshot,
    nowElapsedMs: Long = SystemClock.elapsedRealtime()
): Long = ((if (state.endedAtElapsedMs > 0L) state.endedAtElapsedMs else nowElapsedMs) -
    state.startedAtElapsedMs).coerceAtLeast(0L) / 1000L

internal fun storageLogShareTerminal(
    state: StorageLogShareSnapshot,
    phase: StorageLogSharePhase,
    detail: String,
    eventId: String,
    endedAtElapsedMs: Long
): StorageLogShareSnapshot = state.copy(
    phase = phase,
    detail = detail,
    eventId = eventId,
    endedAtElapsedMs = endedAtElapsedMs
)

internal fun updateStorageLogShareOperation(
    snapshots: List<StorageLogShareSnapshot>,
    operationId: String,
    transform: (StorageLogShareSnapshot) -> StorageLogShareSnapshot
): Pair<List<StorageLogShareSnapshot>, StorageLogShareSnapshot?> {
    val index = snapshots.indexOfFirst { it.operationId == operationId }
    if (index < 0) return snapshots to null
    val changed = transform(snapshots[index])
    return snapshots.toMutableList().apply { this[index] = changed } to changed
}

internal class StorageLogShareControl(val operationId: String) {
    @Volatile var cancelled = false
    @Volatile var cancellationConfirmed = false
    @Volatile var worker: Thread? = null
    @Volatile var archive: File? = null

    fun cancelWorker() {
        cancelled = true
        worker?.interrupt()
    }
}

internal fun storageLogShareUploadMayPublish(
    control: StorageLogShareControl,
    submittedGeneration: Long,
    currentGeneration: Long,
    registeredControl: StorageLogShareControl?
): Boolean = !control.cancelled && submittedGeneration == currentGeneration &&
    registeredControl === control

/** Process-owned selected-day archive/uploads; Activities observe and issue ID-scoped actions. */
object StorageLogShareWorkflow {
    const val SENTRY_ZIP_LIMIT_BYTES = 39_000_000L

    private val state = MutableStateFlow<List<StorageLogShareSnapshot>>(emptyList())
    val snapshots: StateFlow<List<StorageLogShareSnapshot>> = state.asStateFlow()
    private val latestState = MutableStateFlow<StorageLogShareSnapshot?>(null)
    /** Compatibility view for callers which only support one regular share operation. */
    val snapshot: StateFlow<StorageLogShareSnapshot?> = latestState.asStateFlow()
    private val preparationWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "storage-log-prepare").apply { isDaemon = true }
    }
    private val uploadWorkers = Executors.newCachedThreadPool { task ->
        Thread(task, "sentry-log-upload").apply { isDaemon = true }
    }
    @Volatile private var activePreparation: StorageLogShareControl? = null
    private val restorationWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "share-reattach") }
    private val activeUploads = mutableMapOf<String, StorageLogShareControl>()
    @Volatile private var generation = 0L
    private var eventContext: Context? = null
    private val reports = mutableMapOf<String, SentryLogReport>()

    @JvmStatic
    @Synchronized
    @JvmOverloads
    fun start(
        context: Context,
        days: List<String>,
        toDeveloper: Boolean,
        selectedFileCount: Int,
        selectedBytes: Long,
        report: SentryLogReport? = null,
        selectionRevision: Int = 0,
        restoredId: String? = null
    ): Boolean = startWithDestination(context, days,
        if (toDeveloper) ArchiveExportDestination.DEVELOPER else ArchiveExportDestination.SHARE,
        selectedFileCount, selectedBytes, report, selectionRevision, restoredId)

    @JvmStatic
    @Synchronized
    @JvmOverloads
    fun startWithDestination(
        context: Context,
        days: List<String>,
        destination: ArchiveExportDestination,
        selectedFileCount: Int,
        selectedBytes: Long,
        report: SentryLogReport? = null,
        selectionRevision: Int = 0,
        restoredId: String? = null
    ): Boolean {
        val toDeveloper = destination == ArchiveExportDestination.DEVELOPER
        if (toDeveloper && report == null) return false
        val app = context.applicationContext
        val submittedDays = days.toList()
        val restored = restoredId?.let { ShellRuntimeSession.prefs(app).getString("share_work_" + it, "") }
            ?.takeIf { it.isNotEmpty() }?.let { org.json.JSONObject(it) }
        if (restoredId != null && (restored?.optString("id") != restoredId ||
                !ShellWorkClient.sameExportBoot(app, restored, "log") || HudPrefs.isUserShutdownActive(app))) return false
        if (activePreparation != null || !MainActivity.claimShareOperation()) return false
        val operationId = restoredId ?: if (toDeveloper) SentryLogUploader.newUploadId()
            else UUID.randomUUID().toString()
        val control = StorageLogShareControl(operationId)
        VehicleConfigurationExport.replaceCompletedForNewOperation()
        removeCompletedRegularShares()
        activePreparation = control
        eventContext = app
        if (report != null) reports[operationId] = report
        addSnapshot(StorageLogShareSnapshot(
            operationId = operationId,
            // Restoring an older operation must never attach today's profile.
            mailbox = if (restored == null) DeveloperMailbox.logExportSnapshot() else LogMailboxSnapshot.readFrom(restored),
            phase = restored?.optString("phase")?.let { StorageLogSharePhase.valueOf(it) } ?: StorageLogSharePhase.PREPARING,
            startedAtEpochMs = restored?.optLong("started") ?: System.currentTimeMillis(),
            startedAtElapsedMs = restored?.optLong("elapsed") ?: SystemClock.elapsedRealtime(),
            foundFiles = selectedFileCount.coerceAtLeast(0),
            knownBytes = selectedBytes.coerceAtLeast(0L),
            inventoryComplete = true,
            currentFile = restored?.optString("file").orEmpty(),
            archiveBytes = restored?.optLong("archiveBytes") ?: 0L,
            selectedDays = submittedDays,
            selectionRevision = selectionRevision,
            toDeveloper = toDeveloper,
            destination = restored?.optString("destination")?.let {
                runCatching { ArchiveExportDestination.valueOf(it) }.getOrNull()
            } ?: destination,
            reportTitle = if (toDeveloper) report!!.title else "",
            collectionOutcome = restored?.optString("collectionOutcome").orEmpty(),
            patchReportsIncomplete = restored?.optBoolean("patchReportsIncomplete", false) ?: false,
            dismissed = restored?.optBoolean("dismissed") ?: false
        ))
        log(operationId, "started destination=${destination.name.lowercase()} " +
            "days=${submittedDays.joinToString(",")}")
        val submittedGeneration = generation
        return try {
            preparationWorker.execute {
                control.worker = Thread.currentThread()
                ShellWorkClient.beginExportObservation { generation != submittedGeneration }
                prepare(app, submittedDays, toDeveloper, report, control)
            }
            true
        } catch (error: RuntimeException) {
            finish(operationId, StorageLogSharePhase.FAILED, error.javaClass.simpleName)
            releasePreparation(control)
            false
        }
    }

    private fun prepare(
        app: Context,
        submittedDays: List<String>,
        toDeveloper: Boolean,
        report: SentryLogReport?,
        control: StorageLogShareControl
    ) {
        var reconcilingRestoredCancellation = false
        try {
            if (activePreparation !== control) return
            LogShareZip.attachProgressListener { phase, done, total ->
                preparationProgress(control, when (phase) {
                    LogShareZip.Phase.PREPARING -> StorageLogSharePhase.PREPARING
                    LogShareZip.Phase.WAITING_FOR_WRITES -> StorageLogSharePhase.WAITING_FOR_WRITES
                    LogShareZip.Phase.WAITING_FOR_WORKER -> StorageLogSharePhase.WAITING_FOR_WORKER
                    LogShareZip.Phase.COPYING -> StorageLogSharePhase.COPYING
                    LogShareZip.Phase.ARCHIVING -> StorageLogSharePhase.ARCHIVING
                }, done, total)
            }
            val restored = find(control.operationId) ?: return
            if (activePreparation !== control || HudPrefs.isUserShutdownActive(app)) return
            if (restored.phase == StorageLogSharePhase.CANCELLING) {
                if (ShellWorkClient.hasRequest(app, "log", control.operationId)) {
                    val job = ShellWorkClient.job(app, "log", control.operationId)
                    reconcilingRestoredCancellation = true
                    val result = ShellWorkExports.cancelAndConfirm(app, job)
                    reconcilingRestoredCancellation = false
                    when (result.optString("state")) {
                        "CANCELLED" -> {
                            control.cancellationConfirmed = true
                            control.cancelled = true
                            return
                        }
                        "SUCCEEDED" -> {
                            retainCompleted(control.operationId, job, result.getJSONObject("result"))
                            return
                        }
                        else -> throw shellTerminalFailure(result)
                    }
                } else {
                    // No shell request was submitted, so there is no remote work left to stop.
                    control.cancellationConfirmed = true
                    control.cancelled = true
                    return
                }
            }
            if (restored.phase == StorageLogSharePhase.WAITING_FOR_SHARE && restored.currentFile.isNotEmpty()) {
                val file = File(restored.currentFile)
                if (!file.isFile) throw java.io.IOException("Retained archive is missing")
                control.archive = file
                synchronized(this) {
                    if (activePreparation === control && !HudPrefs.isUserShutdownActive(app))
                        MainActivity.queueStorageShare(file, submittedDays, control.operationId)
                }
                return
            }
            val uploadWorkId = ShellWorkExports.uploadWorkId(control.operationId)
            if (toDeveloper && ShellWorkClient.hasRequest(app, "upload", uploadWorkId)) {
                update(control.operationId) { it.copy(phase = StorageLogSharePhase.UPLOADING) }
                unknown(app, control.operationId, "Restoring upload status")
                return
            }
            if (activePreparation !== control) return
            if (control.cancelled) throw InterruptedException("Log preparation cancelled")
            val archive = LogShareZip.createIndependent(
                app, submittedDays, if (toDeveloper) control.operationId else "", control.operationId, restored.mailbox)
            update(control.operationId) { it.copy(
                collectionOutcome = archive.outcome.name,
                patchReportsIncomplete = archive.patchReportsIncomplete
            ) }
            control.archive = archive.file
            if (activePreparation !== control) return
            if (control.cancelled) {
                val cancellation = confirmCancellation(app, control)
                val status = cancellation.optString("state")
                when (status) {
                    "CANCELLED" -> return
                    "SUCCEEDED" -> {
                        retainCompleted(control.operationId, ShellWorkClient.job(app, "log", control.operationId),
                            cancellation.getJSONObject("result"))
                        return
                    }
                    "FAILED", "INTERRUPTED" -> {
                        control.cancelled = false
                        val shellFailure = shellTerminalFailure(cancellation)
                        AppEventLogger.event(app, "storage_log_share_cancel_failed id=${safe(control.operationId)} " +
                            diagnostic(shellFailure, "cancellation"))
                        throw shellFailure
                    }
                    else -> throw java.io.IOException("Unexpected shell cancellation state: $status")
                }
            } else if (Thread.currentThread().isInterrupted) {
                if (archive.outcome == LogShareZip.CollectionOutcome.UNKNOWN) {
                    unknown(app, control.operationId, archive.detail)
                    return
                }
                throw InterruptedException("log export worker interrupted")
            }
            if (archive.outcome == LogShareZip.CollectionOutcome.UNKNOWN) {
                unknown(app, control.operationId, archive.detail)
                log(control.operationId, "shell export outcome unknown detail=${safe(archive.detail)}")
                return
            }
            if (!archive.ok || archive.file == null) {
                finish(control.operationId, StorageLogSharePhase.FAILED, archive.detail)
                return
            }
            val destinationPhase = when {
                restored.destination == ArchiveExportDestination.SAVE_AS -> StorageLogSharePhase.WAITING_FOR_DESTINATION
                !toDeveloper -> StorageLogSharePhase.WAITING_FOR_SHARE
                archive.file.length() >= SENTRY_ZIP_LIMIT_BYTES -> StorageLogSharePhase.OVERSIZED
                else -> StorageLogSharePhase.UPLOADING
            }
            synchronized(this) {
                if (activePreparation !== control || HudPrefs.isUserShutdownActive(app)) return
                val phase = if (control.cancelled) StorageLogSharePhase.ARCHIVE_READY else destinationPhase
                update(control.operationId) { it.copy(phase = phase, currentFile = archive.file.absolutePath,
                    archiveBytes = archive.file.length(), detail = "${archive.file.name} ${archive.detail}".trim()) }
                log(control.operationId, "phase=$phase archive_bytes=${archive.file.length()}")
                when (phase) {
                    StorageLogSharePhase.WAITING_FOR_DESTINATION -> {
                        if (!MainActivity.queueArchiveDocumentSave(control.operationId, false, archive.file.name))
                            saveAsFailed(control.operationId, "Unable to open destination picker")
                    }
                    StorageLogSharePhase.WAITING_FOR_SHARE ->
                        MainActivity.queueStorageShare(archive.file, submittedDays, control.operationId)
                    else -> Unit
                }
                if (phase != StorageLogSharePhase.UPLOADING) return
            }
            val uploadControl = StorageLogShareControl(control.operationId).apply {
                this.archive = archive.file
            }
            val uploadGeneration = registerUploadIfPreparationOwned(control, uploadControl)
            if (uploadGeneration == null) return
            try {
                uploadWorkers.execute {
                    uploadControl.worker = Thread.currentThread()
                    ShellWorkClient.beginExportObservation { generation != uploadGeneration }
                    try {
                        if (uploadControl.cancelled || HudPrefs.isUserShutdownActive(app)) return@execute
                        val upload = ShellWorkExports.upload(
                            app, archive.file, submittedDays, control.operationId, report!!, restored.mailbox)
                        publishUploadResultIfOwned(
                            uploadControl, uploadGeneration, upload, app)
                    } catch (unknown: InstrumentProxyManager.ShellWorkOutcomeUnknownException) {
                        unknown(app, control.operationId, diagnostic(unknown, "upload"))
                        AppEventLogger.event(app, "storage_log_upload_outcome_unknown " +
                            diagnostic(unknown, "upload"))
                    } catch (error: Exception) {
                        publishUploadResultIfOwned(uploadControl, uploadGeneration,
                            SentryLogUploader.Result(false, "", error.toString()), app)
                    } finally {
                        ShellWorkClient.endExportObservation()
                        synchronized(this) {
                            if (activeUploads[uploadControl.operationId] === uploadControl) {
                                activeUploads.remove(uploadControl.operationId)
                            }
                        }
                        uploadControl.worker = null
                        Thread.interrupted()
                    }
                }
            } catch (error: RuntimeException) {
                LogShareZip.deleteArtifact(archive.file)
                publishUploadResultIfOwned(
                    uploadControl,
                    uploadGeneration,
                    SentryLogUploader.Result(false, "", error.javaClass.simpleName),
                    app
                )
                synchronized(this) {
                    if (activeUploads[uploadControl.operationId] === uploadControl) {
                        activeUploads.remove(uploadControl.operationId)
                    }
                }
            }
        } catch (unknown: InstrumentProxyManager.ShellWorkOutcomeUnknownException) {
            unknown(app, control.operationId, diagnostic(unknown, "export"))
            AppEventLogger.event(app, "storage_log_share_outcome_unknown " + diagnostic(unknown, "export"))
        } catch (error: Exception) {
            if (activePreparation !== control) return
            if (reconcilingRestoredCancellation) {
                unknown(app, control.operationId, diagnostic(error, "restore-cancellation"))
                AppEventLogger.event(app, "storage_log_share_cancel_pending " +
                    diagnostic(error, "restore-cancellation"))
            } else if (!control.cancelled) {
                LogShareZip.deleteArtifact(control.archive)
                finish(control.operationId, StorageLogSharePhase.FAILED,
                    "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            } else {
                try {
                    val cancellation = confirmCancellation(app, control)
                    when (cancellation.optString("state")) {
                        "CANCELLED" -> Unit
                        "SUCCEEDED" -> {
                            retainCompleted(control.operationId, ShellWorkClient.job(app, "log", control.operationId),
                                cancellation.getJSONObject("result"))
                        }
                        "FAILED", "INTERRUPTED" -> {
                            control.cancelled = false
                            LogShareZip.deleteArtifact(control.archive)
                            val shellFailure = shellTerminalFailure(cancellation)
                            AppEventLogger.event(app, "storage_log_share_cancel_failed id=${safe(control.operationId)} " +
                                diagnostic(shellFailure, "cancellation"))
                            finish(control.operationId, StorageLogSharePhase.FAILED,
                                "${shellFailure.javaClass.simpleName}: ${shellFailure.message.orEmpty()}")
                        }
                        else -> unknown(app, control.operationId, diagnostic(error, "cancel-state"))
                    }
                } catch (unknown: InstrumentProxyManager.ShellWorkOutcomeUnknownException) {
                    unknown(app, control.operationId, diagnostic(unknown, "cancel"))
                    AppEventLogger.event(app, "storage_log_share_cancel_outcome_unknown " +
                        diagnostic(unknown, "cancellation"))
                } catch (reconcileFailure: Exception) {
                    unknown(app, control.operationId, diagnostic(reconcileFailure, "cancel-reconcile"))
                    AppEventLogger.event(app, "storage_log_share_cancel_pending " +
                        diagnostic(reconcileFailure, "cancellation-reconciliation"))
                }
            }
        } finally {
            ShellWorkClient.endExportObservation()
            LogShareZip.clearProgressListener()
            control.worker = null
            Thread.interrupted()
            if (control.cancelled && control.cancellationConfirmed) {
                completeCancellation(control)
            } else if (find(control.operationId)?.phase != StorageLogSharePhase.OVERSIZED) {
                releasePreparation(control)
            }
        }
    }

    @Synchronized
    private fun unknown(app: Context, id: String, detail: String) {
        val current = find(id) ?: return
        if (current.phase == StorageLogSharePhase.OUTCOME_UNKNOWN) return
        val saved = update(id) { it.copy(phase = StorageLogSharePhase.OUTCOME_UNKNOWN,
            lastPhase = current.phase.name, detail = detail, endedAtElapsedMs = SystemClock.elapsedRealtime()) } ?: return
        observe(app, saved)
    }

    private fun observe(app: Context, saved: StorageLogShareSnapshot) {
        val id = saved.operationId
        val upload = saved.lastPhase == StorageLogSharePhase.UPLOADING.name
        val owner = generation
        ExportRecovery.watch(app, if (upload) "upload" else "log",
            if (upload) ShellWorkExports.uploadWorkId(id) else id) { job, status ->
            if (!upload) LogShareZip.releaseResolvedPin(id, saved.selectedDays)
            synchronized(this) {
                if (generation != owner || find(id)?.phase != StorageLogSharePhase.OUTCOME_UNKNOWN ||
                    HudPrefs.isUserShutdownActive(app)) return@synchronized
                when (status.getString("state")) {
                    "CANCELLED" -> finish(id, StorageLogSharePhase.CANCELLED, "")
                    "SUCCEEDED" -> {
                        val result = status.getJSONObject("result")
                        if (upload) {
                            val receipt = ShellWorkExports.uploadResult(result)
                            finish(id, uploadPhase(receipt), receipt.detail, receipt.eventId)
                        } else {
                            retainCompleted(id, job, result)
                        }
                    }
                    else -> finish(id, StorageLogSharePhase.FAILED, diagnostic(shellTerminalFailure(status), "reconcile"))
                }
            }
        }
    }

    @Synchronized
    fun useRecoveredArchive(id: String) {
        val snapshot = find(id) ?: return
        if (snapshot.phase != StorageLogSharePhase.ARCHIVE_READY || snapshot.dismissed) return
        val file = File(snapshot.currentFile)
        if (eventContext == null) return
        if (!file.isFile || file.length() == 0L) {
            finish(id, StorageLogSharePhase.FAILED, "Prepared archive is missing")
        } else if (snapshot.destination == ArchiveExportDestination.SAVE_AS) {
            update(id) { it.copy(phase = StorageLogSharePhase.WAITING_FOR_DESTINATION) }
            if (!MainActivity.queueArchiveDocumentSave(id, false, file.name))
                saveAsFailed(id, "Unable to open destination picker")
        } else {
            update(id) { it.copy(phase = StorageLogSharePhase.WAITING_FOR_SHARE) }
            MainActivity.queueStorageShare(file, snapshot.selectedDays, id)
        }
    }

    @JvmStatic
    @Synchronized
    fun cancel(operationId: String): Boolean {
        val current = find(operationId) ?: return false
        if (current.phase == StorageLogSharePhase.SAVING_DOCUMENT) {
            return eventContext?.let { ArchiveDocumentSave.cancel(it, operationId) } == true
        }
        if (current.phase !in setOf(
                StorageLogSharePhase.PREPARING,
                StorageLogSharePhase.WAITING_FOR_WRITES,
                StorageLogSharePhase.WAITING_FOR_WORKER,
                StorageLogSharePhase.COPYING,
                StorageLogSharePhase.ARCHIVING,
                StorageLogSharePhase.OVERSIZED
            )) return false
        val control = activePreparation ?: return false
        if (control.operationId != operationId) return false
        if (current.phase == StorageLogSharePhase.OVERSIZED) {
            control.cancelled = true
            control.cancellationConfirmed = true
            completeCancellation(control)
        } else {
            update(operationId) { it.copy(phase = StorageLogSharePhase.CANCELLING) }
            log(operationId, "phase=CANCELLING")
            control.cancelWorker()
        }
        return true
    }

    @JvmStatic
    @Synchronized
    fun cancel() {
        latestState.value?.let { cancel(it.operationId) }
    }

    @JvmStatic
    @Synchronized
    fun shareOversized(operationId: String): Boolean {
        val current = find(operationId) ?: return false
        val control = activePreparation ?: return false
        val archive = control.archive ?: return false
        if (control.operationId != operationId || current.phase != StorageLogSharePhase.OVERSIZED ||
            !archive.isFile) return false
        update(operationId) { it.copy(phase = StorageLogSharePhase.WAITING_FOR_SHARE) }
        MainActivity.queueStorageShare(archive, current.selectedDays, operationId)
        releasePreparation(control)
        return true
    }

    @JvmStatic
    @Synchronized
    fun saveAsDestination(operationId: String, uri: Uri): Boolean {
        val current = find(operationId) ?: return false
        if (current.phase != StorageLogSharePhase.WAITING_FOR_DESTINATION ||
            current.destination != ArchiveExportDestination.SAVE_AS) return false
        val archive = current.currentFile.takeIf { it.isNotEmpty() }?.let(::File)
            ?.takeIf { it.isFile } ?: run {
                saveAsFailed(operationId, "Prepared archive is missing")
                return false
            }
        val app = eventContext ?: run {
            saveAsFailed(operationId, "Workflow context unavailable")
            return false
        }
        update(operationId) { it.copy(
            phase = StorageLogSharePhase.SAVING_DOCUMENT,
            savedBytes = 0L,
            saveTotalBytes = archive.length(),
            saveStartedAtElapsedMs = 0L,
            saveSucceeded = null,
            saveCancelled = false,
            detail = ""
        ) }
        val accepted = runCatching {
            ArchiveDocumentSave.request(app, operationId, uri, false, listOf(archive), archive.name, 0L)
        }.getOrDefault(false)
        if (!accepted) saveAsFailed(operationId, "Unable to start document copy")
        return accepted
    }

    @JvmStatic
    @Synchronized
    fun saveAsCancelled(operationId: String) {
        if (find(operationId)?.phase != StorageLogSharePhase.WAITING_FOR_DESTINATION) return
        completeDocumentSave(operationId, success = false, cancelled = true, detail = "")
    }

    @JvmStatic
    @Synchronized
    fun saveAsFailed(operationId: String, detail: String): Boolean {
        if (find(operationId)?.phase !in setOf(
                StorageLogSharePhase.WAITING_FOR_DESTINATION,
                StorageLogSharePhase.SAVING_DOCUMENT
            )) return false
        return completeDocumentSave(operationId, success = false, cancelled = false, detail = detail)
    }

    @JvmStatic
    @Synchronized
    fun saveAsFailed(operationId: String, attemptToken: String, detail: String): Boolean {
        if (!ArchiveDocumentSave.isLatestAttempt(operationId, attemptToken)) return false
        return saveAsFailed(operationId, detail)
    }

    @JvmStatic
    @Synchronized
    private fun saveAsCleanupWarning(operationId: String, detail: String): Boolean {
        val current = find(operationId) ?: return false
        if (current.destination != ArchiveExportDestination.SAVE_AS || detail.isBlank()) return false
        if (current.phase in setOf(StorageLogSharePhase.WAITING_FOR_DESTINATION,
                StorageLogSharePhase.SAVING_DOCUMENT)) {
            return completeDocumentSave(operationId, success = false, cancelled = false, detail = detail)
        }
        if (current.phase == StorageLogSharePhase.SAVE_RESULT) {
            if (current.detail != detail) {
                update(operationId) { it.copy(detail = detail) }
                log(operationId, "document_save_cleanup_warning detail=${safe(detail)}")
            }
            return !current.dismissed
        }
        return false
    }

    @JvmStatic
    @Synchronized
    fun saveAsCleanupWarning(operationId: String, attemptToken: String, detail: String): Boolean {
        if (!ArchiveDocumentSave.isLatestAttempt(operationId, attemptToken)) return false
        return saveAsCleanupWarning(operationId, detail)
    }

    @JvmStatic
    @Synchronized
    fun documentSaveStarted(operationId: String, totalBytes: Long) {
        val current = find(operationId) ?: return
        if (current.phase != StorageLogSharePhase.SAVING_DOCUMENT || current.saveStartedAtElapsedMs > 0L) return
        val updated = update(operationId) { it.copy(
            saveTotalBytes = totalBytes.coerceAtLeast(0L),
            saveStartedAtElapsedMs = SystemClock.elapsedRealtime()
        ) } ?: return
        log(operationId, "document_save_started bytes=${updated.saveTotalBytes}")
    }

    @JvmStatic
    @Synchronized
    fun documentSaveProgress(operationId: String, copiedBytes: Long, totalBytes: Long) {
        if (find(operationId)?.phase != StorageLogSharePhase.SAVING_DOCUMENT) return
        update(operationId, persistChange = false) { it.copy(
            savedBytes = copiedBytes.coerceAtLeast(0L),
            saveTotalBytes = totalBytes.coerceAtLeast(0L)
        ) }
    }

    @JvmStatic
    @Synchronized
    fun documentSaveFinished(operationId: String, success: Boolean, cancelled: Boolean, detail: String) {
        completeDocumentSave(operationId, success, cancelled, detail)
    }

    @Synchronized
    private fun completeDocumentSave(
        operationId: String,
        success: Boolean,
        cancelled: Boolean,
        detail: String
    ): Boolean {
        val current = find(operationId) ?: return false
        if (current.phase !in setOf(
                StorageLogSharePhase.WAITING_FOR_DESTINATION,
                StorageLogSharePhase.SAVING_DOCUMENT
            )) return false
        LogShareZip.deleteArtifact(current.currentFile.takeIf { it.isNotEmpty() }?.let(::File))
        val ended = SystemClock.elapsedRealtime()
        val updated = update(operationId) { it.copy(
            phase = StorageLogSharePhase.SAVE_RESULT,
            detail = detail,
            currentFile = "",
            savedBytes = if (success) it.saveTotalBytes else it.savedBytes,
            saveSucceeded = success,
            saveCancelled = cancelled,
            endedAtElapsedMs = ended
        ) } ?: return false
        log(operationId, "document_save_result success=$success cancelled=$cancelled " +
            "bytes=${updated.savedBytes}/${updated.saveTotalBytes} " +
            "duration_s=${if (updated.saveStartedAtElapsedMs > 0L)
                ((updated.endedAtElapsedMs - updated.saveStartedAtElapsedMs).coerceAtLeast(0L) / 1000L) else 0L} " +
            "detail=${safe(detail)}")
        eventContext?.let { MainActivity.refreshAfterStorageShare(it, "document-save") }
        return true
    }

    @JvmStatic
    @Synchronized
    fun dismiss(operationId: String): Boolean {
        val current = find(operationId) ?: return false
        if (current.phase in setOf(
                StorageLogSharePhase.PREPARING,
                StorageLogSharePhase.WAITING_FOR_WRITES,
                StorageLogSharePhase.WAITING_FOR_WORKER,
                StorageLogSharePhase.COPYING,
                StorageLogSharePhase.ARCHIVING,
                StorageLogSharePhase.CANCELLING,
                StorageLogSharePhase.OVERSIZED,
                StorageLogSharePhase.WAITING_FOR_SHARE,
                StorageLogSharePhase.WAITING_FOR_DESTINATION,
                StorageLogSharePhase.SAVING_DOCUMENT
            )) return false
        update(operationId) { it.copy(dismissed = true) }
        log(operationId, "dismissed phase=${current.phase}")
        return true
    }

    @JvmStatic
    @Synchronized
    fun dismiss() {
        latestState.value?.let { dismiss(it.operationId) }
    }

    @JvmStatic
    @Synchronized
    fun replaceCompletedForNewOperation() {
        removeCompletedRegularShares()
    }

    @JvmStatic
    fun shutdown() {
        shutdownLocked()
    }

    @Synchronized
    private fun shutdownLocked() {
        generation += 1L
        ExportRecovery.stop(configuration = false)
        val savingIds = state.value.filter { it.phase == StorageLogSharePhase.SAVING_DOCUMENT }
            .map { it.operationId }
        eventContext?.let { app -> savingIds.forEach { ArchiveDocumentSave.cancel(app, it) } }
        activePreparation?.let {
            it.cancelWorker()
            releasePreparation(it)
        }
        activeUploads.values.toList().forEach {
            it.cancelWorker()
        }
        activeUploads.clear()
        eventContext?.let { app ->
            val prefs = ShellRuntimeSession.prefs(app)
            val editor = prefs.edit()
            prefs.all.keys.filter { it.startsWith("share_work_") }.forEach { editor.remove(it) }
            editor.commit()
        }
        reports.clear()
        state.value = emptyList()
        latestState.value = null
        eventContext = null
    }

    @JvmStatic
    @Synchronized
    fun androidShareLaunched(operationId: String): Boolean {
        val current = find(operationId) ?: return false
        if (current.phase != StorageLogSharePhase.WAITING_FOR_SHARE) return false
        update(operationId) {
            it.copy(
                phase = StorageLogSharePhase.READY,
                detail = "android_share_chooser_opened",
                endedAtElapsedMs = SystemClock.elapsedRealtime()
            )
        }
        log(operationId, "terminal phase=READY result=android_share_launched")
        // Oversized Sentry shares are completed from their ID-scoped snapshot so an older
        // chooser cannot clear a newer selection through the legacy global share event.
        return !current.toDeveloper
    }

    @JvmStatic
    @Synchronized
    fun androidShareFailed(operationId: String, detail: String): Boolean {
        val current = find(operationId) ?: return false
        if (current.phase != StorageLogSharePhase.WAITING_FOR_SHARE) return false
        LogShareZip.deleteArtifact(current.currentFile.takeIf { it.isNotEmpty() }?.let(::File))
        finish(operationId, StorageLogSharePhase.FAILED, detail)
        return true
    }

    @Synchronized
    private fun preparationProgress(control: StorageLogShareControl,
                                    phase: StorageLogSharePhase, done: Int, total: Int) {
        if (activePreparation !== control || control.cancelled) return
        val current = find(control.operationId) ?: return
        val changedPhase = current.phase != phase
        val boundedTotal = total.coerceAtLeast(0)
        val boundedDone = done.coerceIn(0, boundedTotal)
        if (!changedPhase && current.progressFilesDone == boundedDone &&
            current.progressFilesTotal == boundedTotal) return
        update(control.operationId, persistChange = changedPhase) {
            it.copy(phase = phase, progressFilesDone = boundedDone, progressFilesTotal = boundedTotal)
        }
        if (changedPhase) log(control.operationId, "phase=$phase archive_bytes=${current.archiveBytes}")
    }

    @Synchronized
    private fun transition(
        control: StorageLogShareControl,
        phase: StorageLogSharePhase,
        detail: String = "",
        currentFile: String = "",
        archiveBytes: Long = 0L
    ): Boolean {
        if (activePreparation !== control || control.cancelled) return false
        val changed = update(control.operationId) {
            it.copy(
                phase = phase,
                progressFilesDone = 0,
                progressFilesTotal = 0,
                detail = detail,
                currentFile = currentFile.ifEmpty { it.currentFile },
                archiveBytes = if (archiveBytes > 0L) archiveBytes else it.archiveBytes
            )
        } ?: return false
        log(control.operationId, "phase=$phase archive_bytes=${changed.archiveBytes}")
        return true
    }

    @Synchronized
    private fun retainCompleted(id: String, job: File, result: org.json.JSONObject) {
        if (find(id) == null) return
        val file = ShellWorkFiles.inside(job, result.getString("file"))
        if (!file.isFile || file.length() <= 0) {
            finish(id, StorageLogSharePhase.FAILED, "Prepared archive is missing")
            return
        }
        // Cancellation or a late reply must not launch a chooser or start an upload.
        update(id) { it.copy(currentFile = file.path, archiveBytes = file.length(),
            collectionOutcome = result.optString("outcome"),
            patchReportsIncomplete = result.optBoolean("incompleteReports")) }
        finish(id, StorageLogSharePhase.ARCHIVE_READY, result.optString("detail"))
    }

    @Synchronized
    private fun finish(
        operationId: String,
        phase: StorageLogSharePhase,
        detail: String,
        eventId: String = ""
    ): Boolean {
        val ended = SystemClock.elapsedRealtime()
        val changed = update(operationId) {
            storageLogShareTerminal(it, phase, detail, eventId, ended)
        } ?: return false
        log(operationId, "terminal phase=$phase duration_ms=" +
            (ended - changed.startedAtElapsedMs).coerceAtLeast(0L) +
            " detail=${safe(detail)} event_id=${safe(eventId)}")
        return true
    }

    @Synchronized
    private fun releasePreparation(control: StorageLogShareControl) {
        if (activePreparation !== control) return
        activePreparation = null
        MainActivity.releaseShareOperation()
    }

    @Synchronized
    private fun completeCancellation(control: StorageLogShareControl) {
        if (!control.cancellationConfirmed) return
        val current = find(control.operationId)
        if (current != null && current.phase != StorageLogSharePhase.CANCELLED) {
            LogShareZip.deleteArtifact(control.archive)
            finish(control.operationId, StorageLogSharePhase.CANCELLED, "")
            eventContext?.let { MainActivity.refreshAfterStorageShare(it, "share-cancel") }
        }
        releasePreparation(control)
    }

    private fun confirmCancellation(app: Context, control: StorageLogShareControl): org.json.JSONObject {
        val wasInterrupted = Thread.interrupted()
        try {
            if (!ShellWorkClient.hasRequest(app, "log", control.operationId)) {
                control.cancellationConfirmed = true
                return org.json.JSONObject().put("state", "CANCELLED")
            }
            val job = ShellWorkClient.job(app, "log", control.operationId)
            val state = ShellWorkExports.cancelAndConfirm(app, job)
            if (state.optString("state") == "CANCELLED") control.cancellationConfirmed = true
            return state
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    private fun shellTerminalFailure(state: org.json.JSONObject): java.io.IOException {
        val status = state.optString("state", "unknown")
        val result = state.optJSONObject("result")
        val detail = result?.optString("error")?.takeIf { it.isNotEmpty() }
            ?: "Shell work $status"
        val error = java.io.IOException(detail)
        result?.optString("diagnostic")?.takeIf { it.isNotEmpty() }?.let {
            error.addSuppressed(java.io.IOException(it))
        }
        return error
    }

    private fun diagnostic(error: Throwable, stage: String): String =
        FailureDiagnostics.format(error, "storage-log-share", stage)
            .replace('\n', ' ').replace('\r', ' ')

    @Synchronized
    private fun addSnapshot(snapshot: StorageLogShareSnapshot, save: Boolean = true) {
        state.value = state.value.filterNot { it.operationId == snapshot.operationId } + snapshot
        latestState.value = snapshot
        if (save) persist(snapshot)
    }

    @Synchronized
    private fun registerUploadIfPreparationOwned(
        preparation: StorageLogShareControl,
        upload: StorageLogShareControl
    ): Long? {
        if (activePreparation !== preparation || preparation.cancelled) return null
        activeUploads[preparation.operationId] = upload
        return generation
    }

    @Synchronized
    private fun publishUploadResultIfOwned(
        control: StorageLogShareControl,
        submittedGeneration: Long,
        upload: SentryLogUploader.Result,
        app: Context
    ): Boolean {
        if (!storageLogShareUploadMayPublish(
                control, submittedGeneration, generation, activeUploads[control.operationId])) {
            return false
        }
        if (!finish(
                control.operationId,
                uploadPhase(upload),
                upload.detail,
                upload.eventId
            )) return false
        MainActivity.refreshAfterStorageShare(app, "sentry-share")
        return true
    }

    private fun uploadPhase(upload: SentryLogUploader.Result): StorageLogSharePhase = when {
        upload.ok -> StorageLogSharePhase.SENT
        upload.unconfirmed -> StorageLogSharePhase.DELIVERY_UNCONFIRMED
        else -> StorageLogSharePhase.FAILED
    }

    @Synchronized
    private fun update(
        operationId: String,
        persistChange: Boolean = true,
        transform: (StorageLogShareSnapshot) -> StorageLogShareSnapshot
    ): StorageLogShareSnapshot? {
        val (updated, changed) = updateStorageLogShareOperation(
            state.value, operationId, transform)
        if (changed == null) return null
        state.value = updated
        if (latestState.value?.operationId == operationId) latestState.value = changed
        if (changed.dismissed && retireOnDismiss(changed.phase) &&
            (changed.toDeveloper || changed.phase == StorageLogSharePhase.ARCHIVE_READY)) {
            forget(operationId)
        } else if (persistChange) persist(changed)
        return changed
    }

    @Synchronized
    private fun find(operationId: String): StorageLogShareSnapshot? =
        state.value.firstOrNull { it.operationId == operationId }

    private fun retireOnDismiss(phase: StorageLogSharePhase) = phase in setOf(
        StorageLogSharePhase.READY, StorageLogSharePhase.SENT, StorageLogSharePhase.FAILED,
        StorageLogSharePhase.DELIVERY_UNCONFIRMED, StorageLogSharePhase.CANCELLED,
        StorageLogSharePhase.SAVE_RESULT, StorageLogSharePhase.ARCHIVE_READY)

    private fun forget(id: String) {
        reports.remove(id)
        state.value = state.value.filterNot { it.operationId == id }
        latestState.value = state.value.lastOrNull()
        eventContext?.let { app ->
            if (ShellRuntimeSession.prefs(app).edit().remove("share_work_" + id).commit())
                restorationWorker.execute { ShellWorkClient.retireUploadReport(app, id) }
        }
    }

    @Synchronized
    private fun removeCompletedRegularShares() {
        val before = state.value
        state.value = state.value.filter { snapshot ->
            snapshot.toDeveloper || snapshot.phase in setOf(
                StorageLogSharePhase.OUTCOME_UNKNOWN, StorageLogSharePhase.ARCHIVE_READY,
                StorageLogSharePhase.CANCELLING,
                StorageLogSharePhase.PREPARING,
                StorageLogSharePhase.WAITING_FOR_WRITES,
                StorageLogSharePhase.WAITING_FOR_WORKER,
                StorageLogSharePhase.COPYING,
                StorageLogSharePhase.ARCHIVING,
                StorageLogSharePhase.WAITING_FOR_SHARE,
                StorageLogSharePhase.WAITING_FOR_DESTINATION,
                StorageLogSharePhase.SAVING_DOCUMENT
            )
        }
        for (old in before) if (state.value.none { it.operationId == old.operationId })
            eventContext?.let { ShellRuntimeSession.prefs(it).edit().remove("share_work_" + old.operationId).commit() }
        latestState.value = state.value.lastOrNull()
    }

    @JvmStatic
    @Synchronized
    fun restore(context: Context) {
        if (HudPrefs.isUserShutdownActive(context)) return
        eventContext = context.applicationContext
        val saved = ShellRuntimeSession.prefs(context).all.filterKeys { it.startsWith("share_work_") }
        for ((_, raw) in saved) try {
            val value = org.json.JSONObject(raw.toString())
            val phase = StorageLogSharePhase.valueOf(value.getString("phase"))
            val id = value.getString("id")
            if (find(id) != null) continue
            if (value.optBoolean("developer") && value.optBoolean("dismissed") && retireOnDismiss(phase)) {
                forget(id)
                continue
            }
            if (!ShellWorkClient.sameExportBoot(context, value, "log")) continue
            val days = ShellWorkEntryPoint.strings(value.getJSONArray("days"))
            val developer = value.optBoolean("developer")
            val mailbox = LogMailboxSnapshot.readFrom(value)
            val destination = value.optString("destination").let {
                runCatching { ArchiveExportDestination.valueOf(it) }.getOrNull()
            } ?: if (developer) ArchiveExportDestination.DEVELOPER else ArchiveExportDestination.SHARE
            val report = if (developer) SentryLogReport(value.optString("comment"), value.optString("title")) else null
            if (phase in setOf(StorageLogSharePhase.PREPARING, StorageLogSharePhase.WAITING_FOR_WRITES,
                    StorageLogSharePhase.WAITING_FOR_WORKER, StorageLogSharePhase.COPYING,
                    StorageLogSharePhase.ARCHIVING, StorageLogSharePhase.CANCELLING,
                    StorageLogSharePhase.OVERSIZED, StorageLogSharePhase.WAITING_FOR_SHARE)) {
                if (report != null) reports[id] = report
                addSnapshot(StorageLogShareSnapshot(id, phase, value.getLong("started"), value.getLong("elapsed"),
                    selectedDays = days, toDeveloper = developer, mailbox = mailbox, currentFile = value.optString("file"),
                    archiveBytes = value.optLong("archiveBytes"), reportTitle = value.optString("title"),
                    foundFiles = value.optInt("count"), knownBytes = value.optLong("bytes"),
                    selectionRevision = value.optInt("revision"), inventoryComplete = true,
                    collectionOutcome = value.optString("collectionOutcome"),
                    patchReportsIncomplete = value.optBoolean("patchReportsIncomplete", false),
                    dismissed = value.optBoolean("dismissed"), destination = destination), save = false)
                // A single preparation queue resumes the same retained jobs, never a new upload.
                val owner = generation
                restorationWorker.execute {
                    while (!HudPrefs.isUserShutdownActive(context)) {
                        synchronized(this) { if (owner != generation || find(id) == null) return@execute }
                        if (startWithDestination(context, days, destination,
                                value.optInt("count"), value.optLong("bytes"),
                                report, value.optInt("revision"), id)) break
                        Thread.sleep(100)
                    }
                }
            } else if (phase == StorageLogSharePhase.WAITING_FOR_DESTINATION ||
                phase == StorageLogSharePhase.SAVING_DOCUMENT) {
                val snapshot = StorageLogShareSnapshot(id, phase, value.getLong("started"), value.getLong("elapsed"),
                    value.optLong("ended"), selectedDays = days, toDeveloper = developer, mailbox = mailbox,
                    currentFile = value.optString("file"), archiveBytes = value.optLong("archiveBytes"),
                    detail = value.optString("detail"), eventId = value.optString("event"),
                    dismissed = value.optBoolean("dismissed"), reportTitle = value.optString("title"),
                    selectionRevision = value.optInt("revision"), foundFiles = value.optInt("count"),
                    knownBytes = value.optLong("bytes"), inventoryComplete = true,
                    collectionOutcome = value.optString("collectionOutcome"),
                    patchReportsIncomplete = value.optBoolean("patchReportsIncomplete", false),
                    destination = destination, savedBytes = value.optLong("savedBytes"),
                    saveTotalBytes = value.optLong("saveTotalBytes"),
                    saveStartedAtElapsedMs = value.optLong("saveStartedAtElapsed"),
                    saveSucceeded = if (value.has("saveSucceeded")) value.optBoolean("saveSucceeded") else null,
                    saveCancelled = value.optBoolean("saveCancelled"))
                addSnapshot(snapshot, save = false)
                if (phase == StorageLogSharePhase.SAVING_DOCUMENT) {
                    if (ArchiveDocumentSave.wasSaved(id)) {
                        documentSaveFinished(id, success = true, cancelled = false, detail = "")
                    } else if (ArchiveDocumentSave.wasInterrupted(id) ||
                        (!ArchiveDocumentSave.isCopying(id) && !ArchiveDocumentSave.isRecovering(id))) {
                        saveAsFailed(id, ArchiveDocumentSave.recoveryDetail(id))
                    }
                } else if (snapshot.destination == ArchiveExportDestination.SAVE_AS &&
                    snapshot.currentFile.isNotEmpty() && File(snapshot.currentFile).isFile) {
                    if (ArchiveDocumentSave.wasInterrupted(id)) {
                        saveAsFailed(id, ArchiveDocumentSave.recoveryDetail(id))
                    } else if (!MainActivity.queueArchiveDocumentSave(id, false, File(snapshot.currentFile).name)) {
                        saveAsFailed(id, "Unable to restore destination picker")
                    }
                } else {
                    saveAsFailed(id, "Prepared archive is missing")
                }
            } else {
                val snapshot = StorageLogShareSnapshot(id, phase, value.getLong("started"), value.getLong("elapsed"),
                    value.optLong("ended"), selectedDays = days, toDeveloper = developer, mailbox = mailbox,
                    currentFile = value.optString("file"), archiveBytes = value.optLong("archiveBytes"),
                    detail = value.optString("detail"), eventId = value.optString("event"),
                    dismissed = value.optBoolean("dismissed"), reportTitle = value.optString("title"),
                    selectionRevision = value.optInt("revision"), foundFiles = value.optInt("count"),
                    knownBytes = value.optLong("bytes"), inventoryComplete = true,
                    collectionOutcome = value.optString("collectionOutcome"),
                    patchReportsIncomplete = value.optBoolean("patchReportsIncomplete", false),
                    destination = destination, savedBytes = value.optLong("savedBytes"),
                    saveTotalBytes = value.optLong("saveTotalBytes"),
                    saveStartedAtElapsedMs = value.optLong("saveStartedAtElapsed"),
                    saveSucceeded = if (value.has("saveSucceeded")) value.optBoolean("saveSucceeded") else null,
                    saveCancelled = value.optBoolean("saveCancelled"), lastPhase = value.optString("lastPhase"))
                if (report != null) reports[id] = report
                addSnapshot(snapshot, save = false)
                if (phase == StorageLogSharePhase.OUTCOME_UNKNOWN) observe(context, snapshot)
                if (phase == StorageLogSharePhase.UPLOADING) {
                    // A crash can occur after switching phases but before registering the request.
                    try {
                        if (!ShellWorkClient.hasRequest(context, "upload", ShellWorkExports.uploadWorkId(id)))
                            finish(id, StorageLogSharePhase.FAILED, "No retained upload request")
                        else unknown(context, id, "Restoring upload status")
                    } catch (error: InstrumentProxyManager.ShellWorkOutcomeUnknownException) {
                        unknown(context, id, diagnostic(error, "restore-upload"))
                    }
                }
            }
        } catch (error: Exception) { AppEventLogger.event(context, diagnostic(error, "restore")) }
    }

    private fun persist(current: StorageLogShareSnapshot) {
        val app = eventContext ?: return
        val value = org.json.JSONObject().put("id", current.operationId).put("phase", current.phase.name)
            .put("boot", ShellRuntimeSession.boot(app)).put("lastPhase", current.lastPhase)
            .put("days", org.json.JSONArray(current.selectedDays)).put("developer", current.toDeveloper)
            .put("title", current.reportTitle).put("comment", reports[current.operationId]?.comment.orEmpty())
            .put("started", current.startedAtEpochMs).put("elapsed", current.startedAtElapsedMs)
            .put("ended", current.endedAtElapsedMs).put("count", current.foundFiles).put("bytes", current.knownBytes)
            .put("revision", current.selectionRevision).put("file", current.currentFile)
            .put("archiveBytes", current.archiveBytes).put("detail", current.detail).put("event", current.eventId)
            .put("dismissed", current.dismissed).put("collectionOutcome", current.collectionOutcome)
            .put("patchReportsIncomplete", current.patchReportsIncomplete)
            .put("destination", current.destination.name).put("savedBytes", current.savedBytes)
            .put("saveTotalBytes", current.saveTotalBytes).put("saveStartedAtElapsed", current.saveStartedAtElapsedMs)
            .put("saveSucceeded", current.saveSucceeded).put("saveCancelled", current.saveCancelled)
        current.mailbox?.writeTo(value)
        ShellRuntimeSession.prefs(app).edit().putString("share_work_" + current.operationId, value.toString()).commit()
    }

    private fun log(operationId: String, detail: String) {
        eventContext?.let {
            AppEventLogger.event(it,
                "storage_log_share operation_id=$operationId ${safe(detail).take(240)}")
        }
    }

    private fun safe(value: String): String = value.replace('\n', ' ').replace('\r', ' ')
}
