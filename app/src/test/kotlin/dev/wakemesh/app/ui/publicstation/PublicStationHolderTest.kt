package dev.wakemesh.app.ui.publicstation

import dev.wakemesh.app.client.PublicStationClient
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.domain.publicapi.PublicMode
import dev.wakemesh.domain.publicapi.PublicReadiness
import dev.wakemesh.domain.publicapi.PublicRinging
import dev.wakemesh.domain.publicapi.PublicStationState
import dev.wakemesh.runtime.core.PublicSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val FOREVER = 3_600_000L

class PublicStationHolderTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val client = ScriptedClient(ringing("a"))

    @AfterEach
    fun tearDown() = scope.cancel()

    private fun holder(timeoutMs: Long = FOREVER, settleMs: Long = FOREVER) = PublicStationHolder(
        client,
        scope,
        PublicStationTimings(timeoutMs, settleMs, shortNoticeMs = FOREVER),
    )

    private inline fun <reified T : PublicStationUi> PublicStationHolder.await(crossinline condition: (T) -> Boolean): T =
        runBlocking { withTimeout(5_000) { ui.first { it is T && condition(it) } as T } }

    @Test
    fun `double tap sends one action and shows no success before the answer`() {
        val holder = holder()

        holder.stop("a")
        holder.stop("a")

        val ui = holder.await<PublicStationUi.Ringing> { it.pending == PublicAction.STOP }
        assertEquals(listOf("stop:a"), client.calls)
        assertEquals(PublicAction.entries.toSet(), ui.blocked)
        assertNull(ui.notice)
    }

    @Test
    fun `second tap right after a successful answer is not sent either`() {
        val holder = holder()
        holder.stop("a")
        client.answers[0].complete(PublicActionResult.APPLIED)

        holder.stop("a")

        assertEquals(listOf("stop:a"), client.calls)
    }

    @Test
    fun `failure is shown and the button works again`() {
        val holder = holder()
        holder.stop("a")
        client.answers[0].complete(PublicActionResult.FAILED)

        val failed = holder.await<PublicStationUi.Ringing> { it.notice == PublicNotice.FAILED }
        assertTrue(failed.blocked.isEmpty())
        holder.stop("a")

        assertEquals(listOf("stop:a", "stop:a"), client.calls)
    }

    @Test
    fun `exception from the client becomes a failure`() {
        val holder = holder()
        holder.snooze("a")
        client.answers[0].completeExceptionally(IllegalStateException("binder died"))

        holder.await<PublicStationUi.Ringing> { it.notice == PublicNotice.FAILED && it.blocked.isEmpty() }
    }

    @Test
    fun `missing answer times out as a failure`() {
        val holder = holder(timeoutMs = 20)
        holder.stop("a")

        holder.await<PublicStationUi.Ringing> { it.notice == PublicNotice.FAILED && it.blocked.isEmpty() }
    }

    @Test
    fun `accepted stop that does not end the ring can be repeated`() {
        val holder = holder(settleMs = 20)
        holder.stop("a")
        client.answers[0].complete(PublicActionResult.APPLIED)

        holder.await<PublicStationUi.Ringing> { it.notice == PublicNotice.NOT_CONFIRMED && it.blocked.isEmpty() }
    }

    @Test
    fun `stop is available while a snooze is in flight and the late snooze answer is ignored`() {
        val holder = holder()
        holder.snooze("a")
        holder.stop("a")
        holder.snooze("a")
        client.answers[0].complete(PublicActionResult.FAILED)

        val ui = holder.await<PublicStationUi.Ringing> { it.pending == PublicAction.STOP }
        assertEquals(listOf("snooze:a", "stop:a"), client.calls)
        assertNull(ui.notice)
    }

    @Test
    fun `new ring during a request has working buttons and does not get the old answer`() {
        val holder = holder()
        holder.stop("a")
        client.show(ringing("b"))
        client.answers[0].complete(PublicActionResult.FAILED)

        val ui = holder.await<PublicStationUi.Ringing> { it.token == "b" }
        assertNull(ui.notice)
        assertTrue(ui.blocked.isEmpty())
        holder.stop("a")
        holder.stop("b")

        assertEquals(listOf("stop:a", "stop:b"), client.calls)
    }

    @Test
    fun `the delivery warning comes and goes with the state of Core, without any tap here`() {
        val holder = holder()

        client.show(ambient, mayRing = true)
        holder.await<PublicStationUi.Ambient> { it.notice == PublicNotice.OTHER_STATION_MAY_RING }
        client.show(ambient, mayRing = false)
        holder.await<PublicStationUi.Ambient> { it.notice == null }
    }

    @Test
    fun `snoozed screen shows the time from Core and the delivery warning`() {
        val holder = holder()
        holder.snooze("a")
        client.answers[0].complete(PublicActionResult.APPLIED_PARTIAL_DELIVERY)
        client.show(ambient.copy(mode = PublicMode.SNOOZED, snoozedUntilUtcMs = 42), mayRing = true)

        val ui = holder.await<PublicStationUi.Snoozed> { it.notice == PublicNotice.OTHER_STATION_MAY_RING }
        assertEquals(42, ui.untilUtcMs)
    }

    @Test
    fun `refusals have their own messages`() {
        mapOf(
            PublicActionResult.AUTH_REQUIRED to PublicNotice.UNLOCK_REQUIRED,
            PublicActionResult.STALE to PublicNotice.ALREADY_ENDED,
        ).forEach { (result, notice) ->
            val holder = holder()
            holder.stop("a")
            client.answers.last().complete(result)
            holder.await<PublicStationUi.Ringing> { it.notice == notice && it.blocked.isEmpty() }
        }
    }

    @Test
    fun `action outside allowed actions is never sent`() {
        client.show(ringing("a", setOf(PublicAction.SNOOZE)))
        val holder = holder()

        holder.stop("a")

        assertTrue(client.calls.isEmpty())
    }

    @Test
    fun `lost Core is shown as disconnected and accepts no action`() {
        val holder = holder()
        client.state.value = null

        holder.await<PublicStationUi.Disconnected> { true }
        holder.stop("a")

        assertTrue(client.calls.isEmpty())
    }
}

private val ambient = PublicStationState(PublicMode.AMBIENT, PublicReadiness.READY, 80, true)

private fun ringing(token: String, actions: Set<PublicAction> = PublicAction.entries.toSet()) =
    ambient.copy(mode = PublicMode.RINGING, ringing = PublicRinging(token, actions, 600))

private class ScriptedClient(initial: PublicStationState?) : PublicStationClient {
    override val state = MutableStateFlow(initial?.let { PublicSnapshot(it, false) })
    val calls = mutableListOf<String>()
    val answers = mutableListOf<CompletableDeferred<PublicActionResult>>()

    fun show(station: PublicStationState, mayRing: Boolean = false) {
        state.value = PublicSnapshot(station, mayRing)
    }

    override suspend fun stop(token: String) = record("stop:$token")

    override suspend fun snooze(token: String) = record("snooze:$token")

    private suspend fun record(call: String): PublicActionResult {
        calls += call
        val answer = CompletableDeferred<PublicActionResult>()
        answers += answer
        return answer.await()
    }
}
