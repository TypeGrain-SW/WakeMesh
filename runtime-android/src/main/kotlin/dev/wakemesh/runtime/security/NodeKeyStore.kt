package dev.wakemesh.runtime.security

import android.content.Context
import android.os.UserManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.protobuf.ByteString
import dev.wakemesh.channel.FrameSigner
import dev.wakemesh.channel.HpkeKeys
import dev.wakemesh.channel.KeyWrapper
import dev.wakemesh.channel.TlsIdentity
import dev.wakemesh.runtime.storage.DurableFile
import dev.wakemesh.runtime.storage.FileContent
import dev.wakemesh.runtime.storage.StorageException
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val PROVIDER = "AndroidKeyStore"

/** Two places for a signing key. The second one is in use only after a replacement (ADR-007). */
private val SIGN = listOf("sign", "sign2")

/** The aliases belong to the whole process, not to one object. */
private val LOCK = Any()

/**
 * Creates and loads the keys of this node. Keystore calls are slow: do not use it on the main thread.
 * The keys are in the credential encrypted storage, so before the first unlock there is only [NodeKeysState.Locked].
 *
 * No key asks for a person or an unlocked device: a station sends Stop from its lock screen.
 */
class NodeKeyStore(directory: File, private val prefix: String, private val isUnlocked: () -> Boolean) {
    constructor(context: Context) : this(
        File(context.noBackupFilesDir, "node-keys"),
        "wakemesh.node",
        context.getSystemService(UserManager::class.java)::isUserUnlocked,
    )

    // Written last and deleted first, so an interrupted creation reads as Missing.
    private val hpkeFile = DurableFile(directory, "hpke", encode = { it: ByteArray -> it }, decode = { it })
    private val keystore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    fun load(): NodeKeysState = synchronized(LOCK) {
        // A file in the locked storage looks as if it did not exist.
        if (isUnlocked()) read() else NodeKeysState.Locked
    }

    /** The keys of a node that is a member already. @throws StorageException when they cannot be used */
    fun require(): NodeKeys = when (val state = load()) {
        is NodeKeysState.Ready -> state.keys
        NodeKeysState.Locked -> throw StorageException("The keys are locked")
        NodeKeysState.Missing -> throw StorageException("The keys of this member are lost")
        is NodeKeysState.Unusable -> throw StorageException("The keys of this member are unusable", state.cause)
    }

    private fun read(): NodeKeysState = when (val stored = hpkeFile.read()) {
        FileContent.Missing -> NodeKeysState.Missing
        is FileContent.Corrupt -> NodeKeysState.Unusable(stored.cause)
        is FileContent.Valid -> try {
            val identity = identity()
            NodeKeysState.Ready(identity.with(identity.unwrap(stored.value)))
        } catch (e: GeneralSecurityException) {
            NodeKeysState.Unusable(e)
        } catch (e: ProviderException) {
            NodeKeysState.Unusable(e)
        }
    }

    /**
     * Makes the identity of a node that has none.
     *
     * @throws IllegalStateException when there is one, also an unusable one. [delete] it first, and only when
     * the owner gives up the group: on the phone that ends the right to change it.
     * @throws GeneralSecurityException, [ProviderException] or [StorageException], then [load] gives Missing.
     * Before the first unlock nothing changes and it throws a [StorageException].
     */
    fun create(): NodeKeys = synchronized(LOCK) {
        val state = load()
        check(state == NodeKeysState.Missing || state == NodeKeysState.Locked) { "the node has an identity" }
        // Removes the rest of an interrupted creation.
        delete()
        generateSigning("tls") { setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256) }
        generateSign(SIGN.first())
        generateWrapping()
        val identity = identity()
        val hpke = HpkeKeys.generate()
        hpkeFile.write(hpke.wrapped(wrapper(), checkNotNull(identity.firstBinding)))
        identity.with(hpke)
    }

    /**
     * Makes another signing key next to [current], the one in the composition. It is in use only when a composition
     * with it is in force. A key from an earlier attempt is lost, so nobody may need the previous one any more.
     *
     * @return the keys with the new one
     * @throws StorageException, [GeneralSecurityException] or [ProviderException], and [current] still works then
     */
    fun addSignKey(current: ByteString): NodeKeys = synchronized(LOCK) {
        val keys = require()
        val used = placeOf(current)
        // From now on the file does not depend on a signing key, so the old one can go later. Twice: the previous
        // version stays as a fallback and has to open without that key too.
        repeat(2) { hpkeFile.write(keys.hpke.wrapped(wrapper(), identity().binding)) }
        val free = SIGN.first { it != used }
        deleteKey(free)
        generateSign(free)
        val added = publicKey(free)
        require().signingWith(added) ?: throw GeneralSecurityException("the new key is missing")
    }

    /** Forgets every signing key but [current]. @throws StorageException when [current] is not here */
    fun keepSignKey(current: ByteString): Unit = synchronized(LOCK) {
        require()
        val used = placeOf(current)
        SIGN.filter { it != used }.forEach(::deleteKey)
    }

    private fun placeOf(signKey: ByteString): String =
        signPlaces().firstOrNull { publicKey(it) == signKey } ?: throw StorageException("The signing key is not here")

    private fun signPlaces() = SIGN.filter { keystore.containsAlias(alias(it)) }

    /** @throws StorageException before the first unlock, nothing is deleted then. */
    fun delete(): Unit = synchronized(LOCK) {
        if (!isUnlocked()) throw StorageException("The storage is locked")
        hpkeFile.delete()
        (SIGN + "tls" + "wrap").forEach(::deleteKey)
    }

    private fun deleteKey(name: String) {
        if (keystore.containsAlias(alias(name))) keystore.deleteEntry(alias(name))
    }

    private fun alias(name: String) = "$prefix.$name"

    private fun generateSign(name: String) = generateSigning(name) { setDigests(KeyProperties.DIGEST_SHA256) }

    // TLS hashes the handshake itself and asks the Keystore to sign the result as it is (DIGEST_NONE).
    private fun generateSigning(name: String, allowDigests: KeyGenParameterSpec.Builder.() -> KeyGenParameterSpec.Builder) {
        val spec = KeyGenParameterSpec.Builder(alias(name), KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .allowDigests()
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply { initialize(spec) }.generateKeyPair()
    }

    private fun generateWrapping() {
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(alias("wrap"), purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private fun identity() = Identity(
        tls = TlsIdentity(key("tls"), certificate("tls")),
        signKeys = signPlaces().associate { publicKey(it) to key<PrivateKey>(it) }
            .ifEmpty { throw GeneralSecurityException("key sign is missing") },
        firstSign = SIGN.first().takeIf { it in signPlaces() }?.let(::publicKey),
    )

    /** The file of a node whose signing key was never replaced is bound to that key too. */
    private fun Identity.unwrap(stored: ByteArray): HpkeKeys {
        val first = firstBinding ?: return HpkeKeys.unwrap(stored, wrapper(), binding)
        return try {
            HpkeKeys.unwrap(stored, wrapper(), first)
        } catch (_: GeneralSecurityException) {
            HpkeKeys.unwrap(stored, wrapper(), binding)
        }
    }

    private fun publicKey(name: String): ByteString = ByteString.copyFrom(certificate(name).publicKey.encoded)

    private inline fun <reified K> key(name: String): K =
        keystore.getKey(alias(name), null) as? K ?: throw GeneralSecurityException("key $name is missing")

    private fun certificate(name: String): X509Certificate =
        keystore.getCertificate(alias(name)) as? X509Certificate
            ?: throw GeneralSecurityException("certificate $name is missing")

    private fun wrapper() = KeystoreWrapper(key("wrap"))
}

private class Identity(
    val tls: TlsIdentity,
    /** By their public keys. Not empty. */
    val signKeys: Map<ByteString, PrivateKey>,
    firstSign: ByteString?,
) {
    private val tlsPublic = tls.certificate.publicKey.encoded

    /** Keys of two different creations must not be mixed. All parts have a fixed length. */
    val binding: ByteArray = "WakeMesh/node-keys/2".encodeToByteArray() + 0 + tlsPublic

    /** As the identity was created, before any replacement of the signing key. Null when that key is gone. */
    val firstBinding: ByteArray? =
        firstSign?.let { "WakeMesh/node-keys/1".encodeToByteArray() + 0 + tlsPublic + it.toByteArray() }

    /** While there are two signing keys, only the composition knows which one is in use. */
    fun with(hpke: HpkeKeys): NodeKeys {
        val signers = signKeys.mapValues { (_, key) -> signer(key) }
        val (signKey, signer) = signers.entries.first()
        return NodeKeys(tls, signKey, signer, hpke, signers)
    }

    private fun signer(key: PrivateKey) = FrameSigner { message ->
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(message)
            sign()
        }
    }
}

/** AES-256-GCM in the Keystore, `iv(12) | ciphertext`. The Keystore chooses the IV. */
private class KeystoreWrapper(private val key: SecretKey) : KeyWrapper {
    override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray = cipher().run {
        init(Cipher.ENCRYPT_MODE, key)
        check(iv.size == IV_BYTES) { "unexpected IV size" }
        updateAAD(associatedData)
        iv + doFinal(plaintext)
    }

    override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray {
        if (wrapped.size <= IV_BYTES) throw AEADBadTagException("wrapped key is too short")
        return cipher().run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, wrapped, 0, IV_BYTES))
            updateAAD(associatedData)
            doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
        }
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    private companion object {
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
