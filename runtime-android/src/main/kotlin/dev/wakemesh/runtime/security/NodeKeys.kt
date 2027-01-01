package dev.wakemesh.runtime.security

import com.google.protobuf.ByteString
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.protocol.VerifiedMembership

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
