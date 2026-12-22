package dev.octoshrimpy.quik.worker

import android.content.Context
import android.content.UriMatcher
import android.net.Uri
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.android.mms.service_alt.DownloadRequest
import com.android.mms.service_alt.MmsConfig
import com.f2prateek.rx.preferences2.Preference
import com.google.android.mms.pdu_alt.NotificationInd
import com.google.android.mms.pdu_alt.PduPersister
import dev.octoshrimpy.quik.blocking.BlockingClient
import dev.octoshrimpy.quik.manager.ActiveConversationManager
import dev.octoshrimpy.quik.manager.NotificationManager
import dev.octoshrimpy.quik.manager.ShortcutManager
import dev.octoshrimpy.quik.manager.WidgetManager
import dev.octoshrimpy.quik.model.Conversation
import dev.octoshrimpy.quik.model.Message
import dev.octoshrimpy.quik.model.Recipient
import dev.octoshrimpy.quik.repository.ContactRepository
import dev.octoshrimpy.quik.repository.ConversationRepository
import dev.octoshrimpy.quik.repository.MessageContentFilterRepository
import dev.octoshrimpy.quik.repository.MessageRepository
import dev.octoshrimpy.quik.repository.ScheduledMessageRepository
import dev.octoshrimpy.quik.repository.SyncRepository
import dev.octoshrimpy.quik.util.Preferences
import io.reactivex.Scheduler
import io.reactivex.Single
import io.reactivex.android.plugins.RxAndroidPlugins
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.schedulers.Schedulers
import io.realm.Realm
import io.realm.RealmConfiguration
import io.realm.RealmList
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.`when`
import org.mockito.invocation.InvocationOnMock
import java.io.File

/**
 * Runs the receive workers with everything around them faked. Every call they make that has an
 * effect, or that asks for a decision, is added to [calls], in order.
 *
 * The workers come from the real [InjectionWorkerFactory], which is created the way Dagger does it:
 * from the types its constructor asks for. So these tests don't depend on how the work is divided
 * between classes, and a field the factory forgets to set fails them
 */
class ReceiveWorkerFixture {

    companion object {
        const val MESSAGE_ID = 1L
        const val THREAD_ID = 42L
        const val ADDRESS = "+14155551234"
        const val BLOCKING_MANAGER = 3
    }

    // what the worker finds
    var message: Message? = Message().apply {
        id = MESSAGE_ID
        threadId = THREAD_ID
        address = ADDRESS
        type = Message.TYPE_SMS
        body = "hello"
    }
    var conversation: Conversation? = conversationWith(ADDRESS)
    var action: BlockingClient.Action = BlockingClient.Action.DoNothing
    var blockingAnswer: () -> Single<BlockingClient.Action> = { Single.just(action) }
    var dropBlocked = false
    var matchesFilter = false
    var filterError: RuntimeException? = null
    var loadError: RuntimeException? = null
    var activeConversation: Long? = null
    var mmsPersisted = true

    var computation: Scheduler? = null
    @Volatile var finished = false

    val calls = mutableListOf<String>()

    private fun loadMessage(): Message? = loadError?.let { throw it } ?: message

    fun conversationWith(vararg addresses: String) = Conversation(
        id = THREAD_ID,
        recipients = RealmList(*addresses.map { Recipient(address = it) }.toTypedArray())
    )

    val prefs: Preferences = mock(Preferences::class.java)
    val contactRepo: ContactRepository = mock(ContactRepository::class.java)
    val scheduledMessageRepo: ScheduledMessageRepository = mock(ScheduledMessageRepository::class.java)

    val messageRepo = recording<MessageRepository>("messages") { call ->
        if (call.method.name == "getMessage") loadMessage() else null
    }

    val conversationRepo = recording<ConversationRepository>("conversations") { call ->
        when (call.method.name) {
            "getOrCreateConversation" -> conversation
            // the real one returns a live object, so changes show up in it straight away
            "markUnarchived" -> { conversation?.archived = false; null }
            "markBlocked" -> { conversation?.blocked = true; null }
            "markUnblocked" -> { conversation?.blocked = false; null }
            else -> null
        }
    }

    val blockingClient = recording<BlockingClient>("blocking") { blockingAnswer() }

    val filterRepo = recording<MessageContentFilterRepository>("filters") {
        filterError?.let { throw it }
        matchesFilter
    }
    val syncRepo = recording<SyncRepository>("sync") { loadMessage() }
    val activeConversationManager = recording<ActiveConversationManager>("active") { activeConversation }
    val notificationManager = recording<NotificationManager>("notifications")
    val shortcutManager = recording<ShortcutManager>("shortcuts")
    val widgetManager = recording<WidgetManager>("widgets")

    private val fakes = listOf(
        prefs, contactRepo, scheduledMessageRepo, messageRepo, conversationRepo, blockingClient,
        filterRepo, syncRepo, activeConversationManager, notificationManager, shortcutManager,
        widgetManager
    )

    /**
     * The fake for this type if there is one, otherwise a real one, with everything its
     * constructor needs
     */
    private fun provide(type: Class<*>): Any = fakes.find(type::isInstance)
        ?: type.constructors.singleOrNull()?.let { constructor ->
            constructor.newInstance(*constructor.parameterTypes.map(::provide).toTypedArray())
        }
        ?: throw IllegalArgumentException("add a fake for $type")

    val factory = provide(InjectionWorkerFactory::class.java) as InjectionWorkerFactory

    inline fun <reified T : Worker> createWorker(input: Data = Data.EMPTY): T {
        val context = mock(Context::class.java)
        `when`(context.applicationContext).thenReturn(context)
        val params = mock(WorkerParameters::class.java)
        `when`(params.inputData).thenReturn(input)
        return factory.createWorker(context, T::class.java.name, params) as T
    }

    fun runSms(input: Data): Result = withFakes { createWorker<ReceiveSmsWorker>(input).doWork() }

    fun runMms(input: Data): Result = withFakes {
        val uri = mock(Uri::class.java, "uri")
        val notificationInd = recording<NotificationInd>("mmsc") // no transaction id

        val mocks = listOf(
            mockStatic(Uri::class.java) { uri },
            // PduPersister fills one when it's loaded
            mockConstruction(UriMatcher::class.java),
            mockConstruction(MmsConfig::class.java),
            mockStatic(DownloadRequest::class.java) { call ->
                calls += "download.${call.method.name}"
                uri.takeIf { mmsPersisted }
            },
            mock(PduPersister::class.java) { notificationInd }.let { persister ->
                mockStatic(PduPersister::class.java) { persister }
            }
        )
        try {
            createWorker<ReceiveMmsWorker>(input).doWork()
        } finally {
            mocks.asReversed().forEach { it.close() }
        }
    }

    fun smsInput(messageId: Long = MESSAGE_ID): Data = Data.Builder()
        .putLong(ReceiveSmsWorker.INPUT_DATA_KEY_MESSAGE_ID, messageId)
        .build()

    fun mmsInput(file: File): Data = Data.Builder()
        .putInt(ReceiveMmsWorker.INPUT_DATA_SUBSCRIPTION_ID, 1)
        .putString(ReceiveMmsWorker.INPUT_DATA_EXTRA_FILE_PATH, file.path)
        .putString(ReceiveMmsWorker.INPUT_DATA_EXTRA_LOCATION_URL, "http://mmsc/1")
        .putString(ReceiveMmsWorker.INPUT_DATA_EXTRA_URI, "content://mms/1")
        .build()

    private fun <T> withFakes(block: () -> T): T {
        val drop = preference(dropBlocked)
        val blockingManager = preference(BLOCKING_MANAGER)
        `when`(prefs.drop).thenReturn(drop)
        `when`(prefs.blockingManager).thenReturn(blockingManager)

        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        computation?.let { RxJavaPlugins.setComputationSchedulerHandler { _ -> it } }
        RxAndroidPlugins.setInitMainThreadSchedulerHandler { Schedulers.trampoline() }
        RxAndroidPlugins.setMainThreadSchedulerHandler { Schedulers.trampoline() }

        // a Realm this thread holds until it's closed
        var closed = false
        val config = mock(RealmConfiguration::class.java)
        val realm = mock(Realm::class.java) { call ->
            when (call.method.name) {
                "isClosed" -> closed
                "close" -> { closed = true; calls += "realm.close()"; null }
                else -> RETURNS_DEFAULTS.answer(call)
            }
        }

        try {
            return mockStatic(Realm::class.java) { call ->
                if (call.method.name == "getDefaultConfiguration") config else realm
            }.use { block() }
        } finally {
            finished = true
            RxJavaPlugins.reset()
            RxAndroidPlugins.reset()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> preference(value: T) = (mock(Preference::class.java) as Preference<T>)
        .also { `when`(it.get()).thenReturn(value) }

    private inline fun <reified T> recording(
        name: String, crossinline answer: (InvocationOnMock) -> Any? = { null }
    ): T = mock(T::class.java) { call ->
        if (call.method.name == "toString") name
        else {
            val args = call.arguments.joinToString { if (it === contactRepo) "contacts" else "$it" }
            calls += "$name.${call.method.name}($args)"
            answer(call) ?: RETURNS_DEFAULTS.answer(call)
        }
    }

}
