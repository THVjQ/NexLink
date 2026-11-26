package com.nexlink.app.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The private store's data key.
 *
 * A random 256-bit AES key encrypts every message, attachment and log line. That key is itself
 * stored only in wrapped form: encrypted by a second key that lives in Android's Keystore, which
 * never leaves secure hardware and can't be copied out of the phone, read by another app or
 * included in a backup. A copy of NexLink's files on its own is therefore unreadable.
 *
 * The unwrapped data key is kept in memory for speed (one Keystore round-trip per process, rather
 * than one per message — thousands of Keystore calls would make the inbox take seconds to open).
 */
object VaultKey {

    private const val KS_ALIAS  = "nexlink_vault_wrap_v1"
    private const val FILE_NAME = "vault.key"
    private const val IV_LEN    = 12
    private const val TAG_BITS  = 128

    @Volatile private var dataKey: SecretKey? = null
    private val rng = SecureRandom()
    // Cipher.getInstance does a provider lookup each call — measurable when opening a chat
    // decrypts hundreds of rows. A Cipher isn't thread-safe, so keep one per thread.
    private val gcm = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }

    private fun keyFile(ctx: Context) = File(ctx.noBackupFilesDir, FILE_NAME)

    /** Test hook: a plain in-memory key so JVM tests can run the store without the Keystore. */
    @androidx.annotation.VisibleForTesting internal var testKey: SecretKey? = null

    fun key(ctx: Context): SecretKey {
        testKey?.let { return it }
        dataKey?.let { return it }
        synchronized(this) {
            dataKey?.let { return it }
            val f = keyFile(ctx)
            val k = if (f.exists()) unwrap(f.readBytes()) else create(ctx, f)
            dataKey = k
            return k
        }
    }

    /** True once a data key exists on this phone (the store has been set up). */
    fun exists(ctx: Context) = keyFile(ctx).exists()

    private fun create(ctx: Context, f: File): SecretKey {
        val raw = ByteArray(32).also { rng.nextBytes(it) }
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        tmp.writeBytes(wrap(raw))
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        return SecretKeySpec(raw, "AES")
    }

    private fun wrappingKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KS_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KS_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return gen.generateKey()
    }

    private fun wrap(raw: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrappingKey())     // Keystore picks the IV
        return c.iv + c.doFinal(raw)
    }

    private fun unwrap(blob: ByteArray): SecretKey {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(TAG_BITS, blob, 0, IV_LEN))
        return SecretKeySpec(c.doFinal(blob, IV_LEN, blob.size - IV_LEN), "AES")
    }

    // ── Sealing ───────────────────────────────────────────────────────────────

    /** Encrypts [plain] with the data key. Output: 12-byte IV ‖ ciphertext ‖ tag. */
    fun seal(ctx: Context, plain: ByteArray, aad: ByteArray? = null): ByteArray {
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val c = gcm.get()!!
        c.init(Cipher.ENCRYPT_MODE, key(ctx), GCMParameterSpec(TAG_BITS, iv))
        aad?.let { c.updateAAD(it) }
        return iv + c.doFinal(plain)
    }

    fun open(ctx: Context, blob: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = gcm.get()!!
        c.init(Cipher.DECRYPT_MODE, key(ctx), GCMParameterSpec(TAG_BITS, blob, 0, IV_LEN))
        aad?.let { c.updateAAD(it) }
        return c.doFinal(blob, IV_LEN, blob.size - IV_LEN)
    }

    fun sealString(ctx: Context, s: String, aad: ByteArray? = null) = seal(ctx, s.toByteArray(Charsets.UTF_8), aad)
    fun openString(ctx: Context, b: ByteArray, aad: ByteArray? = null) = String(open(ctx, b, aad), Charsets.UTF_8)
}
