package dev.wakemesh.runtime.security

import java.security.SecureRandom
import java.util.Base64

/** Time since boot including sleep, for example `SystemClock.elapsedRealtime()`. */
fun interface MonotonicClock {
    fun nowMs(): Long
}

/** Produces unpredictable values that are never repeated and carry no information. */
fun interface TokenSource {
    fun next(): String
}

class SecureTokenSource(private val random: SecureRandom = SecureRandom()) : TokenSource {
    override fun next(): String {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private companion object {
        const val TOKEN_BYTES = 16
    }
}
