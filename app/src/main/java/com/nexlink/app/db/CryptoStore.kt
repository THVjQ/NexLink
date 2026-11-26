package com.nexlink.app.db

import android.content.Context
import android.util.Base64
import com.nexlink.app.crypto.Ratchet
import java.security.*
import java.security.spec.*
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * NexLink↔NexLink encryption: identity keys, key exchange, sessions and the per-message ratchet.
 *
 * Storage is EncryptedSharedPreferences (see SecurePrefs) — keys, phone numbers and session
 * state are all encrypted with a Keystore-held key and excluded from backups.
 *
 * Identity
 *   v1 (≤ 2.6.x) derived the identity key from ANDROID_ID, which anyone able to read that value
 *   could recreate. From 2.7.0 a new identity is drawn from SecureRandom, once the private store
 *   holds a decrypted copy of every old message (so nothing becomes unreadable). Existing chats
 *   are moved over by sending each contact the new key ([rotateIdentityIfNeeded]); the old session
 *   key is kept for [LEGACY_TTL_MS] only to open messages that were already in flight.
 *
 * Wire formats (all sent as plain SMS)
 *   Key exchange : [NXKEY1:<b64 X.509 pubkey>][NXV2:<b64 nonce>][NXREKEY]
 *                  The two trailing tags are optional and invisible to older versions, which read
 *                  only up to the first "]".  NXV2 = "I can do per-message keys"; NXREKEY = "my key
 *                  changed, please answer even if you started this chat".
 *   v1 message   : [NXMSG1:<b64 IV>:<b64 AES-GCM ct>]  — one static key per chat
 *   v2 message   : [NX2:<b64 header ‖ ct>]             — see Ratchet
 */
object CryptoStore {

    private const val PREFS = "nx_crypto_v1"

    private const val KEY_MY_PRIV  = "my_priv"     // v1 identity (ANDROID_ID-derived)
    private const val KEY_MY_PUB   = "my_pub"
    private const val KEY_ID2_PRIV = "id2_priv"    // v2 identity (random)
    private const val KEY_ID2_PUB  = "id2_pub"
    private const val KEY_ROTATED  = "rotated_v2"

    private const val PFX_SESSION      = "sess_"
    private const val PFX_LEGACY       = "legacy_sess_"
    private const val PFX_LEGACY_AT    = "legacy_at_"
    private const val PFX_PEER         = "peer_"
    private const val PFX_V2           = "v2_"
    private const val PFX_NONCE_MINE   = "nonce_mine_"
    private const val PFX_NONCE_PEER   = "nonce_peer_"
    private const val PFX_RATCHET      = "ratchet_"
    private const val PFX_VERIFIED     = "verified_"
    private const val PFX_KEY_CHANGED  = "keychg_"
    private const val PFX_REKEY        = "rekey_pending_"
    private const val PFX_SENT         = "sent_"
    // Set once we KNOW the peer has our public key (bidirectional confirmation).
    private const val PFX_READY        = "ready_"
    // Set when WE sent the first key exchange unprompted (we are the initiator).
    private const val PFX_INITIATED_TO = "init_"

    private const val LEGACY_TTL_MS = 7 * 86_400_000L

    private val rng = SecureRandom()

    // Test hooks: lets a JVM test run two "phones" through the real handshake code without
    // Android's Keystore. Never set in the app.
    @androidx.annotation.VisibleForTesting internal var testPrefs: android.content.SharedPreferences? = null
    @androidx.annotation.VisibleForTesting internal var testVaultActive: Boolean? = null
    @androidx.annotation.VisibleForTesting internal var testEncryption: Boolean? = null

    private fun vaultActive(ctx: Context) = testVaultActive ?: com.nexlink.app.vault.Vault.isActive(ctx)
    private fun encryptionOn(ctx: Context) = testEncryption ?: NotificationPrefs.isEncryptionEnabled(ctx)

    // ── Identity ──────────────────────────────────────────────────────────────

    private fun rotated(ctx: Context) = prefs(ctx).getBoolean(KEY_ROTATED, false)

    fun getPublicKeyBytes(ctx: Context): ByteArray {
        val p = prefs(ctx)
        if (rotated(ctx)) return b64dec(p.getString(KEY_ID2_PUB, null)!!)
        p.getString(KEY_MY_PUB, null)?.let { return b64dec(it) }
        return generateLegacy(ctx)
    }

    private fun myPrivateKey(ctx: Context): PrivateKey {
        val p = prefs(ctx)
        val b64 = if (rotated(ctx)) p.getString(KEY_ID2_PRIV, null)!!
                  else p.getString(KEY_MY_PRIV, null) ?: run { generateLegacy(ctx); p.getString(KEY_MY_PRIV, null)!! }
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(b64dec(b64)))
    }

    /**
     * First key for an install that has never had one, before the private store is ready.
     * Random — the ANDROID_ID derivation is gone; reinstalls re-key through the normal exchange.
     */
    private fun generateLegacy(ctx: Context): ByteArray {
        val kp = Ratchet.newKeyPair()
        prefs(ctx).edit()
            .putString(KEY_MY_PRIV, b64enc(kp.private.encoded))
            .putString(KEY_MY_PUB,  b64enc(kp.public.encoded))
            .commit()
        return kp.public.encoded
    }

    /**
     * Replaces the old ANDROID_ID-derived identity with a random one, once.
     *
     * Runs only after the private store is active, because that is what guarantees every old
     * encrypted message has already been decrypted and saved. Each contact with an existing chat
     * is sent the new key (with [NXREKEY] so newer versions always reply); until they do, messages
     * to them keep using the old session so nothing goes out unencrypted.
     */
    fun rotateIdentityIfNeeded(ctx: Context, send: (address: String, wire: String) -> Unit) {
        val contacts: List<String>
        synchronized(this) {
            if (rotated(ctx) || !vaultActive(ctx)) return
            val p = prefs(ctx)
            contacts = p.all.keys.filter { it.startsWith(PFX_SESSION) }.map { it.removePrefix(PFX_SESSION) }
            val kp = Ratchet.newKeyPair()
            val now = System.currentTimeMillis()
            p.edit().apply {
                putString(KEY_ID2_PRIV, b64enc(kp.private.encoded))
                putString(KEY_ID2_PUB,  b64enc(kp.public.encoded))
                putBoolean(KEY_ROTATED, true)
                for (c in contacts) {
                    p.getString(PFX_SESSION + c, null)?.let { putString(PFX_LEGACY + c, it) }
                    putLong(PFX_LEGACY_AT + c, now)
                    putBoolean(PFX_REKEY + c, true)
                    putBoolean(PFX_INITIATED_TO + c, true)
                    remove(PFX_RATCHET + c)
                }
                // The old identity is no longer used for anything; don't keep it around.
                remove(KEY_MY_PRIV); remove(KEY_MY_PUB)
            }.commit()
        }
        DebugLog.log(ctx, DebugLog.CAT_CRYPTO, "identity",
            "New random identity key created · re-keying ${contacts.size} chat(s)")
        for (c in contacts) send(c, buildKeyExchange(ctx, c, rekey = true))
    }

    // ── Key exchange ──────────────────────────────────────────────────────────

    /** Builds this phone's key-exchange text for [address] and remembers the nonce in it. */
    fun buildKeyExchange(ctx: Context, address: String, rekey: Boolean = false): String {
        val sb = StringBuilder("[NXKEY1:${b64enc(getPublicKeyBytes(ctx))}]")
        // Only offer per-message keys once the private store is on: v2 messages can't be decrypted
        // a second time later, so they must be saved decrypted the moment they arrive.
        if (vaultActive(ctx)) {
            val nonce = ByteArray(16).also { rng.nextBytes(it) }
            prefs(ctx).edit().putString(PFX_NONCE_MINE + norm(address), b64enc(nonce)).commit()
            sb.append("[NXV2:${b64enc(nonce)}]")
        }
        if (rekey) sb.append("[NXREKEY]")
        return sb.toString()
    }

    fun parseKeyExchange(msg: String): ByteArray? {
        if (!isKeyExchange(msg)) return null
        val start = msg.indexOf("[NXKEY1:")
        val end   = msg.indexOf("]", start + 8)
        if (start < 0 || end < 0) return null
        return try { b64dec(msg.substring(start + 8, end)) } catch (_: Exception) { null }
    }

    private fun tag(msg: String, name: String): String? {
        val start = msg.indexOf("[$name:")
        if (start < 0) return null
        val end = msg.indexOf("]", start)
        return if (end < 0) null else msg.substring(start + name.length + 2, end)
    }

    fun isKeyExchange(msg: String) = msg.contains("[NXKEY1:")

    /**
     * Handles an incoming key exchange. Returns true if this phone should answer with its own key:
     * the caller then sends [buildKeyExchange] and calls [afterReplySent].
     */
    fun handleKeyExchange(ctx: Context, address: String, msg: String): Boolean = synchronized(this) {
        val peerPub = parseKeyExchange(msg) ?: return false
        val a = norm(address)
        val p = prefs(ctx)
        val peerNonce = tag(msg, "NXV2")
        val rekeyRequest = msg.contains("[NXREKEY]")
        val wePending = p.getBoolean(PFX_REKEY + a, false)
        // Was this chat already working before this key arrived? Read before anything below
        // resets the session state.
        val wasReady = isSessionReady(ctx, address)

        // The same key exchange delivered twice (carriers sometimes duplicate an SMS): already
        // handled. Acting on it again would throw away the working per-message keys.
        if (p.getString(PFX_PEER + a, null) == b64enc(peerPub) && peerNonce != null &&
            p.getString(PFX_NONCE_PEER + a, null) == peerNonce && p.contains(PFX_RATCHET + a)) return false

        // A different key from someone we already had a key for: their security code changed.
        val oldPeer = p.getString(PFX_PEER + a, null)
        val changed = oldPeer != null && oldPeer != b64enc(peerPub)

        // Keep the session we're replacing for a few days: messages already on their way under it
        // (the other phone may not have seen this key exchange yet) still have to open.
        val previous = p.getString(PFX_SESSION + a, null)
        storePeerKey(ctx, address, peerPub)
        if (previous != null && previous != p.getString(PFX_SESSION + a, null) && !wePending) {
            p.edit().putString(PFX_LEGACY + a, previous).putLong(PFX_LEGACY_AT + a, System.currentTimeMillis()).commit()
        }
        p.edit().apply {
            putString(PFX_PEER + a, b64enc(peerPub))
            putBoolean(PFX_V2 + a, peerNonce != null)
            if (peerNonce != null) putString(PFX_NONCE_PEER + a, peerNonce) else remove(PFX_NONCE_PEER + a)
            remove(PFX_RATCHET + a)
            if (changed) { putBoolean(PFX_KEY_CHANGED + a, true); remove(PFX_VERIFIED + a) }
        }.commit()
        if (changed) DebugLog.log(ctx, DebugLog.CAT_CRYPTO, address, "Contact's security code changed")

        val reply = when {
            wePending    -> false                       // this IS the answer to our (re-)key
            rekeyRequest -> true                        // they rotated or reset: always answer
            !didInitiateTo(ctx, address) -> true        // they started it (or we reinstalled)
            // The chat already worked and a key arrived anyway: their side was reset (reinstall,
            // cleared data, new phone). Answer, or they wait forever for our key — this used to
            // happen whenever the person who first set up encryption was the one NOT reinstalling.
            wasReady -> true
            else -> false                               // answer to a key exchange we started
        }
        if (reply) {
            markKeySent(ctx, address)
        } else {
            markSessionReady(ctx, address)
            p.edit().remove(PFX_REKEY + a).commit()
            tryInitRatchet(ctx, a)
        }
        reply
    }

    /** Called right after our answering key exchange was built (its nonce is saved by then). */
    fun afterReplySent(ctx: Context, address: String) = synchronized(this) {
        val a = norm(address)
        markSessionReady(ctx, address)
        prefs(ctx).edit().remove(PFX_REKEY + a).commit()
        tryInitRatchet(ctx, a)
    }

    private fun tryInitRatchet(ctx: Context, a: String) {
        val p = prefs(ctx)
        if (!p.getBoolean(PFX_V2 + a, false) || !vaultActive(ctx)) return
        val mine   = p.getString(PFX_NONCE_MINE + a, null) ?: return
        val theirs = p.getString(PFX_NONCE_PEER + a, null) ?: return
        val peer   = p.getString(PFX_PEER + a, null) ?: return
        val shared = p.getString(PFX_SESSION + a, null) ?: return
        val (lo, hi) = listOf(mine, theirs).sorted()
        val salt = MessageDigest.getInstance("SHA-256").digest(b64dec(lo) + b64dec(hi))
        val myPub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(getPublicKeyBytes(ctx)))
        val state = Ratchet.init(b64dec(shared), salt, myPrivateKey(ctx), myPub, Ratchet.fromX509(b64dec(peer)))
        p.edit().putString(PFX_RATCHET + a, state.toJson()).commit()
        DebugLog.log(ctx, DebugLog.CAT_CRYPTO, a, "Per-message keys active")
    }

    // ── Session management ────────────────────────────────────────────────────

    /** Derives and stores the shared AES key from the peer's public key bytes. */
    fun storePeerKey(ctx: Context, address: String, pubKeyBytes: ByteArray) {
        val theirPub  = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pubKeyBytes))
        val sharedKey = ecdh(myPrivateKey(ctx), theirPub)
        prefs(ctx).edit().putString(PFX_SESSION + norm(address), b64enc(sharedKey)).commit()
    }

    /** Returns the 32-byte AES session key for this address, or null if no session. */
    fun getSessionKey(ctx: Context, address: String): ByteArray? =
        prefs(ctx).getString(PFX_SESSION + norm(address), null)?.let { b64dec(it) }

    fun hasRatchet(ctx: Context, address: String) =
        prefs(ctx).contains(PFX_RATCHET + norm(address))

    fun hasSentKey(ctx: Context, address: String): Boolean =
        prefs(ctx).getBoolean(PFX_SENT + norm(address), false)

    fun markKeySent(ctx: Context, address: String) =
        prefs(ctx).edit().putBoolean(PFX_SENT + norm(address), true).apply()

    fun clearSentKey(ctx: Context, address: String) =
        prefs(ctx).edit().remove(PFX_SENT + norm(address)).apply()

    fun isSessionReady(ctx: Context, address: String): Boolean =
        prefs(ctx).getBoolean(PFX_READY + norm(address), false) || hasRatchet(ctx, address)

    fun markSessionReady(ctx: Context, address: String) =
        prefs(ctx).edit().putBoolean(PFX_READY + norm(address), true).apply()

    fun didInitiateTo(ctx: Context, address: String): Boolean =
        prefs(ctx).getBoolean(PFX_INITIATED_TO + norm(address), false)

    fun markInitiatedTo(ctx: Context, address: String) =
        prefs(ctx).edit().putBoolean(PFX_INITIATED_TO + norm(address), true).apply()

    fun clearSession(ctx: Context, address: String) {
        val a = norm(address)
        prefs(ctx).edit()
            .remove(PFX_SESSION + a).remove(PFX_SENT + a).remove(PFX_READY + a)
            .remove(PFX_INITIATED_TO + a).remove(PFX_RATCHET + a)
            .remove(PFX_NONCE_MINE + a).remove(PFX_NONCE_PEER + a).remove(PFX_REKEY + a)
            .apply()
    }

    /**
     * "Reset secure connection": throws away this chat's per-message keys and sends a fresh key
     * exchange that newer versions always answer. Returns the text to send.
     */
    fun resetConnection(ctx: Context, address: String): String = synchronized(this) {
        val a = norm(address)
        prefs(ctx).edit().apply {
            remove(PFX_RATCHET + a)
            putBoolean(PFX_REKEY + a, true)
            putBoolean(PFX_INITIATED_TO + a, true)
            putBoolean(PFX_SENT + a, true)
        }.commit()
        DebugLog.log(ctx, DebugLog.CAT_CRYPTO, address, "Secure connection reset by user")
        buildKeyExchange(ctx, address, rekey = true)
    }

    // ── Safety codes ──────────────────────────────────────────────────────────

    /**
     * 60-digit code both phones show identically when they hold each other's real keys.
     * Null until this phone has stored the contact's key (stored from 2.7.0 on).
     */
    fun safetyCode(ctx: Context, address: String): String? {
        val peer = prefs(ctx).getString(PFX_PEER + norm(address), null)?.let { b64dec(it) } ?: return null
        val mine = getPublicKeyBytes(ctx)
        val (lo, hi) = if (compare(mine, peer) < 0) mine to peer else peer to mine
        val h = MessageDigest.getInstance("SHA-512").digest("NexLink-safety-v1".toByteArray() + lo + hi)
        return (0 until 12).joinToString(" ") { i ->
            var v = 0L
            for (b in h.copyOfRange(i * 5, i * 5 + 5)) v = (v shl 8) or (b.toLong() and 0xFF)
            "%05d".format(v % 100000)
        }
    }

    private fun peerHash(ctx: Context, address: String): String? =
        prefs(ctx).getString(PFX_PEER + norm(address), null)
            ?.let { b64enc(MessageDigest.getInstance("SHA-256").digest(b64dec(it))) }

    fun isVerified(ctx: Context, address: String): Boolean {
        val h = peerHash(ctx, address) ?: return false
        return prefs(ctx).getString(PFX_VERIFIED + norm(address), null) == h
    }

    fun setVerified(ctx: Context, address: String, verified: Boolean) {
        val a = norm(address)
        prefs(ctx).edit().apply {
            if (verified) peerHash(ctx, address)?.let { putString(PFX_VERIFIED + a, it) } else remove(PFX_VERIFIED + a)
            remove(PFX_KEY_CHANGED + a)
        }.apply()
    }

    fun keyChanged(ctx: Context, address: String) =
        prefs(ctx).getBoolean(PFX_KEY_CHANGED + norm(address), false)

    fun dismissKeyChanged(ctx: Context, address: String) =
        prefs(ctx).edit().remove(PFX_KEY_CHANGED + norm(address)).apply()

    // ── Encrypt / Decrypt ─────────────────────────────────────────────────────

    fun isEncrypted(msg: String) =
        (msg.startsWith("[NXMSG1:") && msg.endsWith("]")) || Ratchet.isV2(msg)

    /**
     * The text to put on the wire for [plaintext] to [address], or null to send it as-is.
     * Uses per-message keys when the chat has them, the v1 session key otherwise.
     */
    fun outgoing(ctx: Context, address: String, plaintext: String): String? = synchronized(this) {
        if (!encryptionOn(ctx)) return null
        val a = norm(address)
        val p = prefs(ctx)
        p.getString(PFX_RATCHET + a, null)?.let { json ->
            val s = Ratchet.State.fromJson(json)
            val wire = Ratchet.encrypt(s, plaintext)
            p.edit().putString(PFX_RATCHET + a, s.toJson()).commit()
            return wire
        }
        // Re-keying in progress: keep using the old session rather than fall back to plain text.
        val key = (if (p.getBoolean(PFX_REKEY + a, false)) p.getString(PFX_LEGACY + a, null)?.let { b64dec(it) } else null)
            ?: getSessionKey(ctx, address) ?: return null
        if (!isSessionReady(ctx, address) && !p.getBoolean(PFX_REKEY + a, false)) return null
        return encrypt(plaintext, key)
    }

    sealed class Incoming {
        data class Text(val text: String, val wasEncrypted: Boolean) : Incoming()
        object Duplicate : Incoming()
        data class Unreadable(val reason: String) : Incoming()
    }

    /** Opens an incoming message. Plain text passes straight through. */
    fun incoming(ctx: Context, address: String, wire: String): Incoming = synchronized(this) {
        val a = norm(address)
        val p = prefs(ctx)
        if (Ratchet.isV2(wire)) {
            val json = p.getString(PFX_RATCHET + a, null)
                ?: return Incoming.Unreadable("no per-message keys for this chat")
            val s = Ratchet.State.fromJson(json)
            return when (val r = Ratchet.decrypt(s, wire)) {
                is Ratchet.Result.Ok -> {
                    p.edit().putString(PFX_RATCHET + a, s.toJson()).commit()
                    Incoming.Text(r.text, true)
                }
                Ratchet.Result.Duplicate -> Incoming.Duplicate
                is Ratchet.Result.Fail -> Incoming.Unreadable(r.reason)
            }
        }
        if (wire.startsWith("[NXMSG1:") && wire.endsWith("]")) {
            getSessionKey(ctx, address)?.let { k -> decrypt(wire, k)?.let { return Incoming.Text(it, true) } }
            val legacyAt = p.getLong(PFX_LEGACY_AT + a, 0L)
            if (System.currentTimeMillis() - legacyAt < LEGACY_TTL_MS) {
                p.getString(PFX_LEGACY + a, null)?.let { k -> decrypt(wire, b64dec(k))?.let { return Incoming.Text(it, true) } }
            }
            return Incoming.Unreadable("no matching key")
        }
        Incoming.Text(wire, false)
    }

    /** Drops old-identity session keys once their grace period is over. */
    fun pruneLegacy(ctx: Context) {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val e = p.edit()
        p.all.keys.filter { it.startsWith(PFX_LEGACY_AT) }.forEach { k ->
            if (now - p.getLong(k, 0L) >= LEGACY_TTL_MS) {
                val a = k.removePrefix(PFX_LEGACY_AT)
                e.remove(k).remove(PFX_LEGACY + a)
            }
        }
        e.apply()
    }

    fun encrypt(plaintext: String, key: ByteArray): String {
        val iv     = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return "[NXMSG1:${b64enc(iv)}:${b64enc(ct)}]"
    }

    /** v1 only. v2 messages can't be re-opened later — read the stored plain text instead. */
    fun decrypt(msg: String, key: ByteArray): String? {
        if (!(msg.startsWith("[NXMSG1:") && msg.endsWith("]"))) return null
        val inner = msg.removePrefix("[NXMSG1:").removeSuffix("]")
        val colon = inner.indexOf(':')
        if (colon < 0) return null
        return try {
            val iv     = b64dec(inner.substring(0, colon))
            val ct     = b64dec(inner.substring(colon + 1))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) { null }
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    private fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv); ka.doPhase(pub, true)
        return MessageDigest.getInstance("SHA-256").digest(ka.generateSecret())
    }

    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val c = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (c != 0) return c
        }
        return a.size - b.size
    }

    private fun norm(address: String) = MmsPduBuilder.normalizeToE164(address)

    private fun b64enc(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun b64dec(s: String)   = Base64.decode(s, Base64.NO_WRAP)

    private fun prefs(ctx: Context) = testPrefs ?: com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
}
