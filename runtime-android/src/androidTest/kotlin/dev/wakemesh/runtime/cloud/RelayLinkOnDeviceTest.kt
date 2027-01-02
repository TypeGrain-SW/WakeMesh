package dev.wakemesh.runtime.cloud

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.wakemesh.channel.FrameOpener
import dev.wakemesh.channel.OpenResult
import dev.wakemesh.channel.cloud.CloudPosition
import dev.wakemesh.channel.cloud.CloudRoster
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.runtime.security.DELETE
import dev.wakemesh.runtime.security.GROUP
import dev.wakemesh.runtime.security.NOW
import dev.wakemesh.runtime.security.NodeKeyStore
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.security.PHONE
import dev.wakemesh.runtime.security.STATION
import dev.wakemesh.runtime.security.composition
import dev.wakemesh.runtime.security.sealedDelete
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.cert.CertificateException
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The network and the Keystore of Android with a deployed relay. Runs only with the instrumentation arguments
 * `relay` (its address) and `relayKey`.
 */
@RunWith(AndroidJUnit4::class)
class RelayLinkOnDeviceTest {
    private val arguments = InstrumentationRegistry.getArguments()
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "relay-test")
    private val phoneStore = store("phone")
    private val stationStore = store("station")
    private val route = UUID.randomUUID().toString()

    private fun store(name: String) = NodeKeyStore(File(directory, name), "wakemesh.test.relay.$name") { true }

    private class Sink : CloudSink {
        val frames = Channel<ByteArray>(Channel.UNLIMITED)

        @Volatile
        var position = CloudPosition()

        override fun position() = position

        override suspend fun save(frames: List<ByteArray>, position: CloudPosition, isLost: Boolean) {
            frames.forEach { this.frames.send(it) }
            this.position = position
        }
    }

    @Before
    fun clean() {
        // Without the values: a skipped test reports what it has compared.
        assumeTrue(arguments.getString("relay") != null && arguments.getString("relayKey") != null)
        delete()
    }

    @After
    fun delete() {
        phoneStore.delete()
        stationStore.delete()
        directory.deleteRecursively()
    }

    private fun link(id: String, keys: NodeKeys) = RelayLink(URI(arguments.getString("relay")), route, id, keys.signer)

    @Test
    fun framesComeOverALiveConnectionThatEndsWhenItIsCancelled() = runBlocking {
        val phone = phoneStore.create()
        val station = stationStore.create()
        val members = composition(phone, station)
        val sender = link(PHONE, phone)
        val roster = CloudRoster(route, GROUP, 1, PHONE, mapOf(PHONE to phone.signKey, STATION to station.signKey))
        sender.createGroup(checkNotNull(arguments.getString("relayKey")), roster.sign(phone.signer))

        val receiver = link(STATION, station)
        val sink = Sink()
        while (receiver.pull(sink)) {
            ensureActive()
        }
        val listening = launch(Dispatchers.Default) {
            try {
                receiver.listen(sink)
            } catch (e: IOException) {
                // So ends the read of a socket that was closed.
                if (isActive) throw e
            }
        }
        repeat(3) {
            sender.send(sealedDelete(phone, members), UUID.randomUUID().toString(), 60)
            val frame = withTimeout(20_000) { sink.frames.receive() }
            val opened = FrameOpener(STATION, station.hpke, WireCodec()).open(frame, members, NOW)
            assertEquals(DELETE, (opened as OpenResult.Accepted).message.payload)
            // The second one certainly comes over the open connection.
            delay(1_000)
        }
        assertTrue(listening.isActive)

        val start = SystemClock.elapsedRealtime()
        listening.cancelAndJoin()
        assertTrue(SystemClock.elapsedRealtime() - start < 5_000)
        assertEquals(3L, sink.position.cursor)
        sender.deleteGroup()
    }

    /** The name leads to a server with a valid certificate for other names. Nothing is sent before this check. */
    @Test
    fun aCertificateForAnotherNameIsRefused() = runBlocking {
        val keys = phoneStore.create()
        val link = RelayLink(URI("https://1.1.1.1.sslip.io"), route, PHONE, keys.signer)
        val failure = runCatching { link.pull(Sink()) }.exceptionOrNull()
        assertTrue("$failure", failure is IOException)
        val causes = generateSequence(failure) { it.cause }.toList()
        assertTrue("$causes", causes.any { it is SSLException || it is CertificateException })
    }
}
