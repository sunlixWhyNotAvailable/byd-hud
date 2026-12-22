package com.bydhud.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** Executes the same SQL/transactions against an on-disk SQLite database on the host. */
internal class JdbcMailSql(file: File): MailSql, Closeable {
    private val db: Connection = DriverManager.getConnection("jdbc:sqlite:"+file.absolutePath)
    override fun close() = db.close()
    override fun exec(sql: String, vararg args: String) {
        db.prepareStatement(sql).use { s ->
            args.forEachIndexed { i,v -> s.setString(i+1,v) }
            s.executeUpdate()
        }
    }
    override fun rows(sql: String, vararg args: String) = db.prepareStatement(sql).use { s ->
        args.forEachIndexed { i,v -> s.setString(i+1,v) }
        s.executeQuery().use { r -> buildList { while(r.next()) add(List(r.metaData.columnCount) { r.getString(it+1) }) } }
    }
    override fun <T> atomic(work: () -> T): T {
        db.autoCommit=false
        try { return work().also { db.commit() } }
        catch(t: Throwable) { db.rollback(); throw t }
        finally { db.autoCommit=true }
    }
}

class MailStoreTest {
    @get:Rule val temp=TemporaryFolder()
    private fun newBox(s: MailStore) {
        s.register(UUID.randomUUID().toString(),"sealed-token","sealed-binding","driver","",initialNews=false)
        s.registered(MailServerState(1,true,false,false))
    }
    @Test fun anOfflineEditAfterRegistrationSurvivesRestartAndALateConfirmation() {
        val file=temp.newFile()
        val id=UUID.randomUUID().toString()
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.register(id,"sealed-token","sealed-binding","driver","")
            assertTrue(s.account()!!.news)
            assertNull(s.firstControl())
            assertFalse(s.valid(s.account()!!))
            assertTrue(s.registering(s.account()!!))
            s.consent(true,false)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals(true,s.account()!!.initialNews)
            val choice=s.firstControl()!!
            assertFalse(choice.news)
            s.registered(MailServerState(1,true,true,false))
            assertFalse(s.account()!!.news)
            assertTrue(s.account()!!.server.news)
            assertEquals(choice,s.firstControl())
            s.completeControl(choice,MailServerState(2,true,false,false))
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals(id,s.account()!!.id)
            assertFalse(s.account()!!.news)
            assertEquals(MailServerState(2,true,false,false),s.account()!!.server)
            assertNull(s.firstControl())
        }
    }
    @Test fun pageAndPendingAckSurviveReopenWithoutDuplicateLetterOrBanner() {
        val file=temp.newFile()
        val page=listOf(MailIncoming("57",500,"Subject","Body",false))
        JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s); s.banner(true)
            assertEquals(1,s.acceptPage(s.account()!!,page,"opaque"))
            val banner=s.pendingBanner().single()
            assertEquals("Subject",banner.subject)
            assertEquals("Body",banner.body)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals("opaque",s.account()!!.cursor)
            assertEquals(0,s.acceptPage(s.account()!!,page,"opaque"))
            assertEquals(listOf("57"),s.ackIds())
            assertEquals("57",s.pendingBanner().single().id)
            s.bannerShown(listOf("57"))
            assertTrue(s.pendingBanner().isEmpty())
            assertFalse(s.visible().single().read)
            s.acknowledged(s.ackIds())
            s.setRead(setOf("57"),true)
            assertTrue(s.visible().single().read)
            s.setRead(setOf("57"),false)
            s.folder(setOf("57"),"trash")
            s.folder(setOf("57"),"restore")
            assertFalse(s.visible().single().trash)
            s.folder(setOf("57"),"trash")
            s.folder(setOf("57"),"purge")
            assertTrue(s.visible().isEmpty())
            assertEquals(0,s.acceptPage(s.account()!!,page,"opaque"))
        }
    }
    @Test fun firstReadSurvivesOfflineTogglesAndWaitsForDeliveryAcrossRestarts() {
        val file=temp.newFile()
        val ids=setOf("31","32")
        JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s)
            s.acceptPage(s.account()!!,listOf(
                MailIncoming("31",1,"Personal","Body",false),
                MailIncoming("32",2,"Announcement","Body",true)),"page")
            assertTrue(s.setRead(setOf("31"),true))
            assertTrue(s.setRead(ids,true))
            s.setRead(ids,false)
            assertTrue(s.pendingReads().isEmpty())
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.acknowledged(s.ackIds())
            assertEquals(ids,s.pendingReads().toSet())
            assertFalse(s.setRead(ids,true))
            s.finishReads(listOf("31"))
            assertEquals(listOf("32"),s.pendingReads())
            s.consent(false)
            s.completeControl(s.firstControl()!!,MailServerState(2,false,false,false))
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.consent(true)
            s.completeControl(s.firstControl()!!,MailServerState(3,true,false,false))
            s.setRead(ids,false)
            assertFalse(s.setRead(ids,true))
            assertTrue(s.visible().all { it.read })
            assertTrue(s.pendingReads().isEmpty())
        }
    }
    @Test fun delayedPresentationCollectsBothDeliveriesWithoutCreatingReadReceipts() {
        for (enabled in listOf(true, false)) JdbcMailSql(temp.newFile()).use { db ->
            val store = MailStore(db)
            newBox(store)
            store.banner(enabled)
            for (i in 1..2) {
                val letter = MailIncoming("$i", i.toLong(), "subject", "body", false)
                store.acceptPage(store.account()!!, listOf(letter), "page-$i")
                store.acknowledged(store.ackIds())
            }
            val pending = store.pendingBanner().map { it.id }
            assertEquals(if (enabled) setOf("1", "2") else emptySet<String>(), pending.toSet())
            if (enabled) store.bannerShown(pending)
            assertTrue(store.pendingBanner().isEmpty())
            assertEquals(2, store.visible().count { !it.read })
            assertTrue(store.pendingReads().isEmpty())
        }
    }
    @Test fun showingOneBatchDoesNotConsumeNewMailAndDismissalDoesNotMarkRead() {
        val file=temp.newFile()
        JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s); s.banner(true)
            s.acceptPage(s.account()!!,listOf(MailIncoming("1",1,"first","body",false)),"a")
            val shown=s.pendingBanner().map { it.id }
            s.acceptPage(s.account()!!,listOf(MailIncoming("2",2,"second","body",false)),"b")
            s.bannerShown(shown)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            assertEquals(listOf("2"),s.pendingBanner().map { it.id })
            assertTrue(s.visible().none { it.read })
            s.consent(false)
            assertTrue(s.pendingBanner().isEmpty())
            assertEquals(2,s.visible().size)
        }
    }
    @Test fun aNewWithdrawalSupersedesUnsentGrantsButCannotBeErasedByALateGrantReply() {
        JdbcMailSql(temp.newFile()).use { db ->
            val s=MailStore(db)
            newBox(s)
            s.consent(true,true)
            val oldGrant=s.firstControl()!!
            s.consent(false)
            val withdrawal=s.firstControl()!!
            assertFalse(withdrawal.active)
            assertFalse(withdrawal.news)
            s.completeControl(oldGrant,MailServerState(2,true,true,false))
            assertEquals(withdrawal,s.firstControl())
            assertFalse(s.account()!!.active)
            assertTrue(s.account()!!.news)
        }
    }
    @Test fun announcementChoiceSurvivesWithdrawalReconciliationReopenAndRenewal() {
        for (choice in listOf(false,true)) {
            val file=temp.newFile()
            JdbcMailSql(file).use { db ->
                val s=MailStore(db); newBox(s)
                s.consent(true,choice)
                s.firstControl()?.let { s.completeControl(it,MailServerState(2,true,choice,false)) }
                s.consent(false)
                assertFalse(s.enqueue("subject","body",100))
            }
            JdbcMailSql(file).use { db ->
                val s=MailStore(db)
                val withdrawal=s.firstControl()!!
                assertFalse(withdrawal.active)
                assertFalse(withdrawal.news)
                s.completeControl(withdrawal,MailServerState(3,false,false,false))
                s.reconcile(MailServerState(3,false,false,false))
                assertFalse(s.account()!!.active)
                assertEquals(choice,s.account()!!.news)
                s.consent(true)
            }
            JdbcMailSql(file).use { db ->
                val s=MailStore(db)
                val renewal=s.firstControl()!!
                assertTrue(renewal.active)
                assertEquals(choice,renewal.news)
                s.completeControl(renewal,MailServerState(4,true,choice,false))
                s.reconcile(MailServerState(4,true,choice,false))
                assertTrue(s.account()!!.active)
                assertEquals(choice,s.account()!!.news)
                s.consent(true,!choice)
                assertEquals(!choice,s.account()!!.news)
                assertEquals(!choice,s.firstControl()!!.news)
            }
        }
    }
    @Test fun bulkRestorePreservesOriginalFoldersAndReadStateAfterReopen() {
        val file=temp.newFile()
        val original=JdbcMailSql(file).use { db ->
            val s=MailStore(db); newBox(s)
            s.acceptPage(s.account()!!,listOf(
                MailIncoming("1",100,"Unread","First",false),
                MailIncoming("2",200,"Read","Second",false)),"page")
            s.setRead(setOf("2"),true)
            assertTrue(s.enqueue("Outgoing","Third",300))
            val before=s.visible()
            s.folder(before.map { it.id }.toSet(),"trash")
            assertTrue(s.visible().all { it.trash })
            before
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            s.folder(original.map { it.id }.toSet(),"restore")
        }
        JdbcMailSql(file).use { db -> assertEquals(original,MailStore(db).visible()) }
    }
    @Test fun outboundKeepsSameRequestAcrossReopenAndWithdrawalFencesPreviousWork() {
        val file=temp.newFile()
        val request=JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.7.2-beta.5"); newBox(s)
            assertTrue(s.enqueue("subject","body",100))
            s.outgoing()!!
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"3.7.2-beta.6")
            assertEquals(request,s.outgoing())
            assertTrue(s.enqueue("subject","body",101,request.id))
            assertFalse(s.enqueue("other","body",102,request.id))
            val payload=s.outgoing()!!.submission()
            assertEquals("byd-hud",payload.getString("appId"))
            assertEquals("3.7.2-beta.5",payload.getString("appVersion"))
            assertEquals(request.id,payload.getString("requestId"))
            assertEquals(listOf(request),s.visible())
            val before=s.account()!!
            s.consent(false)
            s.consent(true)
            assertEquals(0,s.acceptPage(before,listOf(MailIncoming("1",1,"old","old",false)),"stale"))
            assertNull(s.outgoing())
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db)
            val revoke=s.firstControl()!!
            assertFalse(revoke.active)
            s.completeControl(revoke,MailServerState(2,false,false,false))
            val renew=s.firstControl()!!
            assertTrue(renew.active)
            s.completeControl(renew,MailServerState(3,true,false,false))
            assertTrue(s.account()!!.active)
            assertEquals("held",s.visible().single().delivery)
            assertEquals(request.body,s.visible().single().body)
            assertNull(s.outgoing())
        }
    }
    @Test fun versionConfirmationPreservesMailboxAndCannotRaceWithdrawal() {
        val file=temp.newFile()
        val id=UUID.randomUUID().toString()
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"1.0")
            s.register(id,"sealed-token","sealed-binding","driver","",initialNews=false)
            s.registered(MailServerState(1,true,false,false))
            s.acceptPage(s.account()!!,listOf(MailIncoming("7",5,"Hello","Body",false)),"page")
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"1.1")
            val a=s.account()!!
            assertEquals("sealed-binding",a.binding)
            assertEquals("1.0",a.lastReportedVersion)
            s.consent(false)
            s.versionReported(a,a.binding,a.server)
            assertEquals("1.0",s.account()!!.lastReportedVersion)
            s.completeControl(s.firstControl()!!,MailServerState(2,false,false,false))
            s.consent(true)
            s.completeControl(s.firstControl()!!,MailServerState(3,true,false,false))
            val renewed=s.account()!!
            s.versionReported(renewed,renewed.binding,renewed.server)
        }
        JdbcMailSql(file).use { db ->
            val s=MailStore(db,"1.0")
            val a=s.account()!!
            assertEquals("1.1",a.lastReportedVersion)
            assertEquals("sealed-binding",a.binding)
            s.versionReported(a,a.binding,a.server)
            assertEquals(a.copy(lastReportedVersion="1.0"),s.account())
            assertEquals(id,a.id)
            assertEquals("page",a.cursor)
            assertEquals("7",s.visible().single().id)
        }
    }
}
