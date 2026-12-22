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
package dev.octoshrimpy.quik.repository

import com.moez.QKSMS.manager.QkTransaction
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Telephony
import android.provider.Telephony.Mms
import android.provider.Telephony.Sms
import android.telephony.SmsManager
import android.webkit.MimeTypeMap
import androidx.core.content.contentValuesOf
import com.google.android.mms.ContentType
import com.klinker.android.send_message.SmsManagerFactory
import dev.octoshrimpy.quik.common.util.extensions.now
import dev.octoshrimpy.quik.compat.TelephonyCompat
import dev.octoshrimpy.quik.extensions.anyOf
import dev.octoshrimpy.quik.extensions.insertOrUpdate
import dev.octoshrimpy.quik.extensions.isImage
import dev.octoshrimpy.quik.extensions.isVideo
import dev.octoshrimpy.quik.extensions.map
import dev.octoshrimpy.quik.manager.ActiveConversationManager
import dev.octoshrimpy.quik.manager.KeyManager
import dev.octoshrimpy.quik.mapper.CursorToMessage
import dev.octoshrimpy.quik.mapper.CursorToPart
import dev.octoshrimpy.quik.model.Attachment
import dev.octoshrimpy.quik.model.Conversation
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.model.Message.Companion.TYPE_MMS
import dev.octoshrimpy.quik.model.Message.Companion.TYPE_SMS
import dev.octoshrimpy.quik.model.MmsPart
import dev.octoshrimpy.quik.receiver.MessageDeliveredReceiver
import dev.octoshrimpy.quik.receiver.MessageSentReceiver
import dev.octoshrimpy.quik.receiver.SendDelayedMessageReceiver
import dev.octoshrimpy.quik.receiver.SendDelayedMessageReceiver.Companion.MESSAGE_ID_EXTRA
import dev.octoshrimpy.quik.util.ImageUtils
import kotlin.math.max
import dev.octoshrimpy.quik.util.ImageCompression
import dev.octoshrimpy.quik.util.PhoneNumberUtils
import dev.octoshrimpy.quik.util.Preferences
import dev.octoshrimpy.quik.util.sha256
import dev.octoshrimpy.quik.util.tryOrNull
import io.reactivex.Flowable
import io.reactivex.subjects.BehaviorSubject
import io.reactivex.subjects.Subject
import io.realm.Case
import io.realm.Realm
import io.realm.RealmList
import io.realm.RealmResults
import io.realm.Sort
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
open class MessageRepositoryImpl @Inject constructor(
    private val activeConversationManager: ActiveConversationManager,
    private val context: Context,
    private val messageIds: KeyManager,
    private val phoneNumberUtils: PhoneNumberUtils,
    private val prefs: Preferences,
    private val syncRepository: SyncRepository,
    private val reactions: EmojiReactionRepository,
    private val cursorToMessage: CursorToMessage,
    private val cursorToPart: CursorToPart,
) : MessageRepository {

    override val deduplicationProgress: Subject<MessageRepository.DeduplicationProgress> =
        BehaviorSubject.createDefault(MessageRepository.DeduplicationProgress.Idle)

    companion object {
        const val TELEPHONY_UPDATE_CHUNK_SIZE = 200

        // android's own default when a carrier sets no mms size
        private const val DEFAULT_MMS_SIZE = 300 * 1024

        // longest image side, in pixels. at least MIN_IMAGE_SIDE whatever the carrier says
        private const val MIN_IMAGE_SIDE = 1024
        private const val MAX_IMAGE_SIDE = 1600
        private const val MAX_IMAGE_SIDE_LARGE = 2048
        private const val MAX_IMAGE_SIDE_NO_LIMIT = 4096

        // what a picture needs to look good, to pack pictures into as few messages as possible
        private const val GOOD_IMAGE_SIDE = 1024
        private const val GOOD_IMAGE_QUALITY = 75
    }

    private fun getMessagesBase(threadId: Long, query: String) =
        Realm.getDefaultInstance()
            .where(Message::class.java)
            .equalTo("threadId", threadId)
            .equalTo("isEmojiReaction", false)
            .let {
                when (query.isEmpty()) {
                    true -> it
                    false -> it
                        .beginGroup()
                        .contains("body", query, Case.INSENSITIVE)
                        .or()
                        .contains("parts.text", query, Case.INSENSITIVE)
                        .endGroup()
                }
            }
            .sort("date")

    override fun getMessages(threadId: Long, query: String): RealmResults<Message> =
        getMessagesBase(threadId, query).findAllAsync()

    override fun getMessagesSync(threadId: Long, query: String): RealmResults<Message> =
        getMessagesBase(threadId, query).findAll()

    override fun getMessage(messageId: Long) =
        Realm.getDefaultInstance()
            .also { it.refresh() }
            .where(Message::class.java)
            .equalTo("id", messageId)
            .findFirst()

    override fun getUnmanagedMessage(messageId: Long) =
        Realm.getDefaultInstance().use { realm ->
            getMessage(messageId)?.let(realm::copyFromRealm)
        }

    override fun getUnmanagedDelayedBatch(messageId: Long): List<Message> =
        Realm.getDefaultInstance().use { realm ->
            realm.refresh()

            val message = realm.where(Message::class.java)
                .equalTo("id", messageId)
                .findFirst()
                ?: return@use listOf()

            val batch = when (message.batchId) {
                0L -> listOf(message)
                else -> realm.where(Message::class.java)
                    .equalTo("batchId", message.batchId)
                    .sort("id")
                    .findAll()
                    // the others only while they wait. one that failed, or whose time came and is
                    // already being sent, is left as it is
                    .filter { it.id == messageId || (it.isSending() && (it.date > now())) }
            }

            realm.copyFromRealm(batch)
        }

    override fun getMessages(messageIds: Collection<Long>): RealmResults<Message> =
        Realm.getDefaultInstance()
            .also { it.refresh() }
            .where(Message::class.java)
            .anyOf("id", messageIds.toLongArray())
            .findAll()

    override fun getMessageForPart(id: Long) =
        Realm.getDefaultInstance()
            .where(Message::class.java)
            .equalTo("parts.id", id)
            .findFirst()

    override fun getLastIncomingMessage(threadId: Long): RealmResults<Message> =
        Realm.getDefaultInstance()
            .where(Message::class.java)
            .equalTo("threadId", threadId)
            .beginGroup()
            .beginGroup()
            .equalTo("type", TYPE_SMS)
            .`in`("boxId", arrayOf(Sms.MESSAGE_TYPE_INBOX, Sms.MESSAGE_TYPE_ALL))
            .endGroup()
            .or()
            .beginGroup()
            .equalTo("type", TYPE_MMS)
            .`in`("boxId", arrayOf(Mms.MESSAGE_BOX_INBOX, Mms.MESSAGE_BOX_ALL))
            .endGroup()
            .endGroup()
            .sort("date", Sort.DESCENDING)
            .findAll()

    override fun getUnreadCount() =
        Realm.getDefaultInstance().use { realm ->
            realm.refresh()
            realm.where(Conversation::class.java)
                .equalTo("archived", false)
                .equalTo("blocked", false)
                .equalTo("lastMessage.read", false)
                .count()
        }

    override fun getPart(id: Long) =
        Realm.getDefaultInstance()
            .where(MmsPart::class.java)
            .equalTo("id", id)
            .findFirst()

    override fun getPartsForConversation(threadId: Long): RealmResults<MmsPart> =
        Realm.getDefaultInstance()
            .where(MmsPart::class.java)
            .equalTo("messages.threadId", threadId)
            .beginGroup()
            .contains("type", "image/")
            .or()
            .contains("type", "video/")
            .endGroup()
            .sort("id", Sort.DESCENDING)
            .findAllAsync()

    override fun savePart(id: Long): Uri? {
        val part = getPart(id) ?: return null

        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(part.type)
            ?: return null
        // fileDateAndTime is divided by 1000 in order to remove the extra 0's after date and time
        // This way the file name isn't so long.
        val fileDateAndTime = (part.messages?.first()?.date)?.div(1000)
        val fileName = "QUIK_${part.type.split("/").last()}_$fileDateAndTime.$extension"

        val values = contentValuesOf(
            MediaStore.MediaColumns.DISPLAY_NAME to fileName,
            MediaStore.MediaColumns.MIME_TYPE to part.type,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.MediaColumns.IS_PENDING, 1)
            values.put(
                MediaStore.MediaColumns.RELATIVE_PATH, when {
                    part.isImage() -> "${Environment.DIRECTORY_PICTURES}/QUIK"
                    part.isVideo() -> "${Environment.DIRECTORY_MOVIES}/QUIK"
                    else -> "${Environment.DIRECTORY_DOWNLOADS}/QUIK"
                }
            )
        }

        val contentUri = when {
            part.isImage() -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            part.isVideo() -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                MediaStore.Downloads.EXTERNAL_CONTENT_URI

            else -> MediaStore.Files.getContentUri("external")
        }

        val uri = context.contentResolver.insert(contentUri, values)
        Timber.v("Saving $fileName (${part.type}) to $uri")

        uri?.let {
            context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                context.contentResolver.openInputStream(part.getUri())?.use { inputStream ->
                    inputStream.copyTo(outputStream, 1024)
                }
            }
            Timber.v("Saved $fileName (${part.type}) to $uri")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.update(
                    uri,
                    contentValuesOf(MediaStore.MediaColumns.IS_PENDING to 0),
                    null,
                    null
                )
                Timber.v("Marked $uri as not pending")
            }
        }

        return uri
    }

    override fun getUnreadUnseenMessages(threadId: Long): RealmResults<Message> =
        Realm.getDefaultInstance()
            .also { it.refresh() }
            .where(Message::class.java)
            .equalTo("seen", false)
            .equalTo("read", false)
            .equalTo("threadId", threadId)
            .sort("date")
            .findAll()

    override fun getUnreadMessages(threadId: Long): RealmResults<Message> =
        Realm.getDefaultInstance()
            .where(Message::class.java)
            .equalTo("read", false)
            .equalTo("threadId", threadId)
            .sort("date")
            .findAll()

    // marks all messages in threads as read and/or seen in the native provider
    private fun telephonyMarkSeenRead(
        seen: Boolean?,
        read: Boolean?,
        threadIds: Collection<Long>,
    ): Int {
        if (((seen == null) && (read == null)) || threadIds.isEmpty())
            return -1

        var countUpdated = 0

        // 'read' can be modified at the conversation level which updates all messages
        read?.let {
            tryOrNull(true) {
                // chunked so where clause doesn't get too long if there are many threads
                threadIds.forEach {
                    countUpdated += context.contentResolver.update(
                        ContentUris.withAppendedId(
                            Telephony.MmsSms.CONTENT_CONVERSATIONS_URI,
                            it
                        ),
                        contentValuesOf(Sms.READ to read),
                        "${Sms.READ} = ${if (read) 0 else 1}",
                        null
                    )
                }
            }
        }

        seen?.let {
            // 'seen' has to be modified at the messages level
            threadIds.chunked(TELEPHONY_UPDATE_CHUNK_SIZE).forEach {
                // chunked for smaller where clause size
                val values = contentValuesOf(Sms.SEEN to seen)
                val whereClause = "${Sms.SEEN} = ${if (seen) 0 else 1} " +
                        "and ${Sms.THREAD_ID} in (${it.joinToString(",")})"

                // sms messages
                tryOrNull(true) {
                    countUpdated += context.contentResolver.update(
                        Sms.CONTENT_URI, values, whereClause, null
                    )
                }

                // mms messages
                tryOrNull(true) {
                    countUpdated += context.contentResolver.update(
                        Mms.CONTENT_URI, values, whereClause, null
                    )
                }
            }
        }

        return countUpdated  // a mix of convo and message updates, so not overly useful. meh
    }

    override fun markAllSeen() =
        mutableSetOf<Long>().let { threadIds ->
            Realm.getDefaultInstance().use { realm ->
                realm.where(Message::class.java)
                    .equalTo("seen", false)
                    .findAll()
                    .takeIf { it.isNotEmpty() }
                    ?.let { messages ->
                        realm.executeTransaction {
                            messages.forEach {
                                it.seen = true
                                threadIds += it.threadId
                            }
                        }
                    }
            }.run {
                telephonyMarkSeenRead(true, null, threadIds)
            }
        }

    override fun markSeen(threadIds: Collection<Long>) =
        Realm.getDefaultInstance().use { realm ->
            realm.where(Message::class.java)
                .anyOf("threadId", threadIds.toLongArray())
                .equalTo("seen", false)
                .findAll()
                .let { messages ->
                    realm.executeTransaction {
                        messages.forEach { it.seen = true }
                    }
                }
        }.run {
            telephonyMarkSeenRead(true, null, threadIds)
        }

    override fun markRead(threadIds: Collection<Long>) =
        threadIds.takeIf { it.isNotEmpty() }
            ?.let {
                Realm.getDefaultInstance()?.use { realm ->
                    realm.where(Message::class.java)
                        .anyOf("threadId", threadIds.toLongArray())
                        .beginGroup()
                        .equalTo("read", false)
                        .or()
                        .equalTo("seen", false)
                        .endGroup()
                        .findAll()
                        .let { messages ->
                            realm.executeTransaction {
                                messages.forEach { it.seen = true; it.read = true }
                            }
                        }
                }.run {
                    telephonyMarkSeenRead(seen = true, read = true, threadIds = threadIds)
                }
            }
            ?: 0

    override fun markUnread(threadIds: Collection<Long>) =
        threadIds.takeIf { it.isNotEmpty() }
            ?.let {
                Realm.getDefaultInstance()?.use { realm ->
                    val conversations = realm.where(Conversation::class.java)
                        .anyOf("id", threadIds.toLongArray())
                        .equalTo("lastMessage.read", true)
                        .findAll()

                    realm.executeTransaction {
                        conversations.forEach { it.lastMessage?.read = false }
                    }
                }.run {
                    telephonyMarkSeenRead(null, false, threadIds)
                }
            }
            ?: 0

    private fun syncProviderMessage(uri: Uri, sendAsGroup: Boolean): Message? {
        // if uri doesn't have valid type
        val type = when {
            uri.toString().contains(TYPE_MMS) -> TYPE_MMS
            uri.toString().contains(TYPE_SMS) -> TYPE_SMS
            else -> return null
        }

        // if uri doesn't have a valid id, fail
        val contentId = tryOrNull(false) { ContentUris.parseId(uri) } ?: return null

        val stableUri = when (type) {
            TYPE_MMS -> ContentUris.withAppendedId(Mms.CONTENT_URI, contentId)
            else -> ContentUris.withAppendedId(Sms.CONTENT_URI, contentId)
        }

        return context.contentResolver.query(
            stableUri, null, null, null, null
        )?.use { cursor ->
            // if there are no rows, return null. else, move to the first row
            if (!cursor.moveToFirst())
                return null

            cursorToMessage.map(Pair(cursor, CursorToMessage.MessageColumns(cursor))).apply {
                this.sendAsGroup = sendAsGroup

                if (isMms()) {
                    parts = RealmList<MmsPart>().apply {
                        addAll(
                            cursorToPart.getPartsCursor(contentId)
                                ?.map { cursorToPart.map(it) }
                                .orEmpty()
                        )
                    }
                }

                insertOrUpdate()
            }
        }
    }

    /**
     * How big an mms and its images may be
     *
     * @param maxBytes the size limit for the whole mms, null for none
     * @param maxSide the longest side for images, in pixels
     * @param qualities the jpeg qualities to try, best first
     */
    private data class MmsLimits(val maxBytes: Int?, val maxSide: Int, val qualities: List<Int>)

    private fun getMmsLimits(subId: Int): MmsLimits {
        val mmsSize = prefs.mmsSize.get()
        return when {
            // automatic: the carrier's limits, which android's own mms service also enforces
            mmsSize == -1 -> {
                val config = tryOrNull(false) {
                    subId.takeIf { it != -1 }
                        ?.let(SmsManagerFactory::createSmsManager)
                        ?.carrierConfigValues
                        ?: SmsManager.getDefault().carrierConfigValues
                }

                // an empty bundle if the carrier's values can't be found, so guard against 0
                val maxBytes = config?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE)
                    ?.takeIf { it > 0 }
                    ?: DEFAULT_MMS_SIZE

                // the carrier's image size is only a hint, and often left at a tiny default
                // (640x480). bytes are what's enforced. signal did the same
                val carrierSide = max(
                    config?.getInt(SmsManager.MMS_CONFIG_MAX_IMAGE_WIDTH) ?: 0,
                    config?.getInt(SmsManager.MMS_CONFIG_MAX_IMAGE_HEIGHT) ?: 0
                )

                MmsLimits(
                    maxBytes,
                    carrierSide.coerceIn(MIN_IMAGE_SIDE, maxImageSide(maxBytes)),
                    ImageCompression.JPEG_QUALITIES
                )
            }

            // no compression: no size limit, but still re-encoded so images can't use up all
            // the memory (a 12MP photo is ~48MB decoded)
            mmsSize == 0 -> MmsLimits(null, MAX_IMAGE_SIDE_NO_LIMIT, listOf(95))

            else -> (mmsSize * 1024).let { maxBytes ->
                MmsLimits(maxBytes, maxImageSide(maxBytes), ImageCompression.JPEG_QUALITIES)
            }
        }
    }

    // more pixels only help if there are bytes for them
    private fun maxImageSide(maxBytes: Int) =
        if (maxBytes >= 1000 * 1024) MAX_IMAGE_SIDE_LARGE else MAX_IMAGE_SIDE

    private fun compressImage(attachment: Attachment, maxBytes: Int, limits: MmsLimits): ByteArray? =
        when (attachment.getType(context) == "image/gif") {
            // gifs keep their animation and are only made smaller. there's no quality to lower
            true -> {
                var side = limits.maxSide
                ImageCompression.fit(
                    maxBytes = maxBytes,
                    startSide = limits.maxSide,
                    minSide = ImageCompression.MIN_SIDE,
                    qualities = listOf(90),
                    resize = { side = it },
                    encode = { ImageUtils.getScaledGif(context, attachment.uri, side, side) },
                    sizeOf = { it.size }
                )
            }
            false -> ImageUtils.getCompressedJpeg(
                context, attachment.uri, maxBytes, limits.maxSide, limits.qualities
            )
        }

    // what's left of an mms for attachments. some room is left for the rest, like headers
    private fun attachmentBudget(limits: MmsLimits, body: String): Int =
        limits.maxBytes
            ?.let { maxBytes -> (maxBytes * 0.9).toInt() - body.toByteArray().size }
            ?: Int.MAX_VALUE

    /**
     * Splits [attachments] into the groups to send as separate messages, as the user chose. The
     * order is kept. A single group if they aren't split
     */
    private fun groupAttachments(
        attachments: List<Attachment>, body: String, limits: MmsLimits
    ): List<List<Attachment>> {
        if (attachments.size <= 1) return listOf(attachments)

        return when (prefs.mmsSplit.get()) {
            Preferences.MMS_SPLIT_EACH -> attachments.map { listOf(it) }

            // with no size limit, everything fits in one message
            Preferences.MMS_SPLIT_PACK -> when (limits.maxBytes) {
                null -> listOf(attachments)
                else -> ImageCompression.pack(
                    items = attachments,
                    firstBudget = attachmentBudget(limits, body),
                    budget = attachmentBudget(limits, "")
                ) { attachment -> estimateSize(attachment, limits) }
            }

            else -> listOf(attachments)
        }
    }

    /**
     * About how many bytes [attachment] needs to look good: an image as a decent jpeg, a gif at
     * the largest size we send, anything else as it is. null if it can't be read
     */
    private fun estimateSize(attachment: Attachment, limits: MmsLimits): Long? = try {
        when {
            attachment.getType(context) == "image/gif" -> ImageUtils.getScaledGif(
                context, attachment.uri, limits.maxSide, limits.maxSide
            ).size.toLong()

            attachment.isImage(context) -> ImageUtils.getCompressedJpeg(
                context, attachment.uri, Int.MAX_VALUE,
                minOf(GOOD_IMAGE_SIDE, limits.maxSide), listOf(GOOD_IMAGE_QUALITY)
            )?.size?.toLong()

            // the provider's size if it has one. else the bytes, which are kept for sending
            else -> attachment.getSize(context).takeIf { it > 0 }
                ?: attachment.getResourceBytes(context).size.toLong().takeIf { it > 0 }
        }
    } catch (e: Exception) {
        Timber.w(e, "Couldn't estimate the size of ${attachment.uri}")
        null
    }

    /**
     * Builds the parts for [attachments] and saves them with [body] as one message in the os
     * provider and realm. Returns the message, and the error to fail it with instead of sending
     * it (0 if none). null if it couldn't be saved
     */
    private fun createMessage(
        subId: Int, toAddresses: Collection<String>, body: String, signature: String,
        attachments: List<Attachment>, group: Boolean, lazyLimits: Lazy<MmsLimits>
    ): Pair<Message, Int>? {
        val parts = mutableListOf<com.google.android.mms.MMSPart>()

        // set if the images can't be made small enough for the size limit
        var attachmentsTooLarge = false

        // set if an attachment couldn't be read. the message is never sent without it
        var attachmentsUnreadable = false

        if (attachments.isNotEmpty()) {
            Timber.v("has attachments")
            val limits = lazyLimits.value

            val budget = attachmentBudget(limits, body)

            // attach those that can't be compressed (ie. everything but images)
            parts += attachments
                // filter in non-images only
                .filter { !it.isImage(context) }
                .mapNotNull {
                    // empty if the file couldn't be read, eg. because it was deleted
                    val bytes = it.getResourceBytes(context)

                    // release the attachment hold on the image bytes so the GC can reclaim
                    it.releaseResourceBytes()

                    if (bytes.isEmpty()) {
                        Timber.w("Couldn't read attachment ${it.uri}")
                        attachmentsUnreadable = true
                        return@mapNotNull null
                    }

                    com.google.android.mms.MMSPart().apply {
                        MimeType = it.getType(context)
                        Name = it.getName(context)
                        Data = bytes
                    }
                }

            val imageBudget = budget - parts.sumOf { it.Data.size }
            val images = attachments.filter { it.isImage(context) }

            when {
                attachmentsUnreadable -> Unit

                // eg. a video that's too big by itself. it can't be made smaller, and the
                // images can't help, so don't spend time on them
                imageBudget < 0 -> {
                    Timber.w("attachments that can't be compressed are over the size limit")
                    attachmentsTooLarge = true
                }

                images.isNotEmpty() -> {
                    val compressed = ImageCompression.share(
                        items = images,
                        budget = imageBudget,
                        weightOf = { ImageUtils.getPixelCount(context, it.uri) },
                        sizeOf = { bytes: ByteArray -> bytes.size }
                    ) { attachment, maxBytes ->
                        try {
                            compressImage(attachment, maxBytes, limits)
                                ?: run {
                                    Timber.w("Couldn't make ${attachment.uri} fit in ${maxBytes / 1024}Kb")
                                    attachmentsTooLarge = true
                                    null
                                }
                        } catch (e: Exception) {
                            // eg. the file was deleted, or isn't an image that can be decoded
                            Timber.w(e, "Couldn't read image attachment ${attachment.uri}")
                            attachmentsUnreadable = true
                            null
                        }
                    }

                    compressed?.forEachIndexed { index, bytes ->
                        val attachment = images[index]
                        parts += com.google.android.mms.MMSPart().apply {
                            MimeType =
                                if (attachment.getType(context) == "image/gif") ContentType.IMAGE_GIF
                                else ContentType.IMAGE_JPEG
                            Name = attachment.getName(context)
                            Data = bytes
                        }
                    }
                }
            }
        }

        Timber.v("create os provider message")

        // 3 stage sending process - stage 1, create records in os provider
        val messageUri = QkTransaction.createMessage(
            context, subId, body, signature,
            toAddresses.map(phoneNumberUtils::normalizeNumber).toTypedArray(),
            parts, group, prefs.longAsMms.get(), prefs.unicode.get()
        )

        if (messageUri == Uri.EMPTY) {
            Timber.v("create os provider message failed")
            return null
        }

        val message = syncProviderMessage(messageUri, group)
        if (message == null) {
            Timber.v("sync message failed for uri $messageUri")
            return null
        }

        Timber.v("created message id ${message.id} from uri $messageUri")

        val errorCode = when {
            // never send a message without an attachment the user added. keep it as a failed
            // message (without that attachment) so the user can see what happened, and their
            // text isn't lost
            attachmentsUnreadable -> Message.ERROR_ATTACHMENT_UNREADABLE

            // the carrier would reject a message over the size limit, so don't send it. keep it
            // as a failed message so the user can see what happened, and their text isn't lost
            attachmentsTooLarge -> Message.ERROR_ATTACHMENT_TOO_LARGE

            else -> 0
        }

        return Pair(message, errorCode)
    }

    override fun sendNewMessages(
        subId: Int, toAddresses: Collection<String>, body: String,
        attachments: Collection<Attachment>, sendAsGroup: Boolean, delayMs: Int
    ): Collection<Message> {
        Timber.v("sending message(s)")

        // only needed for attachments. reading the carrier's config isn't free
        val limits = lazy { getMmsLimits(subId) }

        val groups = when (attachments.isEmpty()) {
            true -> listOf(listOf())
            false -> groupAttachments(attachments.toList(), body, limits.value)
        }
        if (groups.size > 1)
            Timber.v("splitting ${attachments.size} attachments into ${groups.size} messages")

        val group = (sendAsGroup && (toAddresses.size > 1))

        // the text (and signature) goes with the first message. if that one couldn't be saved,
        // with the next, so it isn't lost
        var textSaved = false
        val created = groups.mapNotNull { attachmentGroup ->
            createMessage(
                subId, toAddresses,
                body = if (textSaved) "" else body,
                signature = if (textSaved) "" else prefs.signature.get(),
                attachments = attachmentGroup, group = group, lazyLimits = limits
            )?.also { textSaved = true }
        }

        // tag the messages of a split batch, so they're cancelled or sent together while delayed.
        // after they're synced from the provider, which recreates the realm object
        val batchId = created.firstOrNull()?.first?.id?.takeIf { groups.size > 1 } ?: 0
        if (batchId != 0L) {
            Realm.getDefaultInstance().use { realm ->
                realm.executeTransaction {
                    created.forEach { (message, _) ->
                        realm.copyToRealmOrUpdate(message.apply { this.batchId = batchId })
                    }
                }
            }
        }

        // a batch is due together, a millisecond apart so the alarms fire in order
        val sendTime = (now() + delayMs)

        return created.withIndex().flatMap { (index, created) ->
            val (message, errorCode) = created
            when {
                errorCode != 0 -> {
                    Timber.w("not sending message id ${message.id}, error $errorCode")
                    markFailed(message.id, errorCode)
                    listOf(message)
                }

                delayMs > 0 -> {  // if delaying
                    // set delay time on the db message
                    Realm.getDefaultInstance().use { realm ->
                        realm.executeTransaction {
                            realm.copyToRealmOrUpdate(message.apply { date = sendTime + index })
                        }
                    }

                    // create alarm that will trigger sending the message
                    (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                        .setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP, message.date, getIntentForDelayedSms(message.id)
                        )

                    Timber.v("set ${delayMs}ms delay for message id ${message.id}")

                    listOf(message)
                }

                // send now (message will be exploded, as required, and all sent)
                else -> sendMessage(message)
            }
        }
    }

    override fun sendMessage(message: Message): Collection<Message> {
        val retVal = mutableListOf<Message>()

        tryOrNull(true) {
            // explode message if needed
            val explodedMessages = QkTransaction.explodeMessage(
                context, message.getUri(), message.sendAsGroup
            ).filter { explodedMessageUri -> (explodedMessageUri != Uri.EMPTY) }

            // if multiple messages to send, create each and recurse to send
            if (explodedMessages.size > 1) {
                explodedMessages.forEach { explodedMessageUri ->
                    val childMessage = syncProviderMessage(explodedMessageUri, message.sendAsGroup)
                    if (childMessage != null) {
                        Timber.v("created message id ${childMessage.id} from uri $explodedMessageUri")
                        retVal.addAll(sendMessage(childMessage))
                    }
                    else
                        Timber.e("sync failed for uri $explodedMessageUri")
                }

                // mark original message as sent
                markSent(message.id)
            } else {
                markSending(message.id)

                // individual message to send, send it
                val sentIntent = Intent(context, MessageSentReceiver::class.java)
                    .putExtra(MessageSentReceiver.EXTRA_QUIK_MESSAGE_ID, message.id)

                val deliveryIntent =
                    if (prefs.delivery.get())
                        Intent(context, MessageDeliveredReceiver::class.java)
                            .putExtra(MessageDeliveredReceiver.EXTRA_QUIK_MESSAGE_ID, message.id)
                    else null

                // use values from os provider to resend the message, except subId
                val handedOff = try {
                    QkTransaction.sendMessage(
                        context, message.getUri(), sentIntent, deliveryIntent,
                        // the user chose a size, so android's own check mustn't hold the
                        // message to the carrier's
                        ignoreCarrierSizeLimit = (prefs.mmsSize.get() != -1)
                    )
                } catch (e: Exception) {
                    Timber.e(e, "sending message id ${message.id} threw")
                    false
                }

                // if the message never reached the radio, no sent callback will come. report the
                // failure ourselves, so it doesn't stay "sending" forever
                if (!handedOff) {
                    Timber.e("message id ${message.id} not sent by smsmms")
                    reportSendFailure(sentIntent)
                }
            }

            retVal.add(message)
        }

        return retVal
    }

    /**
     * Delivers a failure to [MessageSentReceiver] the same way the radio would, so the message is
     * marked failed and the user is notified by the same code path. Sent as an ordered broadcast
     * because that's how the receiver gets a result code
     */
    private fun reportSendFailure(sentIntent: Intent) {
        context.sendOrderedBroadcast(
            sentIntent, null, null, null, SmsManager.RESULT_ERROR_GENERIC_FAILURE, null, null
        )
    }

    override fun sendMessage(messageId: Long) =
        getMessage(messageId)
            ?.let { message -> sendMessage(message) }
            ?: listOf()

    override fun cancelDelayedSmsAlarm(messageId: Long) =
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .cancel(getIntentForDelayedSms(messageId))

    private fun getIntentForDelayedSms(messageId: Long) =
        PendingIntent.getBroadcast(
            context,
            messageId.toInt(),
            Intent(context, SendDelayedMessageReceiver::class.java)
                .putExtra(MESSAGE_ID_EXTRA, messageId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    override fun insertReceivedSms(subId: Int, address: String, body: String, sentTime: Long)
    : Message {
        val threadId = TelephonyCompat.getOrCreateThreadId(context, address)

        // a message that arrives in the conversation on screen is read already. the provider must
        // say so too: anything that syncs the message from it later (eg. another app touching it)
        // would otherwise make it unread again, and notify for it while the conversation is open
        val read = activeConversationManager.getActiveConversation() == threadId

        // insert the message to the native content provider
        val values = contentValuesOf(
            Sms.ADDRESS to address,
            Sms.BODY to body,
            Sms.DATE_SENT to sentTime,
            Sms.THREAD_ID to threadId,
            Sms.READ to if (read) 1 else 0,
            Sms.SEEN to if (read) 1 else 0
        )

        if (prefs.canUseSubId.get())
            values.put(Sms.SUBSCRIPTION_ID, subId)

        val providerContentId = context.contentResolver.insert(Sms.Inbox.CONTENT_URI, values)
            ?.let { insertedUri -> ContentUris.parseId(insertedUri) }
            ?: 0

        // insert the message to Realm
        val message = Message().apply {
            id = messageIds.newId()

            this.address = address
            this.body = body
            this.dateSent = sentTime
            this.threadId = threadId
            this.subId = subId

            date = System.currentTimeMillis()

            contentId = providerContentId
            boxId = Sms.MESSAGE_TYPE_INBOX
            type = TYPE_SMS
            this.read = read
            seen = read
        }

        Realm.getDefaultInstance().use { realm ->
            var managedMessage: Message? = null
            realm.executeTransaction { managedMessage = realm.copyToRealmOrUpdate(message) }

            managedMessage?.let { savedMessage ->
                val parsedReaction = reactions.parseEmojiReaction(body)
                if (parsedReaction != null) {
                    val targetMessage = reactions.findTargetMessage(
                        savedMessage.threadId,
                        parsedReaction.originalMessage,
                        realm,
                        savedMessage.date,
                    )
                    realm.executeTransaction {
                        reactions.saveEmojiReaction(
                            savedMessage,
                            parsedReaction,
                            targetMessage,
                            realm,
                        )
                    }
                }
            }
        }

        return message
    }

    override fun markAsSendingNow(messageId: Long) =
        Realm.getDefaultInstance().use { realm ->
            realm.refresh()
            realm.where(Message::class.java)
                .equalTo("id", messageId)
                .findFirst()
                ?.let { message ->
                    realm.executeTransaction {
                        message.date = System.currentTimeMillis()
                    }
                }
            Unit
        }

    /**
     * Marks the message as sending, in case we need to retry sending it
     */
    // message id -> time of its last send attempt, see markSending
    private val sendAttempts by lazy {
        context.getSharedPreferences("send_attempts", Context.MODE_PRIVATE)
    }

    override fun getUnconfirmedSendingMessageIds(before: Long): List<Long> =
        Realm.getDefaultInstance().use { realm ->
            realm.refresh()
            realm.where(Message::class.java)
                .beginGroup()
                    .equalTo("type", Message.TYPE_SMS)
                    .`in`("boxId", arrayOf(Sms.MESSAGE_TYPE_OUTBOX, Sms.MESSAGE_TYPE_QUEUED))
                .endGroup()
                .or()
                .beginGroup()
                    .equalTo("type", Message.TYPE_MMS)
                    .equalTo("boxId", Mms.MESSAGE_BOX_OUTBOX)
                .endGroup()
                .findAll()
                // a message that hasn't been attempted yet is a delayed one, due at its date
                .filter { message -> sendAttempts.getLong(message.id.toString(), message.date) < before }
                .map { message -> message.id }
        }

    override fun markSending(messageId: Long) =
        Realm.getDefaultInstance().use { realm ->
            realm.refresh()

            realm.where(Message::class.java)
                .equalTo("id", messageId)
                .findFirst()
                ?.let { message ->
                    // the message's date isn't updated when it's resent, so keep the time of this
                    // attempt, to tell a message that's still being sent from one that's stuck
                    sendAttempts.edit().putLong(messageId.toString(), now()).apply()

                    // Update the message in realm
                    realm.executeTransaction {
                        message.boxId = when (message.isSms()) {
                            true -> Sms.MESSAGE_TYPE_OUTBOX
                            false -> Mms.MESSAGE_BOX_OUTBOX
                        }
                    }

                    // Update the message in the native ContentProvider
                    context.contentResolver.update(
                        message.getUri(),
                        when (message.isSms()) {
                            true -> contentValuesOf(Sms.TYPE to Sms.MESSAGE_TYPE_OUTBOX)
                            false -> contentValuesOf(Mms.MESSAGE_BOX to Mms.MESSAGE_BOX_OUTBOX)
                        },
                        null,
                        null
                    )
                }
            Unit
        }

    override fun markSent(messageId: Long) {
        Timber.v("mark message id $messageId as sent")

        Realm.getDefaultInstance().use { realm ->
            realm.refresh()

            realm.where(Message::class.java).equalTo("id", messageId).findFirst()
                ?.let { message ->
                    val (failedBox, sentBox) = when (message.isSms()) {
                        true -> Pair(Sms.MESSAGE_TYPE_FAILED, Sms.MESSAGE_TYPE_SENT)
                        false -> Pair(Mms.MESSAGE_BOX_FAILED, Mms.MESSAGE_BOX_SENT)
                    }

                    // a long sms is sent in parts, and each part reports its own result. if an
                    // earlier part failed, a later part succeeding must not make it look sent.
                    // checked inside the transaction, which sees the latest state, because the
                    // parts' results are handled concurrently. resending goes through
                    // markSending first, which clears the failed state
                    // a message we gave up waiting for (ERROR_NO_CONFIRMATION) did go through
                    // if the radio reports it sent after all, so that may replace the failure
                    var markedSent = false
                    realm.executeTransaction {
                        if ((message.boxId != failedBox) ||
                            (message.errorCode == Message.ERROR_NO_CONFIRMATION)) {
                            message.boxId = sentBox
                            message.errorCode = 0
                            markedSent = true
                        }
                    }
                    sendAttempts.edit().remove(messageId.toString()).apply()

                    if (!markedSent) {
                        Timber.w("message id $messageId already failed, not marking it sent")
                        return@let
                    }

                    // Update the message in the native ContentProvider
                    context.contentResolver.update(
                        message.getUri(),
                        when (message.isSms()) {
                            true -> contentValuesOf(Sms.TYPE to sentBox)
                            false -> contentValuesOf(Mms.MESSAGE_BOX to sentBox)
                        },
                        null,
                        null
                    )
                }
        }
    }

    override fun markFailed(messageId: Long, resultCode: Int) =
        Realm.getDefaultInstance().use { realm ->
            Timber.v("mark message id $messageId as failed. code $resultCode")

            sendAttempts.edit().remove(messageId.toString()).apply()

            realm.refresh()

            realm.where(Message::class.java).equalTo("id", messageId).findFirst()
                ?.let { message ->
                    if (message.isSms()) {
                        if (message.boxId != Sms.MESSAGE_TYPE_FAILED) {
                            // Update the message in realm
                            realm.executeTransaction {
                                message.boxId = Sms.MESSAGE_TYPE_FAILED
                                message.errorCode = resultCode
                            }

                            // Update the message in the native ContentProvider
                            context.contentResolver.update(
                                message.getUri(),
                                contentValuesOf(
                                    Sms.TYPE to Sms.MESSAGE_TYPE_FAILED,
                                    Sms.ERROR_CODE to resultCode,
                                ),
                                null,
                                null
                            )
                            true
                        } else false
                    } else {  // mms
                        if (message.boxId != Mms.MESSAGE_BOX_FAILED) {
                            // Update the message in realm
                            realm.executeTransaction {
                                message.boxId = Mms.MESSAGE_BOX_FAILED
                                message.errorCode = resultCode
                            }

                            // Update the message in the native ContentProvider
                            context.contentResolver.update(
                                message.getUri(),
                                contentValuesOf(
                                    Mms.MESSAGE_BOX to Mms.MESSAGE_BOX_FAILED
                                ),
                                null,
                                null
                            )

                            // TODO this query isn't able to find any results
                            // Need to figure out why the message isn't appearing in the PendingMessages Uri,
                            // so that we can properly assign the error type
                            context.contentResolver.update(
                                Telephony.MmsSms.PendingMessages.CONTENT_URI,
                                contentValuesOf(
                                    Telephony.MmsSms.PendingMessages.ERROR_TYPE to Telephony.MmsSms.ERR_TYPE_GENERIC_PERMANENT
                                ),
                                "${Telephony.MmsSms.PendingMessages.MSG_ID} = ?",
                                arrayOf(message.id.toString())
                            )
                            true
                        } else false
                    }
            } ?: false
        }

    override fun markDelivered(messageId: Long) =
        Realm.getDefaultInstance().use { realm ->
            Timber.v("mark message id $messageId as delivered")

            realm.refresh()

            realm.where(Message::class.java)
                .equalTo("id", messageId)
                .findFirst()
                ?.let { message ->
                    // Update the message in realm
                    realm.executeTransaction {
                        message.deliveryStatus = Sms.STATUS_COMPLETE
                        message.dateSent = System.currentTimeMillis()
                        message.read = true
                    }

                    // Update the message in the native ContentProvider
                    context.contentResolver.update(
                        message.getUri(),
                        contentValuesOf(
                            Sms.STATUS to Sms.STATUS_COMPLETE,
                            Sms.DATE_SENT to System.currentTimeMillis(),
                            Sms.READ to true,
                        ),
                        null,
                        null
                    )
                }
            Unit
        }

    override fun markDeliveryFailed(messageId: Long, resultCode: Int) =
        Realm.getDefaultInstance().use { realm ->
            Timber.v("mark message id $messageId as delivery failed result code $resultCode")

            realm.refresh()

            realm.where(Message::class.java)
                .equalTo("id", messageId)
                .findFirst()
                ?.let { message ->
                    // Update the message in realm
                    realm.executeTransaction {
                        message.deliveryStatus = Sms.STATUS_FAILED
                        message.dateSent = System.currentTimeMillis()
                        message.read = true
                        message.errorCode = resultCode
                    }

                    // Update the message in the native ContentProvider
                    context.contentResolver.update(
                        message.getUri(),
                        contentValuesOf(
                            Sms.STATUS to Sms.STATUS_FAILED,
                            Sms.DATE_SENT to System.currentTimeMillis(),
                            Sms.READ to true,
                            Sms.ERROR_CODE to resultCode,
                        ),
                        null,
                        null
                    )
                }
            Unit
        }

    override fun deleteMessages(messageIds: Collection<Long>) =
        Realm.getDefaultInstance().use { realm ->
            realm.refresh()

            realm.where(Message::class.java)
                .anyOf("id", messageIds.toLongArray())
                .findAll()
                ?.let { messages ->
                    messages.mapNotNull { message ->
                        val uri = message.getUri()
                        if (uri != Uri.EMPTY)
                            context.contentResolver.delete(uri, null, null)
                    }

                    realm.executeTransaction { messages.deleteAllFromRealm() }
                } ?: Unit
        }

    override fun getOldMessageCounts(maxAgeDays: Int) =
        Realm.getDefaultInstance().use { realm ->
            realm.where(Message::class.java)
                .lessThan(
                    "date",
                    now() - TimeUnit.DAYS.toMillis(maxAgeDays.toLong())
                )
                .findAll()
                .groupingBy { message -> message.threadId }
                .eachCount()
        }

    override fun deleteOldMessages(maxAgeDays: Int) =
        Realm.getDefaultInstance().use { realm ->
            val messages = realm.where(Message::class.java)
                .lessThan(
                    "date",
                    now() - TimeUnit.DAYS.toMillis(maxAgeDays.toLong())
                )
                .findAll()

            val uris = messages.map { it.getUri() }

            realm.executeTransaction { messages.deleteAllFromRealm() }

            uris.forEach {
                uri -> context.contentResolver.delete(uri, null, null)
            }
        }

    override fun deduplicateMessages(): Flowable<MessageRepository.DeduplicationResult> =
        Flowable.fromCallable {
            val duplicateIds = findDuplicateMessages()
            if (duplicateIds.isEmpty()) {
                MessageRepository.DeduplicationResult.NoDuplicates
            } else {
                deduplicationProgress.onNext(MessageRepository.DeduplicationProgress.Running(0, 0, true))
                deleteMessages(duplicateIds)
                MessageRepository.DeduplicationResult.Success
            }
        }
        .onErrorReturn { MessageRepository.DeduplicationResult.Failure(it) }
        .doFinally {
            deduplicationProgress.onNext(MessageRepository.DeduplicationProgress.Idle)
        }

    private fun findDuplicateMessages(): List<Long> {
        val seenSignatures = HashSet<String>()
        val duplicateIds = ArrayList<Long>()

        Realm.getDefaultInstance().use { realm ->
            val allMessages = realm.where(Message::class.java)
                .sort("id", Sort.ASCENDING)
                .findAll()

            val max = allMessages.size
            var progress = 0

            allMessages.forEach { message ->
                ++progress
                tryOrNull {
                    if (progress % 100 == 0 || progress == max) {
                        deduplicationProgress.onNext(
                            MessageRepository.DeduplicationProgress.Running(max, progress, false)
                        )
                    }
                    val signature = messageHash(message)
                    if (!seenSignatures.add(signature)) {
                        duplicateIds.add(message.id)
                    }
                }
            }
        }
        return duplicateIds
    }

    private fun messageHash(message: Message): String {
        val signatureString= buildString {
            append(message.address).append('|')
            append(message.dateSent).append('|')
            append(message.boxId).append('|')
            append(message.body).append('|')
            append(message.attachmentTypeString)
        }
        return sha256(signatureString)
    }
}
