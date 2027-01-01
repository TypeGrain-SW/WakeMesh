package dev.wakemesh.runtime.security

import com.google.protobuf.ByteString
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.storage.StorageException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** Identity of this node, see ADR-004. The private keys `tls` and `sign` never leave the Android Keystore. */
class NodeKeys internal constructor(
    /** Its private key is only a handle for the TLS stack. */
    val tls: TlsIdentity,
    val signKey: ByteString,
    val signer: FrameSigner,
    val hpke: HpkeKeys,
    /** While the signing key is being replaced, all that are here, by their public key (ADR-007). */
    private val signers: Map<ByteString, FrameSigner> = mapOf(signKey to signer),
) {
    /** A replaced signing key is still here, or one that never came into use. */
    val hasSpareSignKey: Boolean get() = signers.size > 1

    /** X.509 SubjectPublicKeyInfo, DER. Goes into `Member.tls_key`. */
    val tlsPublicKey: ByteString get() = ByteString.copyFrom(tls.certificate.publicKey.encoded)

    /**
     * The same node with the signing key that [composition] names for it. While there are two keys, nothing else tells
     * which one the others expect, so a member always asks here. Null when that key is not here.
     */
    fun signingIn(composition: VerifiedMembership, deviceId: String): NodeKeys? =
        composition.document.membersList.firstOrNull { it.deviceId == deviceId }?.let { signingWith(it.signKey) }

    /** The same node with the signing key [key], or null when it is not here. */
    fun signingWith(key: ByteString): NodeKeys? = signers[key]?.let { NodeKeys(tls, key, it, hpke, signers) }

    override fun toString(): String = "NodeKeys"
}

/** Where the owner replaces its signing key (ADR-007). */
interface SignKeys {
    /**
     * Makes another signing key next to [current], the one in the composition. It is in use only when a composition
     * with it is in force. A key from an earlier attempt is lost, so nobody may need the previous one any more.
     *
     * @return the keys with the new one
     * @throws StorageException, [GeneralSecurityException] or [ProviderException], and [current] still works then
     */
    fun addSignKey(current: ByteString): NodeKeys

    /** Forgets every signing key but [current]. @throws StorageException when [current] is not here */
    fun keepSignKey(current: ByteString)

    /** A node that cannot replace its key. */
    object None : SignKeys {
        override fun addSignKey(current: ByteString): NodeKeys = throw StorageException("No keys")

        override fun keepSignKey(current: ByteString): Unit = throw StorageException("No keys")
    }
}

sealed interface NodeKeysState {
    data class Ready(val keys: NodeKeys) : NodeKeysState

    /** Before the first unlock nobody can tell whether the keys exist. Ask again after it. */
    data object Locked : NodeKeysState

    /** This node has never been paired. */
    data object Missing : NodeKeysState

    /**
     * The keys existed and cannot be used. New ones are a new identity, so only a new pairing may make
     * them: a silent replacement would look to the peers like another device.
     */
    data class Unusable(val cause: Exception) : NodeKeysState
}
