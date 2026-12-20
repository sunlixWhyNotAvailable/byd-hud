package com.bydhud.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Reconcile the original ID only. Never submit, launch or replay an upload here. */
internal object ExportRecovery {
    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "export-reconciliation").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val pending = mutableMapOf<String, Observation>()
    private var listening = false

    private class Observation(
        val context: Context, val type: String, val id: String,
        val complete: (File, JSONObject) -> Unit
    ) {
        var failures = 0
        var scheduled: java.util.concurrent.ScheduledFuture<*>? = null
    }

    private fun schedule(job: Observation, seconds: Long) {
        job.scheduled?.cancel(false)
        job.scheduled = worker.schedule({ read(job) }, seconds, TimeUnit.SECONDS)
    }

    fun watch(context: Context, type: String, id: String, complete: (File, JSONObject) -> Unit) {
        worker.execute {
            if (!listening) {
                InstrumentProxyManager.get(context).addShellRecoveryListener {
                    worker.execute { pending.values.forEach { it.failures = 0; schedule(it, 1) } }
                }
                listening = true
            }
            val observation = Observation(context.applicationContext, type, id, complete)
            pending.put(id, observation)?.scheduled?.cancel(false)
            schedule(observation, 0)
        }
    }

    fun stop(configuration: Boolean) {
        worker.execute {
            pending.values.removeAll {
                val remove = (it.type == "configuration") == configuration
                if (remove) it.scheduled?.cancel(false)
                remove
            }
        }
    }

    private fun read(job: Observation) {
        if (pending[job.id] !== job) return
        val app = job.context
        if (HudPrefs.isUserShutdownActive(app)) {
            pending.remove(job.id)
            return
        }
        try {
            val file = File(ShellWorkFiles.root(app), job.type + "-" + job.id)
            val expected = ShellWorkClient.expected(app, file)
            val boot = ShellRuntimeSession.boot(app)
            if (boot < 0 || expected.optInt("boot", -1) != boot) throw IOException("Export boot unavailable or changed")
            var state = ShellWorkClient.state(app, file)
            if (state.optString("state") == "REGISTERED" || state.optString("state") == "REGISTERING") {
                // The original submitter has detached. Only the shell can rule out a
                // racing launch under the operation lock. Never cancel a live worker.
                if (HudPrefs.isUserShutdownActive(app)) {
                    pending.remove(job.id)
                    return
                }
                val request = JSONObject().put("unstartedExport", file.name)
                InstrumentProxyManager.get(app).retireExportArtifacts(request.toString(), false)
                state = ShellWorkClient.state(app, file)
            }
            if (ShellWorkClient.terminal(state.getString("state"))) {
                job.complete(file, state)
                pending.remove(job.id)
                return
            }
            if (state.optString("state") != "RUNNING") throw IOException("Unconfirmed state " + state.optString("state"))
            job.failures = 0
            schedule(job, 5)
        } catch (failure: Exception) {
            if (job.failures++ == 0) AppEventLogger.event(app,
                FailureDiagnostics.format(failure, job.id, "export-reconciliation"))
            // Unreachable workers wait for a connection signal after bounded retries.
            if (job.failures <= 3) schedule(job, when (job.failures) { 1 -> 2L; 2 -> 10L; else -> 30L })
        }
    }
}
