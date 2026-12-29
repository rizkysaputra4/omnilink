package com.omnilink.android.crypto

import android.util.Base64
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.MessageDigest

/**
 * Opens notifications sealed by omnilink-proto `seal_notification`.
 *
 * The relay's notify hub has no authentication, so only a message that decrypts with the key
 * derived from our pairing token (and is bound to our room as associated data) is trusted.
 */
object NotificationCrypto {
    fun open(authToken: ByteArray, channel: String, sealed: String): ByteArray? {
        return try {
            val raw = Base64.decode(sealed, Base64.DEFAULT)
            if (raw.size < 12 + 16) return null

            val sha = MessageDigest.getInstance("SHA-256")
            sha.update("OMNILINK_NOTIFY_V1".toByteArray(Charsets.UTF_8))
            sha.update(authToken)
            val key = sha.digest()

            val cipher = ChaCha20Poly1305()
            cipher.init(
                false,
                AEADParameters(KeyParameter(key), 128, raw.copyOfRange(0, 12), channel.toByteArray(Charsets.UTF_8))
            )
            val out = ByteArray(cipher.getOutputSize(raw.size - 12))
            var len = cipher.processBytes(raw, 12, raw.size - 12, out, 0)
            len += cipher.doFinal(out, len)
            out.copyOf(len)
        } catch (_: Exception) {
            null
        }
    }
}
