package dev.wakemesh.runtime.pairing

import com.google.protobuf.ByteString
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.runtime.core.NodeCore
import dev.wakemesh.runtime.security.NodeKeys
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPairGenerator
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
