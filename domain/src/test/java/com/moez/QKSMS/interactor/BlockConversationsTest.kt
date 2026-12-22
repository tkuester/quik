package dev.octoshrimpy.quik.interactor

import com.f2prateek.rx.preferences2.Preference
import dev.octoshrimpy.quik.blocking.BlockingClient
import dev.octoshrimpy.quik.blocking.BlockingClient.Capability
import dev.octoshrimpy.quik.manager.NotificationManager
import dev.octoshrimpy.quik.manager.ShortcutManager
import dev.octoshrimpy.quik.manager.WidgetManager
import dev.octoshrimpy.quik.model.Conversation
import dev.octoshrimpy.quik.model.Recipient
import dev.octoshrimpy.quik.repository.ConversationRepository
import dev.octoshrimpy.quik.repository.MessageRepository
import dev.octoshrimpy.quik.util.Preferences
import io.reactivex.Completable
import io.realm.RealmList
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class BlockConversationsTest {

    private companion object {
        const val PERSON = 1L
        const val GROUP = 2L
        const val ALICE = "+14155550001"
        const val BOB = "+14155550002"
    }

    private var capability = Capability.BLOCK_WITHOUT_PERMISSION
    private var clientResult = Completable.complete()
    private val calls = mutableListOf<String>()

    private val client = mock(BlockingClient::class.java) { call ->
        if (call.method.name == "getClientCapability") capability
        else {
            calls += "client.${call.method.name}(${call.arguments[0]})"
            clientResult
        }
    }
    private val conversationRepo = mock(ConversationRepository::class.java) { call ->
        when (call.method.name) {
            "getConversation" -> when (call.arguments[0]) {
                PERSON -> conversationWith(ALICE)
                GROUP -> conversationWith(ALICE, BOB)
                else -> null
            }
            else -> {
                calls += "conversations.${call.method.name}(${call.arguments[0]})"
                null
            }
        }
    }
    private val prefs = mock(Preferences::class.java)
    private val updateBadge =
        UpdateBadge(mock(ShortcutManager::class.java), mock(WidgetManager::class.java))
    private val markRead = MarkRead(
        mock(MessageRepository::class.java), mock(NotificationManager::class.java), updateBadge)

    private val blockConversations = BlockConversations(client, conversationRepo,
        MarkBlocked(conversationRepo, markRead), MarkUnblocked(conversationRepo), prefs)

    @Before
    fun setUp() {
        @Suppress("UNCHECKED_CAST")
        val blockingManager = mock(Preference::class.java) as Preference<Int>
        `when`(blockingManager.get()).thenReturn(0)
        `when`(prefs.blockingManager).thenReturn(blockingManager)
    }

    private fun conversationWith(vararg addresses: String) = Conversation(
        recipients = RealmList(*addresses.map { Recipient(address = it) }.toTypedArray()))

    private fun run(vararg threadIds: Long, block: Boolean) = blockConversations
        .buildObservable(BlockConversations.Params(threadIds.toList(), block))
        .test()

    @Test
    fun blockingAPersonBlocksTheirNumber() {
        run(PERSON, block = true).assertComplete()
        assertEquals(listOf("client.block([$ALICE])", "conversations.markBlocked([1])"), calls)
    }

    @Test
    fun unblockingAPersonUnblocksTheirNumber() {
        run(PERSON, block = false).assertComplete()
        assertEquals(listOf("client.unblock([$ALICE])", "conversations.markUnblocked(1)"), calls)
    }

    @Test
    fun blockingAGroupDoesNotBlockItsMembers() {
        run(GROUP, block = true).assertComplete()
        assertEquals(listOf("conversations.markBlocked([2])"), calls)
    }

    @Test
    fun unblockingAGroupDoesNotUnblockItsMembers() {
        run(GROUP, block = false).assertComplete()
        assertEquals(listOf("conversations.markUnblocked(2)"), calls)
    }

    @Test
    fun blockingBothOnlyBlocksTheNumberOfThePerson() {
        run(PERSON, GROUP, block = true).assertComplete()
        assertEquals(listOf("client.block([$ALICE])", "conversations.markBlocked([1, 2])"), calls)
    }

    @Test
    fun blockingAppThatAsksTheUserGetsEveryNumber() {
        capability = Capability.BLOCK_WITH_PERMISSION
        run(GROUP, block = true).assertComplete()
        assertEquals(listOf("client.block([$ALICE, $BOB])", "conversations.markBlocked([2])"), calls)
    }

    @Test
    fun conversationIsNotMarkedWhenBlockingTheNumberFails() {
        val error = IllegalStateException("blocking app is gone")
        clientResult = Completable.error(error)
        run(PERSON, block = true).assertError(error)
        assertEquals(listOf("client.block([$ALICE])"), calls)
    }

}
