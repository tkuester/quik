/*
 * Copyright (C) 2025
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
package dev.octoshrimpy.quik.worker

import dev.octoshrimpy.quik.blocking.BlockingClient
import dev.octoshrimpy.quik.interactor.UpdateBadge
import dev.octoshrimpy.quik.manager.NotificationManager
import dev.octoshrimpy.quik.manager.ShortcutManager
import dev.octoshrimpy.quik.model.Conversation
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.repository.ContactRepository
import dev.octoshrimpy.quik.repository.ConversationRepository
import dev.octoshrimpy.quik.repository.MessageContentFilterRepository
import dev.octoshrimpy.quik.repository.MessageRepository
import dev.octoshrimpy.quik.util.Preferences
import io.reactivex.Single
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Decides what happens to a message that was just received and stored: whether it's deleted,
 * hidden, or shown to the user. The same for SMS and MMS
 */
class ReceivedMessageHandler @Inject constructor(
    private val blockingClient: BlockingClient,
    private val contactRepo: ContactRepository,
    private val conversationRepo: ConversationRepository,
    private val filterRepo: MessageContentFilterRepository,
    private val messageRepo: MessageRepository,
    private val notificationManager: NotificationManager,
    private val prefs: Preferences,
    private val shortcutManager: ShortcutManager,
    private val updateBadge: UpdateBadge
) {

    private companion object {
        // the lookup may be done by another app, which may not answer
        const val LOOKUP_TIMEOUT_SECONDS = 10L
    }

    enum class Outcome {
        /** The user was told about the message */
        ANNOUNCED,

        /** The message was kept, but the user wasn't told, because it's blocked */
        HIDDEN,

        /** The message was deleted, because it's blocked or matches a content filter */
        DELETED,

        /** The message's conversation couldn't be loaded */
        NO_CONVERSATION
    }

    fun handle(message: Message): Outcome =
        process(message).also { outcome -> Timber.v("received message: $outcome") }

    private fun process(message: Message): Outcome {
        val action = lookUpSender(message)
        Timber.v("block=$action")

        if (action is BlockingClient.Action.Block && prefs.drop.get()) {
            messageRepo.deleteMessages(listOf(message.id))
            return Outcome.DELETED
        }

        if (matchesFilter(message)) {
            messageRepo.deleteMessages(listOf(message.id))
            return Outcome.DELETED
        }

        conversationRepo.updateConversations(listOf(message.threadId))
        val conversation = conversationRepo.getOrCreateConversation(message.threadId)
            ?: return Outcome.NO_CONVERSATION

        if (isBlocked(conversation, action)) {
            messageRepo.markRead(listOf(conversation.id))
            return Outcome.HIDDEN
        }

        // someone who's blocked wrote in a group that isn't. their message is there to read, but
        // isn't worth an alert. it stays unread, as marking it read would do that to the whole group
        if (action is BlockingClient.Action.Block)
            return Outcome.HIDDEN

        announce(conversation)
        return Outcome.ANNOUNCED
    }

    // if we can't tell whether a message is unwanted, the user should hear about it. so when one of
    // these two fails, carry on as if it had nothing to say

    private fun lookUpSender(message: Message): BlockingClient.Action =
        Single.defer { blockingClient.shouldBlock(message.address) }
            .timeout(LOOKUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .doOnError { error -> Timber.e(error, "couldn't look up whether sender is blocked") }
            .onErrorReturnItem(BlockingClient.Action.DoNothing)
            .blockingGet()

    private fun matchesFilter(message: Message): Boolean =
        try {
            filterRepo.isBlocked(message.getText(), message.address, contactRepo)
        } catch (e: Exception) {
            Timber.e(e, "couldn't check content filters")
            false
        }

    /**
     * Whether the conversation is blocked, after bringing it in line with whether its sender is.
     *
     * A group is only blocked or unblocked by the user, never because of who wrote in it
     */
    private fun isBlocked(conversation: Conversation, action: BlockingClient.Action): Boolean {
        val isGroup = conversation.recipients.size > 1
        if (isGroup)
            return conversation.blocked

        return when (action) {
            is BlockingClient.Action.Block -> {
                conversationRepo.markBlocked(
                    listOf(conversation.id),
                    prefs.blockingManager.get(),
                    action.reason
                )
                true
            }

            is BlockingClient.Action.Unblock -> {
                if (conversation.blocked)
                    conversationRepo.markUnblocked(conversation.id)
                false
            }

            is BlockingClient.Action.DoNothing -> conversation.blocked
        }
    }

    private fun announce(conversation: Conversation) {
        if (conversation.archived)
            conversationRepo.markUnarchived(listOf(conversation.id))

        notificationManager.update(conversation.id)

        shortcutManager.updateShortcuts()
        shortcutManager.getOrCreateShortcut(conversation.id)

        // the badge and widget
        updateBadge.execute(Unit)
    }

}
