package dev.octoshrimpy.quik.worker

import androidx.work.Data
import androidx.work.ListenableWorker.Result
import dev.octoshrimpy.quik.blocking.BlockingClient.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReceiveMmsWorkerTest {

    @get:Rule val folder = TemporaryFolder()

    private val fixture = ReceiveWorkerFixture()
    private lateinit var download: File

    private val persist = listOf("download.persist")
    private val lookUp = persist + listOf(
        "sync.syncMessage(uri, 0)",
        "active.getActiveConversation()"
    )
    private val askBlocking = listOf("blocking.shouldBlock(+14155551234)")
    private val markRead = listOf("messages.markRead([42])")
    private val markBlocked = markRead + "conversations.markBlocked([42], 3, spam)"
    private val checkFilters = listOf("filters.isBlocked(hello, +14155551234, contacts)")
    private val deleteMessage = listOf("messages.deleteMessages([1])")
    private val updateConversation = listOf(
        "conversations.updateConversations([42])",
        "conversations.getOrCreateConversation(42, true)"
    )
    private val unarchive = listOf("conversations.markUnarchived([42])")
    private val announce = listOf(
        "notifications.update(42)",
        "shortcuts.updateShortcuts()",
        "shortcuts.getOrCreateShortcut(42)",
        "shortcuts.updateBadge()",
        "widgets.sendDatasetChanged()"
    )
    // the acknowledgement and the notify response each check for a transaction id. there is none
    // here, so nothing is really sent
    private val respondToMmsc = listOf("mmsc.getTransactionId()", "mmsc.getTransactionId()")
    private val closeRealms = listOf("realm.close()")

    @Before
    fun setUp() {
        download = folder.newFile().apply { writeText("pdu") }
    }

    private fun check(result: Result, calls: List<String>) {
        assertEquals(result, fixture.runMms(fixture.mmsInput(download)))
        assertEquals(calls.joinToString("\n"), fixture.calls.joinToString("\n"))
        assertFalse("the downloaded file should be deleted", download.exists())
    }

    private val failure get() = Result.failure(fixture.mmsInput(download))

    @Test
    fun announcesNewMessage() = check(Result.success(),
        lookUp + askBlocking + checkFilters + updateConversation + announce + respondToMmsc + closeRealms)

    @Test
    fun unarchivesConversationOnce() {
        fixture.conversation!!.archived = true
        check(Result.success(), lookUp + askBlocking + checkFilters + updateConversation +
                unarchive + announce + respondToMmsc + closeRealms)
    }

    @Test
    fun marksReadWhenConversationIsOpen() {
        fixture.activeConversation = ReceiveWorkerFixture.THREAD_ID
        check(Result.success(), lookUp + markRead + askBlocking + checkFilters +
                updateConversation + announce + respondToMmsc + closeRealms)
    }

    // unlike for an SMS, this is a success, and the carrier isn't told
    @Test
    fun blockedSenderIsMarkedBlockedAndNotAnnounced() {
        fixture.action = Action.Block("spam")
        check(Result.success(fixture.mmsInput(download)), lookUp + askBlocking + markBlocked +
                checkFilters + updateConversation + closeRealms)
    }

    // unlike for an SMS, this is a success, and the carrier is told
    @Test
    fun blockedSenderIsDeletedWhenDropIsOn() {
        fixture.action = Action.Block("spam")
        fixture.dropBlocked = true
        check(Result.success(), lookUp + askBlocking + deleteMessage + respondToMmsc + closeRealms)
    }

    @Test
    fun unblockedSenderIsUnblockedAndAnnounced() {
        fixture.action = Action.Unblock
        fixture.conversation!!.blocked = true
        check(Result.success(), lookUp + askBlocking + "conversations.markUnblocked(42)" +
                checkFilters + updateConversation + announce + respondToMmsc + closeRealms)
    }

    @Test
    fun blockedMemberBlocksTheWholeGroup() {
        fixture.conversation = fixture.conversationWith(ReceiveWorkerFixture.ADDRESS, "+14155550000")
        fixture.action = Action.Block("spam")
        check(Result.success(fixture.mmsInput(download)), lookUp + askBlocking + markBlocked +
                checkFilters + updateConversation + closeRealms)
    }

    @Test
    fun memberWhoIsNotBlockedUnblocksTheWholeGroup() {
        fixture.conversation = fixture.conversationWith(ReceiveWorkerFixture.ADDRESS, "+14155550000")
        fixture.conversation!!.blocked = true
        fixture.action = Action.Unblock
        check(Result.success(), lookUp + askBlocking + "conversations.markUnblocked(42)" +
                checkFilters + updateConversation + announce + respondToMmsc + closeRealms)
    }

    @Test
    fun messageMatchingAFilterIsDeleted() {
        fixture.matchesFilter = true
        check(failure, lookUp + askBlocking + checkFilters + deleteMessage + closeRealms)
    }

    @Test
    fun failsWithoutConversation() {
        fixture.conversation = null
        check(failure, lookUp + askBlocking + checkFilters + updateConversation + closeRealms)
    }

    @Test
    fun failsWhenMessageCannotBeSynced() {
        fixture.message = null
        check(failure, persist + "sync.syncMessage(uri, 0)" + closeRealms)
    }

    @Test
    fun doesNothingMoreWhenMessageCannotBeStored() {
        fixture.mmsPersisted = false
        check(Result.success(), persist + closeRealms)
    }

    // unlike for an SMS, errors are caught
    @Test
    fun errorsAreCaught() {
        fixture.blockingError = IllegalStateException("blocking client broke")
        check(Result.success(), lookUp + askBlocking + closeRealms)
    }

    @Test
    fun failsWithoutInput() {
        assertEquals(Result.failure(Data.EMPTY), fixture.runMms(Data.EMPTY))
        assertEquals(closeRealms, fixture.calls)
    }

}
