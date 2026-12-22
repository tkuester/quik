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

import dev.octoshrimpy.quik.blocking.BlockingClient
import dev.octoshrimpy.quik.repository.ConversationRepository
import dev.octoshrimpy.quik.util.Preferences
import io.reactivex.Completable
import io.reactivex.Flowable
import javax.inject.Inject

/**
 * Blocks or unblocks conversations, and the numbers that go with them
 */
class BlockConversations @Inject constructor(
    private val blockingClient: BlockingClient,
    private val conversationRepo: ConversationRepository,
    private val markBlocked: MarkBlocked,
    private val markUnblocked: MarkUnblocked,
    private val prefs: Preferences
) : Interactor<BlockConversations.Params>() {

    data class Params(val threadIds: List<Long>, val block: Boolean)

    /**
     * The numbers to block or unblock along with these conversations.
     *
     * Blocking a group is about the group, not about its members, who'd be blocked everywhere else
     * too without the user knowing. A blocking app that asks the user first gets every number, as
     * they can see what they're agreeing to
     */
    fun getNumbers(threadIds: List<Long>): List<String> {
        val includeGroups = blockingClient.getClientCapability() !=
                BlockingClient.Capability.BLOCK_WITHOUT_PERMISSION

        return threadIds
            .mapNotNull(conversationRepo::getConversation)
            .filter { conversation -> includeGroups || conversation.recipients.size == 1 }
            .flatMap { conversation -> conversation.recipients.map { it.address } }
            .distinct()
    }

    override fun buildObservable(params: Params): Flowable<*> {
        val (threadIds, block) = params

        val updateNumbers = Completable.defer {
            val numbers = getNumbers(threadIds)
            when {
                numbers.isEmpty() -> Completable.complete()
                block -> blockingClient.block(numbers)
                else -> blockingClient.unblock(numbers)
            }
        }

        // only once the numbers are, so a failure doesn't look like it worked
        val markConversations = when (block) {
            true -> markBlocked.buildObservable(
                MarkBlocked.Params(threadIds, prefs.blockingManager.get(), null)
            )
            false -> markUnblocked.buildObservable(threadIds)
        }

        return updateNumbers.andThen(markConversations)
    }

}
