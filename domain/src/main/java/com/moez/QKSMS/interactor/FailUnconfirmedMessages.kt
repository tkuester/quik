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

import dev.octoshrimpy.quik.manager.NotificationManager
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.repository.MessageRepository
import io.reactivex.Flowable
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Marks messages failed that have been "sending" for so long that Android will never report a
 * result for them, eg. because the app was stopped in the middle of sending. Without this they'd
 * show "Sending..." forever.
 *
 * Android keeps the sent callback even if the app is stopped, so a message can still get its
 * result after the app restarts. Only messages whose last attempt is older than [TIMEOUT] are
 * failed, which leaves plenty of time for slow MMS
 */
class FailUnconfirmedMessages @Inject constructor(
    private val messageRepo: MessageRepository,
    private val notificationManager: NotificationManager
) : Interactor<Unit>() {

    companion object {
        val TIMEOUT = TimeUnit.MINUTES.toMillis(10)
    }

    override fun buildObservable(params: Unit): Flowable<*> = Flowable.just(params)
        .map { messageRepo.getUnconfirmedSendingMessageIds(System.currentTimeMillis() - TIMEOUT) }
        .doOnNext { messageIds ->
            messageIds.forEach { messageId ->
                Timber.w("message id $messageId was never confirmed sent, marking it failed")
                if (messageRepo.markFailed(messageId, Message.ERROR_NO_CONFIRMATION)) {
                    notificationManager.notifyFailed(messageId)
                }
            }
        }
}
