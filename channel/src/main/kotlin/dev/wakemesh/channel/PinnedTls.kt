package dev.wakemesh.channel

import com.google.protobuf.ByteString
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** The node's `tls` key and a certificate that carries its public half. The key may be a Keystore handle. */
class TlsIdentity(val privateKey: PrivateKey, val certificate: X509Certificate)

/**
 * Decides by the public key alone: X.509 SubjectPublicKeyInfo, DER. Names, dates and issuers of a
 * certificate mean nothing here. Asked during and after every handshake, so an answer may change.
 */
fun interface PeerTrust {
    fun isTrusted(tlsKey: ByteString): Boolean
}

/** [tlsKey] is proven by the handshake. */
class PinnedConnection internal constructor(
    val socket: SSLSocket,
    val tlsKey: ByteString,
    /** Our own key in this connection. */
    val localKey: ByteString,
    private val plain: Socket,
) : Closeable {
    /** Ends every read and write at once and never blocks. */
    internal fun abort() = plain.closeQuietly()

    /**
     * Use this and not the `close` of [socket]: that one may wait for an answer of the peer, so a silent peer
     * would hold the thread. Also ends a read in another thread. Android counts it as network work, so never call
     * it on the main thread.
     */
    override fun close() {
        plain.closeQuietly()
        socket.closeQuietly()
    }
}

private fun Socket.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // Nothing more can be done with it.
    }
}

/**
 * TLS 1.3 with certificates on both sides and no certificate authority (ADR-004). The caller connects or
 * accepts a plain socket and gives it here before the first byte.
 *
 * @param handshakeTimeoutMs limit for the whole handshake, however slowly the peer sends
 */
class PinnedTls(
    identity: TlsIdentity,
    private val trust: PeerTrust,
    private val handshakeTimeoutMs: Long = 10_000,
) {
    private val localKey = ByteString.copyFrom(identity.certificate.publicKey.encoded)
    private val context = SSLContext.getInstance(PROTOCOL).apply {
        init(arrayOf(SingleKeyManager(identity)), arrayOf(PinnedTrustManager(trust)), null)
    }

    /** @throws IOException when the handshake fails or the peer is not trusted. The socket is closed then. */
    fun connect(plain: Socket): PinnedConnection = handshake(plain, isClient = true)

    /** @throws IOException when the handshake fails or the peer is not trusted. The socket is closed then. */
    fun accept(plain: Socket): PinnedConnection = handshake(plain, isClient = false)

    private fun handshake(plain: Socket, isClient: Boolean): PinnedConnection {
        try {
            // An address, never a name: a name would be sent in clear text.
            val socket = context.socketFactory
                .createSocket(plain, plain.inetAddress.hostAddress, plain.port, true) as SSLSocket
            socket.useClientMode = isClient
            if (!isClient) socket.needClientAuth = true
            socket.enabledProtocols = arrayOf(PROTOCOL)
            return Watchdog.limit(handshakeTimeoutMs, plain::closeQuietly, { SocketTimeoutException("TLS handshake") }) {
                socket.startHandshake()
                PinnedConnection(socket, trustedPeer(socket), localKey, plain)
            }
        } catch (e: IOException) {
            plain.closeQuietly()
            throw e
        } catch (e: RuntimeException) {
            // The Keystore and the platform TLS report some faults without a checked exception.
            plain.closeQuietly()
            throw IOException("TLS handshake failed", e)
        }
    }

    /** A resumed session does not ask the trust manager, so a revoked peer would come back with its ticket. */
    private fun trustedPeer(socket: SSLSocket): ByteString {
        val session = socket.session
        if (session.protocol != PROTOCOL) throw SSLPeerUnverifiedException("not $PROTOCOL")
        val key = session.peerCertificates.firstOrNull()?.publicKey?.encoded?.let(ByteString::copyFrom)
        if (key == null || !trust.isTrusted(key)) throw SSLPeerUnverifiedException("peer key is not trusted")
        return key
    }

    private companion object {
        const val PROTOCOL = "TLSv1.3"
    }
}

/**
 * Accepts a peer only by its key. Extended, because the JDK adds checks of names and algorithms of its
 * own to a plain X509TrustManager. The handshake itself proves that the peer owns the key.
 */
internal class PinnedTrustManager(private val trust: PeerTrust) : X509ExtendedTrustManager() {
    private fun check(chain: Array<out X509Certificate>?) {
        val key = chain?.firstOrNull()?.publicKey?.encoded ?: throw CertificateException("no peer key")
        if (!trust.isTrusted(ByteString.copyFrom(key))) throw CertificateException("peer key is not trusted")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)

    /** Nobody is asked for a certificate of a particular authority. */
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Offers the only key of the node, whatever the peer asks for. */
private class SingleKeyManager(private val identity: TlsIdentity) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
    override fun getCertificateChain(alias: String?) = arrayOf(identity.certificate)
    override fun getPrivateKey(alias: String?) = identity.privateKey

    private companion object {
        const val ALIAS = "tls"
    }
}
