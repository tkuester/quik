/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.interactor

import dev.octoshrimpy.quik.repository.ConversationRepository
import dev.octoshrimpy.quik.repository.MessageRepository
import io.reactivex.Flowable
import timber.log.Timber
import javax.inject.Inject

class ActionDelayedMessage @Inject constructor(
    private val conversationRepo: ConversationRepository,
    private val messageRepo: MessageRepository
) : Interactor<ActionDelayedMessage.Params>() {

    enum class Action {
        Send,
        Cancel
    }

    /**
     * @param messageIds the delayed messages to send or cancel together, eg. a batch from
     * [MessageRepository.getUnmanagedDelayedBatch]
     */
    data class Params(val messageIds: List<Long>, val action: Action)

    override fun buildObservable(params: Params): Flowable<*> =
        Flowable.just(params).doOnNext {
            // cancel the timers before doing anything else
            params.messageIds.forEach(messageRepo::cancelDelayedSmsAlarm)

            val messages = params.messageIds.mapNotNull { messageId ->
                messageRepo.getUnmanagedMessage(messageId).also { message ->
                    if (message == null) Timber.e("couldn't find message id $messageId")
                }
            }

            val updateConversations = when (params.action) {
                Action.Cancel -> {
                    messageRepo.deleteMessages(messages.map { it.id })
                    messages.map { it.threadId }
                }

                // in order, so they're sent in the order they were written
                Action.Send -> messages.flatMap { message ->
                    messageRepo.markAsSendingNow(message.id)
                    messageRepo.sendMessage(message).map { it.threadId }
                }
            }

            conversationRepo.updateConversations(updateConversations.distinct())
        }

}
