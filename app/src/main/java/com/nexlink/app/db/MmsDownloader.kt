package com.nexlink.app.db

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.Telephony
import com.google.android.mms.pdu_alt.PduParser
import com.google.android.mms.pdu_alt.PduPersister
import com.google.android.mms.pdu_alt.RetrieveConf
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [threadId] and [participants] say which chat the message was filed in, so the notification opens it. */
data class MmsPduResult(
    val sender: String?,
    val notifText: String,
    val threadId: Long = 0L,
    val participants: List<String> = emptyList(),
    /** Nothing to notify about (a duplicate, or a reaction being taken back). */
    val silent: Boolean = false,
)

/** What to do with the text of an incoming MMS once it has been opened. */
sealed class InboundText {
    data class Keep(val text: String, val encrypted: Boolean) : InboundText()
    /** Not a chat message (reaction, duplicate): store nothing; notify [notif] if not null. */
    data class Drop(val notif: String?) : InboundText()

    companion object {
        /**
         * Opens an encrypted group text and turns reactions into reactions. [threadId] and
         * [participants] are the chat this MMS belongs to.
         */
        fun process(ctx: Context, sender: String?, participants: List<String>, threadId: Long,
                    raw: String): InboundText {
            val (text, encrypted) = when (val o = GroupCrypto.open(ctx, sender, raw)) {
                is GroupCrypto.Opened.Text -> o.text to o.wasEncrypted
                GroupCrypto.Opened.Duplicate -> return Drop(null)
                GroupCrypto.Opened.Unreadable -> return Keep(com.nexlink.app.receivers.UNREADABLE_MARKER, true)
            }
            if (sender.isNullOrBlank() || text.isBlank()) return Keep(text, encrypted)
            val chat = Reactions.chatKey(participants)
            if (encrypted) Reactions.parse(text)?.let { r ->
                Reactions.set(ctx, chat, r.ref, sender, r.emoji)
                return Drop(if (r.emoji != null) r.human else null)
            }
            Reactions.parsePlain(text)?.let { p ->
                val bodies = runCatching {
                    SmsHelper.getMessagesByThread(ctx, threadId, sender).filter { !it.isMms || it.body.isNotBlank() }
                        .sortedBy { it.timestamp }.map { it.body }
                }.getOrDefault(emptyList())
                val target = Reactions.findQuoted(p.quoted, bodies)
                if (target != null) {
                    Reactions.set(ctx, chat, Reactions.ref(target), sender, p.emoji)
                    return Drop(if (p.emoji != null) text.trim() else null)
                }
            }
            return Keep(text, encrypted)
        }
    }
}

object MmsDownloader {
    private const val TAG = "NexLink_MMS"

    /**
     * Parses and stores a raw MMS PDU. Returns sender + notification text, or null on error.
     * May be called from any thread.
     */
    fun storeRawPdu(ctx: Context, pduBytes: ByteArray): MmsPduResult? = storePdu(ctx, pduBytes, -1)

    /**
     * Downloads the MMS PDU from contentLocation and stores it in content://mms.
     * Returns the normalised sender address, or null if the download or store failed.
     * Must be called from a background thread.
     */
    fun downloadAndStore(ctx: Context, contentLocation: String, subId: Int): String? {
        val pduBytes = fetchPdu(ctx, contentLocation, subId)
        if (pduBytes == null) {
            android.util.Log.e(TAG, "MmsDownloader: download failed for $contentLocation")
            return null
        }
        android.util.Log.d(TAG, "MmsDownloader: downloaded ${pduBytes.size}B")
        return storePdu(ctx, pduBytes, subId)?.sender
    }

    // ── Network fetch ──────────────────────────────────────────────────────────

    private fun fetchPdu(ctx: Context, url: String, subId: Int): ByteArray? {
        val apn = MmsSender.getApn(ctx, subId)
        if (apn == null) {
            android.util.Log.e(TAG, "MmsDownloader: no MMS APN — cannot download")
            return null
        }
        android.util.Log.d(TAG, "MmsDownloader: GET $url via mmsc=${apn.mmsc} proxy=${apn.proxy}:${apn.port}")

        val latch  = CountDownLatch(1)
        var result: ByteArray? = null

        val cm  = ctx.getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_MMS)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            private var done = false
            override fun onAvailable(network: Network) {
                if (done) return; done = true
                result = try {
                    httpGet(network, apn, url)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "MmsDownloader: socket bind failed (${e.message}), retrying via bindProcessToNetwork")
                    try {
                        cm.bindProcessToNetwork(network)
                        val r = httpGetDirect(apn, url)
                        cm.bindProcessToNetwork(null)
                        r
                    } catch (e2: Exception) {
                        android.util.Log.e(TAG, "MmsDownloader: both fetch strategies failed: ${e2.message}")
                        cm.bindProcessToNetwork(null)
                        null
                    }
                }
                cm.unregisterNetworkCallback(this)
                latch.countDown()
            }
            override fun onUnavailable() {
                if (done) return; done = true
                android.util.Log.e(TAG, "MmsDownloader: MMS network unavailable")
                latch.countDown()
            }
        }

        cm.requestNetwork(req, cb, 30_000)
        latch.await(35, TimeUnit.SECONDS)
        return result
    }

    private fun httpGet(network: Network, apn: MmsApn, url: String): ByteArray? {
        val conn = (if (!apn.proxy.isNullOrBlank() && apn.port > 0)
            network.openConnection(URL(url), Proxy(Proxy.Type.HTTP, InetSocketAddress(apn.proxy, apn.port)))
        else
            network.openConnection(URL(url))) as HttpURLConnection
        return doGet(conn)
    }

    private fun httpGetDirect(apn: MmsApn, url: String): ByteArray? {
        val conn = (if (!apn.proxy.isNullOrBlank() && apn.port > 0)
            URL(url).openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(apn.proxy, apn.port)))
        else
            URL(url).openConnection()) as HttpURLConnection
        return doGet(conn)
    }

    private fun doGet(conn: HttpURLConnection): ByteArray? {
        return try {
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept",        "*/*, application/vnd.wap.mms-message")
            conn.setRequestProperty("User-Agent",    "Android-Mms/2.0 dalvik/2.1.0")
            conn.setRequestProperty("x-wap-profile", "http://www.gstatic.com/android/sms/mms_ua_profile.xml")
            conn.setRequestProperty("Connection",    "close")
            conn.connectTimeout = 20_000
            conn.readTimeout    = 30_000
            val code = conn.responseCode
            android.util.Log.d(TAG, "MmsDownloader: HTTP $code")
            if (code == 200) conn.inputStream.use { it.readBytes() } else null
        } finally {
            conn.disconnect()
        }
    }

    // ── PDU store ──────────────────────────────────────────────────────────────

    private fun storePdu(ctx: Context, pduBytes: ByteArray, subId: Int): MmsPduResult? {
        return try {
            val pdu = PduParser(pduBytes, true).parse()
            if (pdu !is RetrieveConf) {
                android.util.Log.w(TAG, "MmsDownloader: not a RetrieveConf (${pdu?.javaClass?.simpleName})")
                return null
            }
            if (com.nexlink.app.vault.Vault.isActive(ctx)) return storeInVault(ctx, pdu)
            val persister = PduPersister.getPduPersister(ctx)
            val uri = persister.persist(pdu, Telephony.Mms.Inbox.CONTENT_URI, true, true, null, subId)
            android.util.Log.d(TAG, "MmsDownloader: stored at $uri")

            val sender = pdu.from?.textString
                ?.let { String(it, Charsets.UTF_8) }
                ?.substringBefore("/TYPE=")
                ?.trim()
                ?.ifBlank { null }

            // Pin the row to the canonical thread the conversation UI opens for this sender.
            // PduPersister derives a thread from the PDU addresses, which can differ in format
            // from the SMS thread — a text/link MMS would then be stored but invisible in the
            // chat (notification arrives, message "missing"). Force it to match.
            val threadId = if (!sender.isNullOrBlank())
                runCatching { Telephony.Threads.getOrCreateThreadId(ctx, sender) }.getOrDefault(0L) else 0L
            ctx.contentResolver.update(uri, ContentValues().apply {
                put(Telephony.Mms.READ, 0)
                put(Telephony.Mms.SEEN, 0)
                if (threadId > 0) put(Telephony.Mms.THREAD_ID, threadId)
            }, null, null)
            android.util.Log.d(TAG, "MmsDownloader: sender=$sender thread=$threadId")

            MmsPduResult(sender, extractNotifText(pdu), threadId, listOfNotNull(sender))
        } catch (e: Exception) {
            android.util.Log.e(TAG, "MmsDownloader: store failed: ${e.message}")
            null
        }
    }

    /**
     * Private-store version: the MMS goes straight into NexLink's encrypted store and never into
     * Android's database. Group membership is everyone on the message except this phone.
     */
    private fun storeInVault(ctx: Context, pdu: RetrieveConf): MmsPduResult? {
        val v = com.nexlink.app.vault.Vault
        fun addr(e: com.google.android.mms.pdu_alt.EncodedStringValue?) =
            e?.textString?.let { String(it, Charsets.UTF_8) }?.substringBefore("/TYPE=")?.trim()?.ifBlank { null }
        val sender = addr(pdu.from)
        val participants = SmsHelper.mmsParticipants(ctx, sender,
            ((pdu.to ?: emptyArray()) + (pdu.cc ?: emptyArray())).mapNotNull { addr(it) })
        if (participants.isEmpty()) return null

        val texts = mutableListOf<String>()
        val parts = mutableListOf<com.nexlink.app.vault.Vault.Part>()
        val body = pdu.body
        if (body != null) for (i in 0 until body.partsNum) {
            val part = body.getPart(i) ?: continue
            val type = part.contentType?.let { String(it, Charsets.ISO_8859_1) }?.lowercase()
                ?.substringBefore(";")?.trim() ?: continue
            val data = part.data ?: continue
            when {
                type == "application/smil" -> {}
                type.startsWith("text/")   -> String(data, Charsets.UTF_8).trim().takeIf { it.isNotBlank() }?.let { texts += it }
                else -> parts += com.nexlink.app.vault.Vault.Part(com.nexlink.app.vault.VaultMediaProvider.save(ctx, data), type,
                    (part.name ?: part.filename ?: part.contentLocation)?.let { String(it, Charsets.UTF_8) })
            }
        }
        val ts = if (pdu.date > 0) pdu.date * 1000L else System.currentTimeMillis()
        val threadId = v.threadFor(ctx, participants)
        val kept = when (val t = InboundText.process(ctx, sender, participants, threadId, texts.joinToString("\n"))) {
            is InboundText.Drop -> if (parts.isEmpty())
                return MmsPduResult(sender, t.notif ?: "", threadId, participants, silent = t.notif == null)
                else InboundText.Keep("", false)
            is InboundText.Keep -> t
        }
        v.add(ctx, com.nexlink.app.vault.Vault.Msg(0, threadId, sender ?: participants.first(),
            kept.text, ts, v.BOX_INBOX, read = false, isMms = true, parts = parts, encrypted = kept.encrypted))
        val notif = when {
            kept.text == com.nexlink.app.receivers.UNREADABLE_MARKER -> "🔒 Couldn't unlock this message"
            kept.encrypted -> kept.text
            else -> extractNotifText(pdu)
        }
        return MmsPduResult(sender, notif, threadId, participants)
    }

    private fun extractNotifText(pdu: RetrieveConf): String {
        val body = pdu.body ?: return "📷 MMS"
        var hasImage = false; var hasVideo = false; var hasAudio = false; var hasFile = false
        var textContent: String? = null
        for (i in 0 until body.partsNum) {
            val part = body.getPart(i) ?: continue
            val typeBs = part.contentType ?: continue
            val type = String(typeBs, Charsets.ISO_8859_1).lowercase().substringBefore(";").trim()
            when {
                type == "application/smil" -> {}
                type.startsWith("text/") -> {
                    if (textContent == null && part.data != null)
                        textContent = String(part.data, Charsets.UTF_8).trim().ifBlank { null }
                }
                type.startsWith("image/") -> hasImage = true
                type.startsWith("video/") -> hasVideo = true
                type.startsWith("audio/") -> hasAudio = true
                else -> hasFile = true
            }
        }
        return when {
            textContent != null -> {
                val prefix = when {
                    hasImage -> "📷 "
                    hasVideo -> "🎬 "
                    hasAudio -> "🎵 "
                    hasFile  -> "📎 "
                    else     -> ""
                }
                "$prefix${textContent.take(100)}"
            }
            hasVideo -> "🎬 Video"
            hasAudio -> "🎵 Audio message"
            hasImage -> "📷 Photo"
            hasFile  -> "📎 File"
            else     -> "MMS"
        }
    }
}
