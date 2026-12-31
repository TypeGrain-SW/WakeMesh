package dev.wakemesh.channel

import com.google.protobuf.ByteString
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

internal const val PASSWORD = "test-only"

/** The JDK has no public API for certificates, so its own tool makes them. */
internal fun newKeyStore(vararg algorithm: String = arrayOf("-keyalg", "EC", "-groupname", "secp256r1")): KeyStore {
    val directory = Files.createTempDirectory("wakemesh-tls").toFile()
    try {
        val file = File(directory, "test.p12")
        val command = listOf(
            File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "tls",
            "-dname", "CN=ignored", "-storetype", "PKCS12", "-storepass", PASSWORD, "-keystore", file.path,
        ) + algorithm
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD.toCharArray()) } }
    } finally {
        directory.deleteRecursively()
    }
}

internal val KeyStore.identity
    get() = TlsIdentity(getKey("tls", PASSWORD.toCharArray()) as PrivateKey, getCertificate("tls") as X509Certificate)

internal val TlsIdentity.key: ByteString get() = ByteString.copyFrom(certificate.publicKey.encoded)
