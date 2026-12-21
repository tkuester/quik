/*
 * Copyright (C) 2026
 *
 * This file is part of QUIK.
 *
 * QUIK is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QUIK is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QUIK.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.interactor

import dev.octoshrimpy.quik.manager.ShortcutManager
import dev.octoshrimpy.quik.manager.WidgetManager
import dev.octoshrimpy.quik.model.Conversation
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.model.Recipient
import dev.octoshrimpy.quik.repository.ConversationRepository
import dev.octoshrimpy.quik.repository.MessageRepository
import io.reactivex.android.plugins.RxAndroidPlugins
import io.reactivex.schedulers.Schedulers
import io.realm.RealmList
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class SendNewMessageTest {

    private val conversationRepo = mock(ConversationRepository::class.java)
    private val messageRepo = mock(MessageRepository::class.java)
    private val shortcutManager = mock(ShortcutManager::class.java)
    private val updateBadge = UpdateBadge(shortcutManager, mock(WidgetManager::class.java))

    private val sendNewMessage = SendNewMessage(conversationRepo, messageRepo, updateBadge, shortcutManager)

    @Before
    fun setUp() {
        RxAndroidPlugins.setInitMainThreadSchedulerHandler { Schedulers.trampoline() }
        RxAndroidPlugins.setMainThreadSchedulerHandler { Schedulers.trampoline() }
        `when`(messageRepo.sendNewMessages(anyInt(), anyCollection(), anyString(), anyCollection(),
            anyBoolean(), anyInt())).thenReturn(listOf(Message().apply { threadId = 42 }))
    }

    @After
    fun tearDown() {
        RxAndroidPlugins.reset()
    }

    @Test
    fun sendsToGivenAddressesEvenIfMatchedConversationHasDifferentNumber() {
        // the loose conversation lookup matched "+1 415 555 1234" to a conversation with
        // "5551234", which is a different number
        val given = listOf("+14155551234")
        `when`(conversationRepo.getOrCreateConversation(given)).thenReturn(conversationWith("5551234"))

        send(threadId = 0, addresses = given)

        verify(messageRepo).sendNewMessages(anyInt(), eqValue(given), anyString(), anyCollection(),
            anyBoolean(), anyInt())
    }

    @Test
    fun sendsToConversationRecipientsWhenOnlyThreadIdIsGiven() {
        `when`(conversationRepo.getOrCreateConversation(42L)).thenReturn(conversationWith("+14155551234"))

        send(threadId = 42, addresses = listOf())

        verify(messageRepo).sendNewMessages(anyInt(), eqValue(listOf("+14155551234")), anyString(),
            anyCollection(), anyBoolean(), anyInt())
    }

    @Test
    fun failsIfNoConversationCouldBeCreated() {
        // eg. the system refused to create a thread. nothing is saved, so the caller must know
        buildSend(threadId = 0, addresses = listOf("+14155551234"))
            .test()
            .assertError(SendNewMessage.MessageNotSavedException::class.java)
    }

    @Test
    fun failsIfTheMessageCouldNotBeSaved() {
        val given = listOf("+14155551234")
        `when`(conversationRepo.getOrCreateConversation(given)).thenReturn(conversationWith("+14155551234"))
        `when`(messageRepo.sendNewMessages(anyInt(), anyCollection(), anyString(), anyCollection(),
            anyBoolean(), anyInt())).thenReturn(listOf())

        buildSend(threadId = 0, addresses = given)
            .test()
            .assertError(SendNewMessage.MessageNotSavedException::class.java)
    }

    private fun send(threadId: Long, addresses: List<String>) {
        buildSend(threadId, addresses).test().assertNoErrors()
    }

    private fun buildSend(threadId: Long, addresses: List<String>) = sendNewMessage.buildObservable(
        SendNewMessage.Params(subId = -1, threadId = threadId, addresses = addresses,
            body = "hello", sendAsGroup = false)
    )

    // mockito's eq() returns null, which kotlin rejects for non-null parameters
    private fun <T> eqValue(value: T): T {
        eq(value)
        return value
    }

    private fun conversationWith(vararg addresses: String) = Conversation(
        id = 1,
        recipients = RealmList(*addresses.map { Recipient(address = it) }.toTypedArray())
    )
}
