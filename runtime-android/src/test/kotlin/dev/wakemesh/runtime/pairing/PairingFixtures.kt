package dev.wakemesh.runtime.pairing

import com.google.protobuf.ByteString
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeCore
import dev.wakemesh.runtime.security.NodeKeys
import dev.wakemesh.runtime.security.SignKeys
import dev.wakemesh.runtime.storage.StorageException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID

fun testKeys(tls: TlsIdentity, beforeSigning: () -> Unit = {}): NodeKeys {
    val sign = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    return NodeKeys(
        tls = tls,
        signKey = ByteString.copyFrom(sign.public.encoded),
        signer = { message ->
            beforeSigning()
            Signature.getInstance("SHA256withECDSA").run {
                initSign(sign.private)
                update(message)
                sign()
            }
        },
        hpke = HpkeKeys.generate(),
    )
}

/** Two places for a signing key, as in the Keystore. The one that was made first comes first. */
class TestSignKeys(first: NodeKeys) : SignKeys {
    private val signers = linkedMapOf(first.signKey to first.signer)
    private val base = first
    var isBroken = false
    var refusesToSign = false
    val keys: NodeKeys get() = signers.entries.first().let { (key, signer) -> NodeKeys(base.tls, key, guarded(signer), base.hpke, signers.mapValues { guarded(it.value) }) }
    val count get() = signers.size

    private fun guarded(signer: FrameSigner) = FrameSigner { if (refusesToSign) throw ProviderException("key store") else signer.sign(it) }

    override fun addSignKey(current: ByteString): NodeKeys {
        keepSignKey(current)
        val added = testKeys(base.tls)
        signers[added.signKey] = added.signer
        return checkNotNull(keys.signingWith(added.signKey))
    }

    override fun keepSignKey(current: ByteString) {
        if (isBroken || current !in signers) throw StorageException("the key store refuses")
        signers.keys.retainAll(setOf(current))
    }
}

private val loopbackKeys by lazy { testKeys(newKeyStore().identity) }

/** Real node, network of the test computer only. */
class LoopbackHost(private val core: NodeCore, private val clock: () -> Long) : PairingHost {
    override val model = "Test"
    override val mayUseNetwork = true

    override suspend fun nodeGroup() = core.nodeGroup()

    override suspend fun changeGroup(membership: VerifiedMembership, trust: MembershipTrust) =
        core.changeGroup(membership, trust)

    override fun rememberAddress(groupId: String, deviceId: String, address: InetAddress) = Unit

    override fun keys(mayReplace: Boolean) = loopbackKeys

    override fun localAddress(): InetAddress = InetAddress.getLoopbackAddress()

    override fun bindToLocalNetwork(socket: Socket, target: InetAddress) = Unit

    override fun monotonicMs() = clock()

    override fun utcMs() = clock()

    override fun newId() = UUID.randomUUID().toString()
}
