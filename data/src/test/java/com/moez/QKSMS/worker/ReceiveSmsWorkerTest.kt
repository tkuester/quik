package dev.octoshrimpy.quik.worker

import androidx.work.Data
import androidx.work.ListenableWorker.Result
import dev.octoshrimpy.quik.blocking.BlockingClient.Action
import io.reactivex.Single
import io.reactivex.schedulers.TestScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.TimeUnit

class ReceiveSmsWorkerTest {

    private val fixture = ReceiveWorkerFixture()

    private val lookUp = listOf("messages.getMessage(1)", "blocking.shouldBlock(+14155551234)")
    private val markBlocked = listOf("conversations.markBlocked([42], 3, spam)", "messages.markRead([42])")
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
    private val closeRealms = listOf("realm.close()")

    private fun check(result: Result, calls: List<String>, input: Data = fixture.smsInput()) {
        assertEquals(result, fixture.runSms(input))
        assertEquals(calls.joinToString("\n"), fixture.calls.joinToString("\n"))
    }

    private val failure = Result.failure(fixture.smsInput())

    @Test
    fun announcesNewMessage() =
        check(Result.success(), lookUp + checkFilters + updateConversation + announce + closeRealms)

    @Test
    fun unarchivesConversationOnce() {
        fixture.conversation!!.archived = true
        check(Result.success(),
            lookUp + checkFilters + updateConversation + unarchive + announce + closeRealms)
    }

    @Test
    fun blockedSenderIsMarkedBlockedAndNotAnnounced() {
        fixture.action = Action.Block("spam")
        check(Result.success(), lookUp + checkFilters + updateConversation + markBlocked + closeRealms)
    }

    @Test
    fun blockedSenderIsDeletedWhenDropIsOn() {
        fixture.action = Action.Block("spam")
        fixture.dropBlocked = true
        check(Result.success(), lookUp + deleteMessage + closeRealms)
    }

    @Test
    fun dropOnlyAffectsBlockedSenders() {
        fixture.dropBlocked = true
        check(Result.success(), lookUp + checkFilters + updateConversation + announce + closeRealms)
    }

    @Test
    fun unblockedSenderIsUnblockedAndAnnounced() {
        fixture.action = Action.Unblock
        fixture.conversation!!.blocked = true
        check(Result.success(), lookUp + checkFilters + updateConversation +
                "conversations.markUnblocked(42)" + announce + closeRealms)
    }

    @Test
    fun conversationBlockedInTheAppIsNotAnnounced() {
        fixture.conversation!!.blocked = true
        fixture.conversation!!.archived = true
        check(Result.success(),
            lookUp + checkFilters + updateConversation + "messages.markRead([42])" + closeRealms)
    }

    @Test
    fun messageMatchingAFilterIsDeleted() {
        fixture.matchesFilter = true
        check(Result.success(), lookUp + checkFilters + deleteMessage + closeRealms)
    }

    @Test
    fun blockedSenderMatchingAFilterIsDeleted() {
        fixture.action = Action.Block("spam")
        fixture.matchesFilter = true
        check(Result.success(), lookUp + checkFilters + deleteMessage + closeRealms)
    }

    @Test
    fun failsWithoutConversation() {
        fixture.conversation = null
        check(failure, lookUp + checkFilters + updateConversation + closeRealms)
    }

    @Test
    fun failsWithoutMessage() {
        fixture.message = null
        check(failure, listOf("messages.getMessage(1)") + closeRealms)
    }

    @Test
    fun failsWithoutMessageId() =
        check(Result.failure(Data.EMPTY), closeRealms, input = Data.EMPTY)

    @Test
    fun closesRealmsWhenSomethingThrows() {
        val error = IllegalStateException("database broke")
        fixture.loadError = error
        try {
            fixture.runSms(fixture.smsInput())
            fail("should have thrown")
        } catch (e: IllegalStateException) {
            assertSame(error, e)
        }
        assertEquals(listOf("messages.getMessage(1)") + closeRealms, fixture.calls)
    }

    @Test
    fun announcesWhenBlockingClientThrows() {
        fixture.blockingAnswer = { throw IllegalStateException("blocking app broke") }
        check(Result.success(), lookUp + checkFilters + updateConversation + announce + closeRealms)
    }

    @Test
    fun announcesWhenBlockingClientReturnsError() {
        fixture.blockingAnswer = { Single.error(IllegalStateException("blocking app broke")) }
        check(Result.success(), lookUp + checkFilters + updateConversation + announce + closeRealms)
    }

    @Test(timeout = 5000)
    fun announcesWhenBlockingClientDoesNotAnswer() {
        val clock = TestScheduler()
        fixture.computation = clock
        fixture.blockingAnswer = {
            // once the worker is waiting for it
            Single.never<Action>().doOnSubscribe {
                Thread {
                    while (!fixture.finished) {
                        clock.advanceTimeBy(1, TimeUnit.SECONDS)
                        Thread.sleep(1)
                    }
                }.start()
            }
        }
        check(Result.success(), lookUp + checkFilters + updateConversation + announce + closeRealms)
    }

    @Test
    fun conversationStaysBlockedWhenBlockingClientFails() {
        fixture.conversation!!.blocked = true
        fixture.blockingAnswer = { Single.error(IllegalStateException("blocking app broke")) }
        check(Result.success(),
            lookUp + checkFilters + updateConversation + "messages.markRead([42])" + closeRealms)
    }

    @Test
    fun announcesWhenFiltersFail() {
        fixture.filterError = IllegalStateException("filters broke")
        check(Result.success(), lookUp + checkFilters + updateConversation + announce + closeRealms)
    }

}
