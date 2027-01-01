package dev.wakemesh.runtime.core

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.domain.model.OccurrenceId
import dev.wakemesh.domain.model.TimeSample
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.runtime.audio.AlarmAudio
import dev.wakemesh.runtime.audio.AudioStart
import dev.wakemesh.runtime.audio.SoundRequest
import dev.wakemesh.runtime.receiver.WakeSource
import dev.wakemesh.runtime.scheduling.AlarmClockPort
import dev.wakemesh.runtime.scheduling.AlarmClockScheduler
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.EndReason
import dev.wakemesh.runtime.security.SecureTokenSource
import dev.wakemesh.runtime.storage.DatabaseFactory
import dev.wakemesh.runtime.storage.DirectBootStorage
import dev.wakemesh.runtime.storage.RoomNotReadyStore
import dev.wakemesh.runtime.storage.RoomOutbox
import dev.wakemesh.runtime.storage.RoomStateStore
import dev.wakemesh.runtime.storage.WakeMeshDatabase
import java.io.File
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "damaged-test.db"
private const val UID = 1

/** T19 with the real Room, SQLite and files. Timers are kept in memory and nothing sounds. */
@RunWith(AndroidJUnit4::class)
class DamagedStorageTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "damaged-test")
    private val timers = mutableMapOf<String, Long>()
    private var allowed = true
    private var scope = CoroutineScope(SupervisorJob())
    private var database: WakeMeshDatabase? = null

    @Before
    @After
    fun clean() {
        stop()
        context.deleteDatabase(NAME)
        directory.deleteRecursively()
    }

    private fun stop() {
        scope.cancel()
        database?.close()
        database = null
    }

    private fun start(): ClientHub {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val alarms = object : AlarmClockPort {
            override fun canScheduleExactAlarms() = allowed

            override fun set(uri: String, triggerUtcMs: Long) {
                timers[uri] = triggerUtcMs
            }

            override fun cancel(uri: String) {
                timers -= uri
            }
        }
        val audio = object : AlarmAudio {
            override suspend fun start(request: SoundRequest, source: WakeSource) = AudioStart.PLAYING

            override suspend fun stop(occurrenceId: OccurrenceId) = Unit

            override suspend fun holds(occurrenceId: OccurrenceId) = true
        }
        return ClientHub(
            ownUid = UID,
            clock = { System.nanoTime() / 1_000_000 },
            tokens = SecureTokenSource(),
            scope = scope,
            parts = CoreParts(
                isUnlocked = { true },
                directBoot = DirectBootStorage(directory),
                openMain = {
                    val opened = DatabaseFactory.open(context, NAME).also { database = it }
                    MainStorage(RoomStateStore(opened), RoomOutbox(opened), RoomNotReadyStore(opened))
                },
                scheduler = AlarmClockScheduler(alarms),
                audio = audio,
                notices = {},
                now = { TimeSample(System.currentTimeMillis(), System.nanoTime() / 1_000_000, "boot") },
                newId = { UUID.randomUUID().toString() },
                zone = ZoneId::systemDefault,
                facts = { PlatformFacts(exactAlarms = allowed) },
            ),
            createPairing = { error("not a part of this test") },
        )
    }

    private suspend fun addDaily(hub: ClientHub): EditResult {
        val first = CompletableDeferred<PrivateView>()
        val client = hub.openPrivate(
            UID,
            object : PrivateEvents {
                override fun onSchedule(sessionId: String, view: PrivateView) {
                    first.complete(view)
                }

                override fun onPairing(sessionId: String, state: PairingState) = Unit

                override fun onSessionEnded(reason: EndReason) = Unit
            },
        )
        hub.core.refresh()
        val session = checkNotNull(client.finishAuth(UID, checkNotNull(client.beginAuth(UID)), AuthMethod.DEVICE_CREDENTIAL))
        val edit = AlarmEdit.Save(
            alarmId = null, baseRevision = 0, enabled = true, time = LocalTime.of(7, 0), zone = null,
            weekdays = DayOfWeek.entries.toSet(), oneShotDate = null, offsetsSec = mapOf(first.await().selfId to 0),
            snoozeSec = 600, label = "",
        )
        return client.edit(UID, session, edit)
    }

    private fun readiness(hub: ClientHub) = hub.core.publicState.value?.station?.readiness

    @Test
    fun aCorruptDatabaseIsKeptAndTheTimersStay(): Unit = runBlocking {
        val hub = start()
        assertEquals(EditResult.SAVED, addDaily(hub))
        assertEquals(PublicReadiness.READY, readiness(hub))
        val armed = timers.toMap()
        assertTrue(armed.isNotEmpty())
        stop()

        val file = context.getDatabasePath(NAME)
        val garbage = ByteArray(4_096) { 7 }
        file.writeBytes(garbage)
        val damaged = start()
        damaged.core.refresh()

        assertEquals(PublicReadiness.NOT_READY, readiness(damaged))
        assertEquals(EditResult.FAILED, addDaily(damaged))
        assertEquals(armed, timers)
        assertArrayEquals(garbage, file.readBytes())
    }

    /** The same Room instance must open the file again. */
    @Test
    fun aRepairedDatabaseReturnsWithoutARestart(): Unit = runBlocking {
        assertEquals(EditResult.SAVED, addDaily(start()))
        stop()
        val file = context.getDatabasePath(NAME)
        val good = file.readBytes()
        file.writeBytes(ByteArray(4_096) { 7 })
        val hub = start()
        hub.core.refresh()
        assertEquals(PublicReadiness.NOT_READY, readiness(hub))

        file.writeBytes(good)
        hub.core.reconcilePeriodically()
        assertEquals(PublicReadiness.READY, readiness(hub))
        assertEquals(EditResult.SAVED, addDaily(hub))
    }

    @Test
    fun aRefusingSchedulerIsNeverShownAsArmed(): Unit = runBlocking {
        allowed = false
        val hub = start()

        assertEquals(EditResult.SAVED, addDaily(hub))
        assertEquals(PublicReadiness.NOT_READY, readiness(hub))
        assertTrue(timers.isEmpty())
    }
}
