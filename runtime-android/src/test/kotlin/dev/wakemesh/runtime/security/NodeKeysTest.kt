package dev.wakemesh.runtime.security

import com.google.protobuf.ByteString
import dev.wakemesh.channel.EcdsaP256Verifier
import dev.wakemesh.channel.identity
import dev.wakemesh.channel.newKeyStore
import dev.wakemesh.channel.pairing.GroupOwner
import dev.wakemesh.channel.pairing.NodeIdentity
import dev.wakemesh.protocol.DeviceRole
import dev.wakemesh.runtime.pairing.testKeys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val GROUP_ID = "10000000-0000-4000-8000-000000000001"
private const val OWNER_ID = "20000000-0000-4000-8000-000000000001"
private const val STATION_ID = "20000000-0000-4000-8000-000000000002"

class NodeKeysTest {
    private val old = testKeys(newKeyStore().identity)
    private val new = testKeys(old.tls)
    private val both = NodeKeys(old.tls, old.signKey, old.signer, old.hpke, mapOf(old.signKey to old.signer, new.signKey to new.signer))

    private fun NodeKeys.identityOf(id: String) = NodeIdentity(id, tlsPublicKey, signKey, hpke.publicKey)

    @Test
    fun `the composition says which signing key is in use`() {
        val station = testKeys(newKeyStore().identity).identityOf(STATION_ID).asMember(DeviceRole.BEDROOM)
        val owner = GroupOwner(both.identityOf(OWNER_ID), both.signer)
        val before = owner.found(GROUP_ID, 2, station)
        val after = owner.replaceSignKey(before, new.signKey)

        assertEquals(old.signKey, both.signingIn(before, OWNER_ID)?.signKey)
        val renewed = checkNotNull(both.signingIn(after, OWNER_ID))
        assertEquals(new.signKey, renewed.signKey)
        val message = byteArrayOf(1, 2)
        assertTrue(EcdsaP256Verifier.verify(new.signKey, message, ByteString.copyFrom(renewed.signer.sign(message))))
        // The choice is not final: a device that lags still needs the old one.
        assertEquals(old.signKey, renewed.signingIn(before, OWNER_ID)?.signKey)

        assertNull(old.signingIn(after, OWNER_ID))
        assertNull(both.signingIn(after, STATION_ID))
        assertNull(both.signingIn(after, "20000000-0000-4000-8000-000000000003"))
    }
}
