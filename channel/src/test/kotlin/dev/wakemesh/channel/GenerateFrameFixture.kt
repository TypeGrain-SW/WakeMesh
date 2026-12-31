package dev.wakemesh.channel

import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.hybrid.HpkePrivateKey
import java.io.File

private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

/** Writes one frame with throwaway keys. The keys protect nothing and must never be used in the app. */
fun main(args: Array<String>) {
    val members = composition()
    val private = office.hpke.keyset.primary.key as HpkePrivateKey
    val values = listOf(
        "group" to GROUP,
        "owner" to phone.id,
        "ownerSignKey" to phone.signKey.toByteArray().toHex(),
        "membership" to members.message.toByteArray().toHex(),
        "recipient" to office.id,
        "testOnlyHpkePublic" to office.hpke.publicKey.toByteArray().toHex(),
        "testOnlyHpkePrivate" to private.privateKeyBytes.toByteArray(InsecureSecretKeyAccess.get()).toHex(),
        "nowUtcMs" to NOW.toString(),
        "frame" to seal().frame().toHex(),
    )
    val text = values.joinToString("\n", "# Throwaway test keys. Made by :channel:generateFixtures.\n", "\n") { (name, value) ->
        "$name=$value"
    }
    File(args.single()).writeText(text)
}
