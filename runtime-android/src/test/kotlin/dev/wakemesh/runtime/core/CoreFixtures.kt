package dev.wakemesh.runtime.core

import com.google.protobuf.ByteString
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.delivery.MessageKey
import dev.wakemesh.delivery.QueuedMessage
import dev.wakemesh.domain.model.DeviceId
import dev.wakemesh.domain.model.Notice
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.Phase
import dev.wakemesh.domain.model.State
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.runtime.audio.AlarmAudio
import dev.wakemesh.runtime.audio.AudioStart
import dev.wakemesh.runtime.audio.SoundRequest
import dev.wakemesh.runtime.receiver.SystemEvents
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.scheduling.AlarmClockScheduler
import dev.wakemesh.runtime.scheduling.FakeAlarms
import dev.wakemesh.runtime.scheduling.FakeAudio
import dev.wakemesh.runtime.pairing.LoopbackHost
import dev.wakemesh.runtime.diary.Diary
import dev.wakemesh.runtime.pairing.PairingManager
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.pairing.TestSignKeys
import dev.wakemesh.runtime.pairing.testKeys
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.EndReason
import dev.wakemesh.runtime.security.OWN_UID
import dev.wakemesh.runtime.security.SequentialTokens
import dev.wakemesh.runtime.storage.DirectBootStorage
import dev.wakemesh.runtime.storage.FakeClock
import dev.wakemesh.runtime.storage.LoadResult
import dev.wakemesh.runtime.storage.MemoryStore
import dev.wakemesh.runtime.storage.NotReadyStore
import dev.wakemesh.runtime.storage.Outbox
import dev.wakemesh.runtime.storage.StateStore
import dev.wakemesh.runtime.storage.StorageException
import dev.wakemesh.runtime.storage.StoredState
import dev.wakemesh.runtime.storage.ZONE
import dev.wakemesh.runtime.storage.at
import java.io.File
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher

/** Main storage that can become unreadable, as a damaged database does. */
class BreakableStore(private val memory: MemoryStore) : StateStore by memory {
    var unreadable = false

    override suspend fun load(): LoadResult =
        if (unreadable) LoadResult.Unreadable(IllegalStateException("damaged")) else memory.load()
}

/** Table of waiting messages. It survives the process. */
class MemoryOutbox : Outbox {
    val rows = LinkedHashMap<MessageKey, QueuedMessage>()
    var isBroken = false

    private fun check() {
        if (isBroken) throw StorageException("disk is full")
    }

    override suspend fun load() = check().let { rows.values.toList() }

    override suspend fun add(messages: List<QueuedMessage>) {
        check()
        messages.forEach { rows.putIfAbsent(it.key, it) }
    }

    override suspend fun remove(key: MessageKey) {
        check()
        rows.remove(key)
    }
}

/** See [NotReadyStore]. It survives the process. */
class MemoryNotReady : NotReadyStore {
    val rows = mutableSetOf<String>()
    var isBroken = false

    private fun check() {
        if (isBroken) throw StorageException("disk is full")
    }

    override suspend fun load() = check().let { rows.toSet() }

    override suspend fun add(deviceId: String) {
        check()
        rows += deviceId
    }

    override suspend fun remove(deviceId: String) {
        check()
        rows -= deviceId
    }
}

/** Sound that dies together with the process at the moment of a start. */
class DyingAudio : AlarmAudio {
    override suspend fun start(request: SoundRequest, source: WakeSource): AudioStart = error("process killed")

    override suspend fun stop(occurrenceId: OccurrenceId) = Unit

    override suspend fun holds(occurrenceId: OccurrenceId) = false
}

/** One device: files, timers and the clock survive a process; [hub] is the process. */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreDevice(
    private val test: TestScope,
    directory: File,
    start: String = "2027-01-04T06:00",
    private val ownUid: Int = OWN_UID,
    private val idPrefix: String = "00000000",
) {
    val clock = FakeClock(at(start))
    val memory = MemoryStore()
    var store = BreakableStore(memory)
    val directBoot = DirectBootStorage(directory, Dispatchers.Unconfined)
    val alarms = FakeAlarms()
    var audio: AlarmAudio = FakeAudio()
    val outbox = MemoryOutbox()
    val notReady = MemoryNotReady()
    var transport: PeerTransport = PeerTransport.None
    var mailboxes: Mailboxes = Mailboxes.None
    val signKeys by lazy { TestSignKeys(testKeys(newKeyStore().identity)) }
    val keys get() = signKeys.keys

    /** Before the core gets its keys. May throw what a key store throws. */
    var onKeys: () -> Unit = {}
    val logs = mutableListOf<String>()
    val diary = mutableListOf<String>()
    var isDiaryBroken = false

    /** What the keeper was told, and whether something played at that moment. */
    val kept = mutableListOf<Pair<Boolean, Boolean>>()
    val notices = mutableListOf<Notice>()
    val soundSources = mutableListOf<WakeSource>()
    var facts = PlatformFacts()
    var unlocked = true
    var mainOpened = 0
    val storageNotices = mutableListOf<Boolean>()
    private val directory = directory

    /** Refuses every write of the database and of the Direct Boot files; reading goes on. */
    var diskFull = false
        set(value) {
            field = value
            memory.failWrites = value
            // A directory in place of the temporary file makes its creation fail.
            listOf("plan.tmp", "journal.tmp").map { File(directory, it) }.forEach { if (value) it.mkdirs() else it.delete() }
        }
    private var ids = 0
    private lateinit var process: CoroutineScope
    lateinit var hub: ClientHub
        private set

    val core get() = hub.core
    val state: State get() = checkNotNull(core.view.value).state
    val public get() = checkNotNull(core.publicState.value)
    val nextTimer: Long? get() = alarms.timers.values.minOrNull()
    val playing get() = (audio as FakeAudio).playing

    init {
        startProcess()
    }

    fun startProcess() {
        val background = test.backgroundScope.coroutineContext
        process = CoroutineScope(background + Job(background.job) + UnconfinedTestDispatcher(test.testScheduler))
        hub = ClientHub(
            ownUid = ownUid,
            clock = { test.testScheduler.currentTime },
            tokens = SequentialTokens(),
            scope = process,
            parts = CoreParts(
                isUnlocked = { unlocked },
                directBoot = directBoot,
                openMain = {
                    mainOpened++
                    MainStorage(store, outbox, notReady)
                },
                scheduler = AlarmClockScheduler(alarms),
                audio = object : AlarmAudio {
                    override suspend fun start(request: SoundRequest, source: WakeSource): AudioStart {
                        soundSources += source
                        return audio.start(request, source)
                    }

                    override suspend fun stop(occurrenceId: OccurrenceId) = audio.stop(occurrenceId)

                    override suspend fun holds(occurrenceId: OccurrenceId) = audio.holds(occurrenceId)
                },
                notices = { notices += it.notice },
                now = clock::now,
                newId = { "$idPrefix-0000-4000-8000-%012d".format(++ids) },
                zone = { ZONE },
                facts = { facts },
                nodeKeys = {
                    onKeys()
                    keys
                },
                signKeys = { signKeys },
                transport = object : PeerTransport {
                    override fun isConnected(peer: DeviceId) = transport.isConnected(peer)

                    override fun send(peer: DeviceId, frame: ByteArray) = transport.send(peer, frame)

                    override fun addressOf(device: DeviceId) = transport.addressOf(device)

                    override fun connectTo(peer: DeviceId, address: String) = transport.connectTo(peer, address)
                },
                mailboxes = object : Mailboxes {
                    override val isAvailable get() = mailboxes.isAvailable

                    override fun post(peer: DeviceId, frame: ByteArray, expiresUtcMs: Long) = mailboxes.post(peer, frame, expiresUtcMs)

                    override fun clear() = mailboxes.clear()

                    override fun knowsSignKey(route: String, key: ByteString) = mailboxes.knowsSignKey(route, key)
                },
                log = { logs += it },
                diary = object : Diary {
                    override fun add(at: TimeSample, describe: () -> List<String>) {
                        diary += describe()
                    }

                    override fun read() = if (isDiaryBroken) throw IOException("disk") else diary.joinToString("\n").toByteArray()
                },
                linkKeeper = { hasPeers, _ -> kept += hasPeers to (audio as? FakeAudio)?.playing.orEmpty().isNotEmpty() },
                storageNotice = { storageNotices += it },
            ),
            createPairing = { PairingManager(LoopbackHost(it, clock = { test.testScheduler.currentTime }), process, UnconfinedTestDispatcher(test.testScheduler)) },
        )
    }

    fun killProcess() {
        process.cancel()
        audio = FakeAudio()
    }

    fun restartProcess() {
        killProcess()
        startProcess()
    }

    /** Fires every timer that is due the way the receiver does. */
    suspend fun advanceTo(local: String) {
        val target = at(local)
        while (true) {
            val due = alarms.timers.entries.filter { it.value <= target }.minByOrNull { it.value } ?: break
            clock.advanceTo(maxOf(clock.utcMs, due.value))
            fire(due.key)
        }
        clock.advanceTo(target)
    }

    suspend fun fire(uri: String) {
        alarms.timers.remove(uri)
        val event = checkNotNull(SystemEvents.ofTrigger(uri))
        core.submit(event.input, event.source)
    }

    suspend fun boot(isUnlocked: Boolean = false) {
        killProcess()
        alarms.timers.clear()
        clock.reboot()
        unlocked = isUnlocked
        startProcess()
        broadcast(if (isUnlocked) "android.intent.action.BOOT_COMPLETED" else "android.intent.action.LOCKED_BOOT_COMPLETED")
    }

    suspend fun broadcast(action: String) {
        val event = checkNotNull(SystemEvents.ofBroadcast(action))
        core.submit(event.input, event.source)
    }

    suspend fun save(edit: AlarmEdit): EditResult = PrivateUi(this).edit(edit)

    fun phase(id: OccurrenceId): Phase = state.occurrences.getValue(id).phase

    fun onlyAlarm() = state.alarms.values.single()
}

/** Private screen: confirmed session and everything it has received. */
class PrivateUi(private val device: CoreDevice, private val uid: Int = OWN_UID, private val manages: Boolean = false) : PrivateEvents {
    val views = mutableListOf<PrivateView>()
    val pairing = CopyOnWriteArrayList<PairingState>()
    val ended = mutableListOf<EndReason>()
    val client = device.hub.openPrivate(uid, this)
    val sessionId: String = signIn()

    fun signIn(): String {
        val request = checkNotNull(client.beginAuth(uid, manages))
        return checkNotNull(client.finishAuth(uid, request, AuthMethod.DEVICE_CREDENTIAL))
    }

    suspend fun pair(command: PairingCommand) = client.pair(uid, sessionId, command)

    suspend fun edit(edit: AlarmEdit) = client.edit(uid, sessionId, edit)

    suspend fun remove(deviceId: String) = client.removeDevice(uid, sessionId, deviceId)

    suspend fun forget(deviceId: String) = client.forgetDevice(uid, sessionId, deviceId)

    suspend fun readDiary() = client.readDiary(uid, sessionId)

    suspend fun useCloud(isOn: Boolean) = client.useCloud(uid, sessionId, isOn)

    suspend fun replaceKey() = client.replaceKey(uid, sessionId)

    override fun onSchedule(sessionId: String, view: PrivateView) {
        views += view
    }

    override fun onPairing(sessionId: String, state: PairingState) {
        pairing += state
    }

    override fun onSessionEnded(reason: EndReason) {
        ended += reason
    }
}

fun daily(device: CoreDevice, time: String = "07:00", alarmId: String? = null, base: Long = 0, enabled: Boolean = true) =
    AlarmEdit.Save(
        alarmId = alarmId,
        baseRevision = base,
        enabled = enabled,
        time = LocalTime.parse(time),
        zone = null,
        weekdays = DayOfWeek.entries.toSet(),
        oneShotDate = null,
        offsetsSec = mapOf(device.state.self.value to 0),
        snoozeSec = 600,
        label = "Private name",
    )

/** The locked node knows only occurrences, not schedules. */
fun CoreDevice.occurrence(date: String) = state.occurrences.keys.single { it.date == LocalDate.parse(date) }

suspend fun MemoryStore.saved(): StoredState = (load() as LoadResult.Loaded).stored
