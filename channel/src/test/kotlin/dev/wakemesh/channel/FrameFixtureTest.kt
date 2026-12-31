package dev.wakemesh.channel

import com.google.protobuf.ByteString
import dev.wakemesh.protocol.EpochCheck
import dev.wakemesh.protocol.MembershipResult
import dev.wakemesh.protocol.MembershipTrust
import dev.wakemesh.protocol.VerifiedMembership
import dev.wakemesh.protocol.WireCodec
import dev.wakemesh.protocol.v1.Membership
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.util.Properties

/** A frame made by an earlier build must stay readable. */
class FrameFixtureTest {
    private val fixture = Properties().apply {
        FrameFixtureTest::class.java.getResourceAsStream("/fixtures/channel/frame-v1.properties").use(::load)
    }

    private fun bytes(name: String) = hex(fixture.getProperty(name))

    @Test
    fun `the committed frame is opened`() {
        val trust = MembershipTrust(
            fixture.getProperty("group"),
            fixture.getProperty("owner"),
            ByteString.copyFrom(bytes("ownerSignKey")),
        )
        val verified = VerifiedMembership.verify(Membership.parseFrom(bytes("membership")), trust, EcdsaP256Verifier)
        val members = assertInstanceOf(MembershipResult.Verified::class.java, verified).membership
        val keys = hpkeKeys(bytes("testOnlyHpkePublic"), bytes("testOnlyHpkePrivate"))
        val opened = FrameOpener(fixture.getProperty("recipient"), keys, WireCodec())
            .open(bytes("frame"), members, fixture.getProperty("nowUtcMs").toLong())
        val message = assertInstanceOf(OpenResult.Opened::class.java, opened)
        assertEquals(delete, message.message.payload)
        assertEquals(EpochCheck.CURRENT, message.epoch)
    }
}
