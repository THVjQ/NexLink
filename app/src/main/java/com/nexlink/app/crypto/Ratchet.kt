package com.nexlink.app.crypto

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Per-message keys for NexLink↔NexLink chats ("v2", wire prefix `[NX2:`).
 *
 * A double ratchet in the style of Signal's, adapted to SMS:
 *
 *  - **Every message has its own key.** Each one is derived from the previous chain key, which is
 *    then thrown away. Stealing today's state does not unlock anything already received.
 *  - **A fresh Diffie-Hellman key every 50 messages or 7 days**, whichever comes first, taken in
 *    turns (a side may only rotate after it has seen the other side's latest key, which is what
 *    stops the two phones forking onto different root keys). Each rotation mixes new randomness
 *    in, so a stolen state also stops working going forward.
 *  - **The new public key rides inside normal messages** and is repeated in every message until
 *    the other phone shows it has seen it (the "ack id" in its replies). After that only a 4-byte
 *    id is sent. There is never a separate visible key text for a rotation.
 *  - **SMS arrives late, out of order or not at all.** Every message carries its number in the
 *    chain; keys for gaps are kept aside (max [MAX_SKIP] per chat, [SKIP_TTL_MS] at most) so a
 *    late message still opens, and a lost one costs nothing but its own slot.
 *  - **Duplicates** (some carriers deliver an SMS twice) are recognised and dropped instead of
 *    showing up as an unreadable message.
 *
 * All keys are P-256 / HKDF-SHA256 / AES-256-GCM, the same primitives v1 already relied on.
 * State is a JSON blob the caller persists (encrypted) after every successful operation; failed
 * decryptions never change state, so a garbage SMS can't knock a chat out of sync.
 */
object Ratchet {

    const val PREFIX = "[NX2:"
    private const val VERSION: Byte = 2
    private const val FLAG_FULL_PUB = 1

    private const val ROTATE_AFTER_MSGS = 50
    private const val ROTATE_AFTER_MS   = 7 * 86_400_000L
    private const val MAX_SKIP          = 500
    private const val SKIP_TTL_MS       = 7 * 86_400_000L
    private const val SEEN_KEEP         = 200

    private val rng = SecureRandom()

    // ── Curve helpers ─────────────────────────────────────────────────────────

    private val P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    private val params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    }

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"), rng)
    }.generateKeyPair()

    /** 33-byte compressed point — keeps the header short enough to matter in an SMS. */
    fun compress(pub: PublicKey): ByteArray {
        val w = (pub as ECPublicKey).w
        val x = fixed32(w.affineX)
        return byteArrayOf(if (w.affineY.testBit(0)) 3 else 2) + x
    }

    fun decompress(b: ByteArray): PublicKey {
        require(b.size == 33 && (b[0] == 2.toByte() || b[0] == 3.toByte())) { "bad point" }
        val x = BigInteger(1, b.copyOfRange(1, 33))
        val rhs = x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(B).mod(P)
        var y = rhs.modPow(P.add(BigInteger.ONE).shiftRight(2), P)
        require(y.modPow(BigInteger.valueOf(2), P) == rhs) { "point not on curve" }
        if (y.testBit(0) != (b[0] == 3.toByte())) y = P.subtract(y)
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
    }

    fun fromX509(bytes: ByteArray): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(bytes))

    private fun fixed32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32  -> raw.copyOfRange(raw.size - 32, raw.size)
            else           -> ByteArray(32 - raw.size) + raw
        }
    }

    private fun dh(priv: PrivateKey, pub: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(pub, true); generateSecret() }

    private fun privFrom(b64: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(d(b64)))

    // ── KDFs ──────────────────────────────────────────────────────────────────

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    fun hkdf(salt: ByteArray, ikm: ByteArray, info: String, len: Int): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArrayOutputStream()
        var t = ByteArray(0); var i = 1
        while (out.size() < len) {
            t = hmac(prk, t + info.toByteArray() + byteArrayOf(i.toByte()))
            out.write(t); i++
        }
        return out.toByteArray().copyOf(len)
    }

    private fun kdfRk(rk: ByteArray, dhOut: ByteArray): Pair<ByteArray, ByteArray> {
        val o = hkdf(rk, dhOut, "NX2-rk", 64)
        return o.copyOfRange(0, 32) to o.copyOfRange(32, 64)
    }

    private fun kdfCk(ck: ByteArray): Pair<ByteArray, ByteArray> =
        hmac(ck, byteArrayOf(1)) to hmac(ck, byteArrayOf(2))   // (message key, next chain key)

    private fun keyId(pub: ByteArray) = MessageDigest.getInstance("SHA-256").digest(pub).copyOf(4)

    // ── State ─────────────────────────────────────────────────────────────────

    /** Mutable working copy of one chat's ratchet. Persist with [toJson] only after success. */
    class State(
        var rk: ByteArray,
        var dhsPriv: String, var dhsPub: ByteArray,     // my current ratchet key (compressed pub)
        var dhr: ByteArray,                             // their current ratchet key (compressed)
        var cks: ByteArray, var ns: Int, var pn: Int,
        var ckr: ByteArray, var nr: Int,
        var turn: Boolean,                              // may I rotate on my next send?
        var sinceStep: Int, var stepAt: Long,
        var initial: Boolean,                           // still on the identity keys from setup
        var acked: Boolean,                             // has the peer shown it has my dhsPub?
        val skipped: LinkedHashMap<String, Pair<String, Long>>,  // "pubHex:n" -> (mk, savedAt)
        val seen: ArrayDeque<String>                    // hashes of recently opened ciphertexts
    ) {
        fun toJson(): String = JSONObject().apply {
            put("rk", e(rk)); put("sp", dhsPriv); put("su", e(dhsPub)); put("r", e(dhr))
            put("cs", e(cks)); put("ns", ns); put("pn", pn); put("cr", e(ckr)); put("nr", nr)
            put("turn", turn); put("ss", sinceStep); put("sa", stepAt); put("init", initial); put("ack", acked)
            put("sk", JSONArray().apply { skipped.forEach { (k, v) -> put(JSONArray().put(k).put(v.first).put(v.second)) } })
            put("seen", JSONArray(seen.toList()))
        }.toString()

        companion object {
            fun fromJson(s: String): State {
                val o = JSONObject(s)
                val sk = LinkedHashMap<String, Pair<String, Long>>()
                o.optJSONArray("sk")?.let { a -> for (i in 0 until a.length()) a.getJSONArray(i).let { sk[it.getString(0)] = it.getString(1) to it.getLong(2) } }
                val seen = ArrayDeque<String>()
                o.optJSONArray("seen")?.let { a -> for (i in 0 until a.length()) seen.addLast(a.getString(i)) }
                return State(d(o.getString("rk")), o.getString("sp"), d(o.getString("su")), d(o.getString("r")),
                    d(o.getString("cs")), o.getInt("ns"), o.getInt("pn"), d(o.getString("cr")), o.getInt("nr"),
                    o.getBoolean("turn"), o.getInt("ss"), o.getLong("sa"), o.getBoolean("init"), o.getBoolean("ack"),
                    sk, seen)
            }
        }
    }

    /**
     * Sets up a chat from the long-term shared secret. Both phones run this with the same inputs
     * and land on mirror-image states. [salt] comes from the two key-exchange nonces, so a reset
     * never reuses an earlier chain (reusing a chain would reuse message keys).
     */
    fun init(sharedSecret: ByteArray, salt: ByteArray,
             myIdPriv: PrivateKey, myIdPub: PublicKey, peerIdPub: PublicKey): State {
        val mine = compress(myIdPub); val theirs = compress(peerIdPub)
        val iAmA = compareBytes(mine, theirs) < 0
        val rk   = hkdf(salt, sharedSecret, "NX2-root", 32)
        val ab   = hkdf(salt, sharedSecret, "NX2-ab", 32)
        val ba   = hkdf(salt, sharedSecret, "NX2-ba", 32)
        return State(
            rk = rk,
            dhsPriv = e(myIdPriv.encoded), dhsPub = mine, dhr = theirs,
            cks = if (iAmA) ab else ba, ns = 0, pn = 0,
            ckr = if (iAmA) ba else ab, nr = 0,
            turn = iAmA,                       // only one side may make the first rotation
            sinceStep = 0, stepAt = System.currentTimeMillis(),
            initial = true, acked = true,      // both already know each other's identity key
            skipped = LinkedHashMap(), seen = ArrayDeque()
        )
    }

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val c = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (c != 0) return c
        }
        return a.size - b.size
    }

    // ── Encrypt ───────────────────────────────────────────────────────────────

    fun encrypt(s: State, plaintext: String): String {
        val now = System.currentTimeMillis()
        if (s.turn && (s.initial || s.sinceStep >= ROTATE_AFTER_MSGS || now - s.stepAt >= ROTATE_AFTER_MS)) {
            val kp = newKeyPair()
            val (rk, ck) = kdfRk(s.rk, dh(kp.private, decompress(s.dhr)))
            s.pn = s.ns; s.ns = 0
            s.rk = rk; s.cks = ck
            s.dhsPriv = e(kp.private.encoded); s.dhsPub = compress(kp.public)
            s.turn = false; s.sinceStep = 0; s.stepAt = now; s.initial = false; s.acked = false
        }
        val (mk, next) = kdfCk(s.cks)
        s.cks = next
        val header = ByteArrayOutputStream().apply {
            write(VERSION.toInt())
            write(if (s.acked) 0 else FLAG_FULL_PUB)
            write(keyId(s.dhr))                                   // "I have seen your key ..."
            write(if (s.acked) keyId(s.dhsPub) else s.dhsPub)     // "... and this is mine"
            writeVarint(this, s.ns); writeVarint(this, s.pn)
        }.toByteArray()
        s.ns++; s.sinceStep++
        val ct = aead(true, mk, header, plaintext.toByteArray(Charsets.UTF_8))
        return PREFIX + java.util.Base64.getEncoder().encodeToString(header + ct) + "]"
    }

    // ── Decrypt ───────────────────────────────────────────────────────────────

    sealed class Result {
        data class Ok(val text: String) : Result()
        object Duplicate : Result()
        data class Fail(val reason: String) : Result()
    }

    fun isV2(msg: String) = msg.startsWith(PREFIX) && msg.endsWith("]")

    /** Decrypts into [s] in place. On any failure [s] is left exactly as it was. */
    fun decrypt(s: State, wire: String): Result {
        if (!isV2(wire)) return Result.Fail("not v2")
        val raw = runCatching { java.util.Base64.getDecoder().decode(wire.substring(PREFIX.length, wire.length - 1)) }
            .getOrElse { return Result.Fail("bad base64") }
        val fingerprint = e(MessageDigest.getInstance("SHA-256").digest(raw).copyOf(12))
        if (fingerprint in s.seen) return Result.Duplicate

        // Parse header
        var i = 0
        fun need(n: Int) { if (i + n > raw.size) throw IllegalArgumentException("short") }
        val hdr: Header = try {
            need(2)
            if (raw[i++] != VERSION) return Result.Fail("unknown version")
            val flags = raw[i++].toInt()
            need(4); val ack = raw.copyOfRange(i, i + 4); i += 4
            val full = flags and FLAG_FULL_PUB != 0
            val keyLen = if (full) 33 else 4
            need(keyLen); val key = raw.copyOfRange(i, i + keyLen); i += keyLen
            val (n, a) = readVarint(raw, i); i = a
            val (pn, b) = readVarint(raw, i); i = b
            Header(ack, full, key, n, pn, raw.copyOfRange(0, i))
        } catch (_: Exception) { return Result.Fail("bad header") }
        val ct = raw.copyOfRange(i, raw.size)

        val work = State.fromJson(s.toJson())     // operate on a copy; commit only on success
        val text = try { open(work, hdr, ct) } catch (e: Exception) { null }
            ?: return Result.Fail("could not decrypt")

        if (keyId(work.dhsPub).contentEquals(hdr.ack)) work.acked = true
        work.seen.addLast(fingerprint)
        while (work.seen.size > SEEN_KEEP) work.seen.removeFirst()
        pruneSkipped(work)
        copyInto(work, s)
        return Result.Ok(text)
    }

    private class Header(val ack: ByteArray, val full: Boolean, val key: ByteArray,
                         val n: Int, val pn: Int, val bytes: ByteArray)

    private fun open(s: State, h: Header, ct: ByteArray): String? {
        // Which ratchet key did the sender use?
        val senderPub: ByteArray = when {
            h.full -> h.key
            keyId(s.dhr).contentEquals(h.key) -> s.dhr
            else -> {
                // An older key we still hold skipped message keys for.
                s.skipped.keys.map { it.substringBefore(':') }.distinct().map { d(it) }
                    .firstOrNull { keyId(it).contentEquals(h.key) } ?: return null
            }
        }
        val pubHex = e(senderPub)

        // 1. A late message whose key we set aside.
        s.skipped.remove("$pubHex:${h.n}")?.let { (mk, _) ->
            return aeadOpen(d(mk), h.bytes, ct)
        }

        // 2. A new ratchet key from the peer: close out the old chain, step the root.
        if (!senderPub.contentEquals(s.dhr)) {
            skipUntil(s, h.pn)
            val (rk, ck) = kdfRk(s.rk, dh(privFrom(s.dhsPriv), decompress(senderPub)))
            s.rk = rk; s.ckr = ck; s.nr = 0; s.dhr = senderPub
            s.turn = true
        }

        // 3. Same chain: skip ahead to this message's number, then take its key.
        if (h.n < s.nr) return null              // already used and not saved: can't open
        skipUntil(s, h.n)
        val (mk, next) = kdfCk(s.ckr)
        s.ckr = next; s.nr++
        return aeadOpen(mk, h.bytes, ct)
    }

    private fun skipUntil(s: State, until: Int) {
        if (until - s.nr > MAX_SKIP) throw IllegalStateException("too many skipped")
        val now = System.currentTimeMillis()
        val pubHex = e(s.dhr)
        while (s.nr < until) {
            val (mk, next) = kdfCk(s.ckr)
            s.skipped["$pubHex:${s.nr}"] = e(mk) to now
            s.ckr = next; s.nr++
        }
    }

    private fun pruneSkipped(s: State) {
        val cutoff = System.currentTimeMillis() - SKIP_TTL_MS
        s.skipped.entries.removeAll { it.value.second < cutoff }
        while (s.skipped.size > MAX_SKIP) s.skipped.remove(s.skipped.keys.first())
    }

    private fun copyInto(from: State, to: State) {
        to.rk = from.rk; to.dhsPriv = from.dhsPriv; to.dhsPub = from.dhsPub; to.dhr = from.dhr
        to.cks = from.cks; to.ns = from.ns; to.pn = from.pn; to.ckr = from.ckr; to.nr = from.nr
        to.turn = from.turn; to.sinceStep = from.sinceStep; to.stepAt = from.stepAt
        to.initial = from.initial; to.acked = from.acked
        to.skipped.clear(); to.skipped.putAll(from.skipped)
        to.seen.clear(); to.seen.addAll(from.seen)
    }

    // ── AEAD ──────────────────────────────────────────────────────────────────

    /** Each message key is used exactly once, so the IV can be derived from it. */
    private fun aead(enc: Boolean, mk: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        val km = hkdf(ByteArray(0), mk, "NX2-msg", 44)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(if (enc) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(km.copyOfRange(0, 32), "AES"), GCMParameterSpec(128, km.copyOfRange(32, 44)))
        c.updateAAD(aad)
        return c.doFinal(data)
    }

    private fun aeadOpen(mk: ByteArray, aad: ByteArray, ct: ByteArray): String? =
        runCatching { String(aead(false, mk, aad, ct), Charsets.UTF_8) }.getOrNull()

    // ── Varints / base64 ──────────────────────────────────────────────────────

    private fun writeVarint(out: ByteArrayOutputStream, v: Int) {
        var x = v
        while (x >= 0x80) { out.write((x and 0x7F) or 0x80); x = x ushr 7 }
        out.write(x)
    }

    private fun readVarint(b: ByteArray, start: Int): Pair<Int, Int> {
        var i = start; var shift = 0; var v = 0
        while (true) {
            require(i < b.size && shift <= 28) { "bad varint" }
            val x = b[i++].toInt() and 0xFF
            v = v or ((x and 0x7F) shl shift)
            if (x and 0x80 == 0) return v to i
            shift += 7
        }
    }

    // java.util.Base64 (API 26+, = minSdk) so this file also runs in plain JVM unit tests.
    private fun e(b: ByteArray) = java.util.Base64.getEncoder().encodeToString(b)
    private fun d(s: String)    = java.util.Base64.getDecoder().decode(s)
}
