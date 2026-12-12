package com.bydhud.app

import io.sentry.JsonSerializer
import io.sentry.SentryOptions
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.StringWriter
import java.util.UUID
import java.util.zip.ZipFile

class LogMailboxSnapshotTest {
    @get:Rule val temp = TemporaryFolder()

    private fun archiveStatus(snapshot: LogMailboxSnapshot?): JSONObject {
        val health = JSONObject().put("lossObserved", false)
        snapshot?.writeTo(health)
        val report = JSONObject().put("generatedAt", 1_700_000_000_000L)
        val files = mutableListOf<LogShareZip.SnapshotFile>()
        LogShareZip.addWriterStatus(temp.newFolder(), files, listOf("20261212"), true, true,
            report, emptyList(), emptyList(), JSONObject(health.toString()))
        val archive = temp.newFile()
        LogShareZip.writeZip(archive, files, null, report)
        return ZipFile(archive).use { zip ->
            val entry = zip.getEntry(NavigatorPatchReportStore.exportDirectory(report) + "recording-status.json")
            zip.getInputStream(entry).bufferedReader().use { JSONObject(it.readText()) }
        }
    }

    private fun sentryEvent(snapshot: LogMailboxSnapshot?): JSONObject {
        val input = JSONObject()
        snapshot?.writeTo(input)
        val event = SentryLogUploader.buildManualUploadEvent("Logs", "navigation_logs", "20261212",
            "upload-id", "comment", LogMailboxSnapshot.readFrom(JSONObject(input.toString())))
        val writer = StringWriter()
        JsonSerializer(SentryOptions.empty()).serialize(event, writer)
        return JSONObject(writer.toString())
    }

    @Test fun confirmedExportKeepsLocalReplyAddressAcrossWithdrawalAndReopen() {
        val file = temp.newFile()
        val id = UUID.randomUUID().toString()
        val name = "Водій \"Їжак\" 🦔"
        val saved = temp.newFile()
        JdbcMailSql(file).use { db ->
            val store = MailStore(db)
            store.register(id, "private-secret", "private-binding", name, "private-description")
            val confirmed = LogMailboxSnapshot.capture(true, store.account(), false)!!
            store.consent(false)
            saved.writeText(JSONObject().also(confirmed::writeTo).toString())
        }
        val persisted = JSONObject(saved.readText())
        assertEquals(setOf("mailbox_active", "mailbox_id", "mailbox_nickname"), persisted.keySet())
        val restored = LogMailboxSnapshot.readFrom(persisted)
        val status = archiveStatus(restored)
        val event = sentryEvent(restored)
        assertTrue(status.getBoolean("mailbox_active"))
        assertEquals(id, status.getString("mailbox_id"))
        assertEquals(name, status.getString("mailbox_nickname"))
        assertEquals("true", event.getJSONObject("tags").getString("mailbox_active"))
        assertEquals(id, event.getJSONObject("tags").getString("mailbox_id"))
        assertEquals(name, event.getJSONObject("extra").getString("mailbox_nickname"))
        assertEquals("comment", event.getJSONObject("extra").getString("user_comment"))
        assertFalse((status.toString() + event.toString()).contains("private-"))

        JdbcMailSql(file).use { db ->
            val store = MailStore(db)
            assertInactive(LogMailboxSnapshot.capture(true, store.account(), false))
            store.consent(true)
            assertEquals(id, LogMailboxSnapshot.capture(true, store.account(), false)?.id)
            assertInactive(LogMailboxSnapshot.capture(true, store.account(), true))
        }
    }

    private fun assertInactive(snapshot: LogMailboxSnapshot?) {
        val status = archiveStatus(snapshot)
        val event = sentryEvent(snapshot)
        assertFalse(status.getBoolean("mailbox_active"))
        assertEquals("false", event.getJSONObject("tags").getString("mailbox_active"))
        for (output in listOf(status, event)) {
            assertFalse(output.toString().contains("mailbox_id"))
            assertFalse(output.toString().contains("mailbox_nickname"))
        }
    }

    @Test fun absentAccountIsInactiveButLegacyAndUninitializedExportsHaveNoMailFields() {
        assertInactive(LogMailboxSnapshot.capture(true, null, false))
        assertNull(LogMailboxSnapshot.capture(false, null, false))
        val legacy = LogMailboxSnapshot.readFrom(JSONObject().put("id", "operation-id"))
        assertFalse(archiveStatus(legacy).toString().contains("mailbox_"))
        assertFalse(sentryEvent(legacy).toString().contains("mailbox_"))
    }
}
