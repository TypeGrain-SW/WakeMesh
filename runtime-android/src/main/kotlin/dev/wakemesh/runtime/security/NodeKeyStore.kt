package dev.wakemesh.runtime.security

import android.content.Context
import android.os.UserManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.protobuf.ByteString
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
            NodeKeysState.Ready(identity.with(HpkeKeys.unwrap(stored.value, wrapper(), identity.binding)))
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
        generateSigning("sign") { setDigests(KeyProperties.DIGEST_SHA256) }
        generateWrapping()
        val identity = identity()
        val hpke = HpkeKeys.generate()
        hpkeFile.write(hpke.wrapped(wrapper(), identity.binding))
        identity.with(hpke)
    }

    /** @throws StorageException before the first unlock, nothing is deleted then. */
    fun delete(): Unit = synchronized(LOCK) {
        if (!isUnlocked()) throw StorageException("The storage is locked")
        hpkeFile.delete()
        listOf("tls", "sign", "wrap").map(::alias).filter(keystore::containsAlias).forEach(keystore::deleteEntry)
    }

    private fun alias(name: String) = "$prefix.$name"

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
        signKey = key("sign"),
        signPublic = ByteString.copyFrom(certificate("sign").publicKey.encoded),
    )

    private inline fun <reified K> key(name: String): K =
        keystore.getKey(alias(name), null) as? K ?: throw GeneralSecurityException("key $name is missing")

    private fun certificate(name: String): X509Certificate =
        keystore.getCertificate(alias(name)) as? X509Certificate
            ?: throw GeneralSecurityException("certificate $name is missing")

    private fun wrapper() = KeystoreWrapper(key("wrap"))
}

private class Identity(
    val tls: TlsIdentity,
    val signKey: PrivateKey,
    val signPublic: ByteString,
) {
    /** Keys of two different creations must not be mixed. Both parts have a fixed length. */
    val binding: ByteArray = "WakeMesh/node-keys/1".encodeToByteArray() + 0 +
        tls.certificate.publicKey.encoded + signPublic.toByteArray()

    fun with(hpke: HpkeKeys) = NodeKeys(
        tls = tls,
        signKey = signPublic,
        signer = { message ->
            Signature.getInstance("SHA256withECDSA").run {
                initSign(signKey)
                update(message)
                sign()
            }
        },
        hpke = hpke,
    )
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
