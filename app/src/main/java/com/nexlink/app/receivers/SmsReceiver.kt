package com.nexlink.app.receivers

import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.provider.Telephony
import android.provider.Telephony.Mms
import android.telephony.SmsManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import com.google.android.mms.pdu_alt.NotificationInd
import com.google.android.mms.pdu_alt.PduParser
import com.nexlink.app.App
import com.nexlink.app.R
import com.nexlink.app.db.CryptoStore
import com.nexlink.app.db.IconPrefs
import com.nexlink.app.db.MmsDownloader
import com.nexlink.app.db.MmsPduResult
import com.nexlink.app.db.NotificationPrefs
import com.nexlink.app.db.SmsHelper
import com.nexlink.app.db.GroupNameStore
import com.nexlink.app.ui.sms.ConversationActivity
import com.nexlink.app.wear.WearSync
import java.io.File

/** Stored as the body of an incoming message that could not be decrypted; the chat shows a Fix link. */
const val UNREADABLE_MARKER = "\u0000nx-unreadable"

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val grouped = mutableMapOf<String, StringBuilder>()
        for (msg in messages) {
            grouped.getOrPut(msg.originatingAddress ?: "") { StringBuilder() }
                .append(msg.messageBody)
        }
        val pending = goAsync()
        Thread {
            try {
                for ((sender, body) in grouped) {
                    val bodyStr = body.toString()
                    when {
                        CryptoStore.isKeyExchange(bodyStr) -> {
                            com.nexlink.app.db.DebugLog.log(context,
                                com.nexlink.app.db.DebugLog.CAT_CRYPTO, sender,
                                "Key exchange received" +
                                    (if (bodyStr.contains("[NXV2:")) " · per-message keys offered" else "") +
                                    (if (bodyStr.contains("[NXREKEY]")) " · re-key" else ""))
                            // Peer has NexLink — store their key; answer with ours if needed.
                            val reply = CryptoStore.handleKeyExchange(context, sender, bodyStr)
                            if (reply) {
                                val ours = CryptoStore.buildKeyExchange(context, sender)
                                CryptoStore.afterReplySent(context, sender)
                                SmsHelper.sendSms(context, sender, ours, -1, store = false)
                            } else {
                                notifySessionEstablished(context, sender)
                            }
                            // Key exchange messages are internal — never stored, never shown.
                        }
                        else -> {
                            // Decrypt on arrival. With per-message keys this is the only chance:
                            // each key is deleted once used, so the plain text is what gets kept
                            // (inside the private store, which is itself encrypted).
                            val opened = CryptoStore.incoming(context, sender, bodyStr)
                            if (opened is CryptoStore.Incoming.Duplicate) {
                                com.nexlink.app.db.DebugLog.log(context, com.nexlink.app.db.DebugLog.CAT_CRYPTO,
                                    sender, "Duplicate encrypted SMS dropped")
                                continue
                            }
                            // A reaction is protocol inside the encryption, not a chat message:
                            // record it, tell the user, store nothing. Only ever accepted encrypted.
                            val R = com.nexlink.app.db.Reactions
                            if (opened is CryptoStore.Incoming.Text && opened.wasEncrypted) {
                                val r = R.parse(opened.text)
                                if (r != null) {
                                    R.set(context, R.chatKey(listOf(sender)), r.ref, sender, r.emoji)
                                    CryptoStore.markSessionReady(context, sender)
                                    com.nexlink.app.db.DebugLog.log(context, com.nexlink.app.db.DebugLog.CAT_RECEIVED,
                                        sender, "Reaction received · 🔒 encrypted")
                                    if (r.emoji != null) SmsNotifier.notify(context, sender, r.human)
                                    continue
                                }
                            }
                            // A plain "Reacted 👍 to “…”" / iPhone "Liked “…”" that quotes a message
                            // in this chat is a reaction. One that quotes nothing stays a message.
                            val pr = if (opened is CryptoStore.Incoming.Text) R.parsePlain(opened.text) else null
                            if (opened is CryptoStore.Incoming.Text && pr != null) {
                                val bodies = runCatching {
                                    SmsHelper.getMessages(context, sender).sortedBy { it.timestamp }.map { it.body }
                                }.getOrDefault(emptyList())
                                val target = R.findQuoted(pr.quoted, bodies)
                                if (target != null) {
                                    R.set(context, R.chatKey(listOf(sender)), R.ref(target), sender, pr.emoji)
                                    com.nexlink.app.db.DebugLog.log(context, com.nexlink.app.db.DebugLog.CAT_RECEIVED,
                                        sender, "Reaction received" + if (opened.wasEncrypted) " · 🔒 encrypted" else "")
                                    if (pr.emoji != null) SmsNotifier.notify(context, sender, opened.text.trim())
                                    continue
                                }
                            }
                            val inVault = com.nexlink.app.vault.Vault.isActive(context)
                            val (text, encrypted, unreadable) = when (opened) {
                                is CryptoStore.Incoming.Text -> Triple(opened.text, opened.wasEncrypted, false)
                                is CryptoStore.Incoming.Unreadable -> Triple(UNREADABLE_MARKER, true, true)
                                else -> Triple(bodyStr, false, false)
                            }
                            // Before the private store is on, keep the original wire text so the
                            // conversation can still decrypt v1 messages for display as it always has.
                            val toStore = if (inVault) text else bodyStr
                            val storedUri = SmsHelper.saveIncomingSms(context, sender, toStore, encrypted)
                            com.nexlink.app.db.DebugLog.log(context,
                                if (storedUri == null || unreadable) com.nexlink.app.db.DebugLog.CAT_ERROR
                                else com.nexlink.app.db.DebugLog.CAT_RECEIVED,
                                sender,
                                "SMS received · ${bodyStr.length} chars" +
                                    (if (encrypted) " · 🔒 encrypted" else "") +
                                    (if (unreadable) " · could not decrypt (${(opened as CryptoStore.Incoming.Unreadable).reason})" else "") +
                                    (if (storedUri == null) " · NOT persisted!" else ""))
                            if (storedUri == null)
                                Log.e("NexLink_SMS", "Incoming SMS NOT persisted (sender=$sender len=${bodyStr.length}) — notifying anyway")
                            // An encrypted message that opened proves they hold our key.
                            if (encrypted && !unreadable) CryptoStore.markSessionReady(context, sender)
                            val notif = when {
                                unreadable -> "🔒 Couldn't unlock this message"
                                else -> text
                            }
                            SmsNotifier.notify(context, sender, notif)
                            WearSync.pushConversations(context)
                            notifySessionEstablished(context, sender)
                            // §6 — optional Computer Bridge forward. No-op unless the user enabled it.
                            com.nexlink.app.services.BridgeHook.onIncomingSms(context, sender, bodyStr)
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}

private fun notifySessionEstablished(ctx: Context, address: String) {
    val intent = android.content.Intent("com.nexlink.app.SESSION_ESTABLISHED").apply {
        setPackage(ctx.packageName)
        putExtra("address", address)
    }
    ctx.sendBroadcast(intent)
}

class SmsReceiverFallback : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "android.provider.Telephony.SMS_RECEIVED") return
        // When NexLink is the default SMS app, SmsReceiver already handles SMS_DELIVER
        // and posts one notification. When we are NOT the default, the system's default
        // SMS app will post its own notification — we must not add a second one here.
        // This receiver is a required stub for the default-SMS-app contract only.
    }
}

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != "android.provider.Telephony.WAP_PUSH_DELIVER") return
        if (intent.type != "application/vnd.wap.mms-message") return

        val pending = goAsync()
        val data = intent.getByteArrayExtra("data")
        Log.d("NexLink_MMS", "WAP push arrived: dataLen=${data?.size}")

        if (data == null) {
            Log.e("NexLink_MMS", "WAP push has no data extra")
            pending.finish()
            return
        }

        // Parse M-Notification.ind to extract content-location URL
        val notif = try { PduParser(data, true).parse() as? NotificationInd } catch (e: Exception) {
            Log.e("NexLink_MMS", "PDU parse failed: ${e.message}")
            null
        }
        val contentUrl = notif?.contentLocation?.let { String(it, Charsets.UTF_8) }?.trim()
        Log.d("NexLink_MMS", "WAP push content-location=$contentUrl")

        if (contentUrl.isNullOrBlank()) {
            Log.e("NexLink_MMS", "No content-location — cannot download MMS")
            pending.finish()
            return
        }

        // Temp file the telephony service will write the downloaded PDU into
        val fileName = "mms_inbound_${System.currentTimeMillis()}.pdu"
        val destUri = Uri.Builder()
            .scheme("content")
            .authority("${ctx.packageName}.MmsFileProvider")
            .path(fileName)
            .build()

        // Explicitly grant write access to the telephony packages that run MmsService
        for (pkg in listOf(
            "com.android.providers.telephony",
            "com.android.phone",
            "com.android.mms.service"
        )) {
            try {
                ctx.grantUriPermission(pkg, destUri,
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
        }

        val onDone = Intent("com.nexlink.app.MMS_DOWNLOADED").apply {
            setPackage(ctx.packageName)
            putExtra("file_name", fileName)
        }
        val pi = PendingIntent.getBroadcast(
            ctx, System.currentTimeMillis().toInt(), onDone,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        )

        try {
            @Suppress("DEPRECATION")
            SmsManager.getDefault().downloadMultimediaMessage(ctx, contentUrl, destUri, null, pi)
            Log.d("NexLink_MMS", "downloadMultimediaMessage() called: $contentUrl → $destUri")
        } catch (e: Exception) {
            Log.e("NexLink_MMS", "downloadMultimediaMessage() threw: ${e.message}")
        }

        pending.finish()
    }
}

/** Receives the completion broadcast from SmsManager.downloadMultimediaMessage(). */
class MmsDownloadReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val rc = resultCode
        val fileName = intent.getStringExtra("file_name") ?: return
        Log.d("NexLink_MMS", "MmsDownloadReceiver: rc=$rc fileName=$fileName")

        if (rc != Activity.RESULT_OK) {
            Log.e("NexLink_MMS", "downloadMultimediaMessage failed: resultCode=$rc")
            com.nexlink.app.db.DebugLog.log(ctx, com.nexlink.app.db.DebugLog.CAT_ERROR, "MMS",
                "MMS download failed · resultCode=$rc")
            SmsNotifier.notify(ctx, "MMS", "📷 MMS (download failed, code=$rc)")
            return
        }

        val file = File(ctx.cacheDir, fileName)
        if (!file.exists()) {
            Log.e("NexLink_MMS", "Downloaded PDU file missing: $fileName")
            return
        }

        val pduBytes = try { file.readBytes() } catch (e: Exception) {
            Log.e("NexLink_MMS", "Failed to read PDU file: ${e.message}")
            return
        }
        file.delete()
        Log.d("NexLink_MMS", "MmsDownloadReceiver: read ${pduBytes.size}B, persisting…")

        val pending = goAsync()
        Thread {
            try {
                val result = MmsDownloader.storeRawPdu(ctx, pduBytes)
                if (result != null && result.silent) {
                    com.nexlink.app.db.DebugLog.log(ctx, com.nexlink.app.db.DebugLog.CAT_RECEIVED,
                        result.sender ?: "Unknown", "MMS received · ${pduBytes.size} B · nothing to show")
                } else if (result != null) {
                    com.nexlink.app.db.DebugLog.log(ctx, com.nexlink.app.db.DebugLog.CAT_RECEIVED,
                        result.sender ?: "Unknown", "MMS received · ${pduBytes.size} B")
                    SmsNotifier.notify(ctx, result.sender ?: "Unknown", result.notifText, result.threadId, result.participants)
                } else {
                    Log.e("NexLink_MMS", "storePdu returned null — notifying generic")
                    com.nexlink.app.db.DebugLog.log(ctx, com.nexlink.app.db.DebugLog.CAT_ERROR, "MMS",
                        "MMS received but storePdu returned null · ${pduBytes.size} B")
                    SmsNotifier.notify(ctx, "Unknown", "📷 MMS received")
                }
                WearSync.pushConversations(ctx)
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/** Receives the result of SmsManager.sendMultimediaMessage() and logs it. */
class MmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val result = resultCode
        val isOk   = result == android.app.Activity.RESULT_OK

        // MMS_DATA contains the raw M-Send.conf PDU from the MMSC.
        // resultCode=OK only means HTTP 200 was returned; the ACTUAL accept/reject
        // decision is the Response-Status field inside this PDU.
        val pdu    = intent.getByteArrayExtra("android.telephony.extra.MMS_DATA")
        val status = pdu?.let { parseResponseStatus(it) }
        val hex    = pdu?.take(48)?.joinToString(" ") { "%02X".format(it) } ?: "null"

        val statusDesc = when (status) {
            null  -> "no-data"
            0x80  -> "OK"
            0x81  -> "Error-unspecified"
            0x82  -> "Error-service-denied"
            0x83  -> "Error-message-format-corrupt"
            0x84  -> "Error-sending-address-unresolved"
            0x85  -> "Error-message-not-found"
            0x86  -> "Error-network-problem"
            0x87  -> "Error-content-not-accepted"
            0x88  -> "Error-unsupported-message"
            else  -> "unknown-0x%02X".format(status)
        }

        android.util.Log.d("NexLink_MMS",
            "MmsSentReceiver: httpOk=$isOk mmscStatus=$statusDesc(${status?.let{"0x%02X".format(it)}}) pdu=$hex")

        com.nexlink.app.db.DebugLog.log(ctx,
            if (status == 0x80 || (status == null && isOk)) com.nexlink.app.db.DebugLog.CAT_SENT
            else com.nexlink.app.db.DebugLog.CAT_ERROR,
            "MMS",
            "MMS send result · httpOk=$isOk · MMSC=$statusDesc")

        // Same rule as the log line above: an HTTP OK with no M-Send.conf body counts as sent (some
        // carriers return none). Anything else is a failure and must leave the outbox — a row that
        // stays there keeps its clock forever and is never offered a retry.
        val sent = status == 0x80 || (status == null && isOk)
        if (!sent) android.util.Log.e("NexLink_MMS", "MMSC REJECTED: $statusDesc — see pdu bytes above for full response")
        val outboxId = intent.getLongExtra("outbox_id", -1L)
        if (outboxId > 0 && intent.getBooleanExtra("vault", false)) {
            val v = com.nexlink.app.vault.Vault
            v.setStatus(ctx, outboxId, box = if (sent) v.BOX_SENT else v.BOX_FAILED)
        } else if (outboxId > 0) {
            try {
                val uri = android.content.ContentUris.withAppendedId(
                    android.provider.Telephony.Mms.CONTENT_URI, outboxId)
                ctx.contentResolver.update(uri,
                    android.content.ContentValues().apply {
                        put(android.provider.Telephony.Mms.MESSAGE_BOX,
                            if (sent) android.provider.Telephony.Mms.MESSAGE_BOX_SENT
                            else      android.provider.Telephony.Mms.MESSAGE_BOX_FAILED)
                    }, null, null)
            } catch (_: Exception) {}
        }
    }

    /** Scan M-Send.conf bytes for X-Mms-Response-Status field (0x91) and return the status byte. */
    private fun parseResponseStatus(pdu: ByteArray): Int? {
        var i = 0
        while (i < pdu.size - 1) {
            val field = pdu[i++].toInt() and 0xFF
            if (i >= pdu.size) break
            if (field == 0x92) return pdu[i].toInt() and 0xFF  // X-Mms-Response-Status value (0x12+0x80)
            // Skip value: short-int=1 byte, long-int=length+bytes, text=scan to null
            val v = pdu[i].toInt() and 0xFF
            i += when {
                v and 0x80 != 0 -> 1
                v in 1..30      -> 1 + v
                else            -> { var e = i; while (e < pdu.size && pdu[e] != 0.toByte()) e++; e - i + 1 }
            }
        }
        return null
    }
}

/** Handles "Mark as Read" taps from the notification shade. */
class NotificationMarkReadReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val key      = intent.getStringExtra("address") ?: return
        val threadId = intent.getLongExtra("thread_id", 0L)
        if (threadId > 0) SmsHelper.markReadByThread(ctx, threadId)
        SmsNotifier.clearPending(ctx, key)
    }
}

/** Handles inline replies from the notification shade. */
class NotificationReplyReceiver : BroadcastReceiver() {
    companion object { const val KEY_REPLY = "nexlink_reply_text" }

    override fun onReceive(ctx: Context, intent: Intent) {
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val reply   = results.getCharSequence(KEY_REPLY)?.toString()?.trim() ?: return
        val address = intent.getStringExtra("address") ?: return
        val name    = intent.getStringExtra("contact_name") ?: address

        val pending = goAsync()
        Thread {
            try {
                SmsHelper.sendText(ctx, address, reply, -1)
                // Add reply to pending so the notification updates with the sent text
                SmsNotifier.notifyReplied(ctx, address, name, reply)
            } finally {
                pending.finish()
            }
        }.start()
    }
}

object SmsNotifier {

    // In-memory store of unread message bodies per sender — cleared when the chat is opened.
    // Resets on process kill, which is fine since the OS dismisses notifications too.
    private val pending = mutableMapOf<String, MutableList<String>>()
    private val lastAlert = mutableMapOf<String, Long>()

    /** Messages for one chat closer together than this make one sound, not one each. */
    private const val QUIET_MS = 15_000L

    /**
     * The notification/pending key for a chat: the number for 1:1, the thread for a group.
     *
     * The number is normalised. A photo with a message often arrives as an MMS from "+61412…"
     * and an SMS from "0412…"; keyed on the raw text they became two notifications.
     */
    fun keyFor(address: String, threadId: Long, isGroup: Boolean) =
        if (isGroup && threadId > 0) "group:$threadId"
        else com.nexlink.app.vault.Vault.addressKey(address)

    /**
     * [threadId] and [participants] name the chat the message was actually stored in. Pass them
     * whenever they're known (MMS): a group picture message lives in the group thread, and
     * looking one up from [sender] alone opened — and created — an empty 1:1 chat instead.
     */
    fun notify(ctx: Context, sender: String, body: String,
               knownThreadId: Long = 0L, participants: List<String> = emptyList()) = synchronized(this) {
        val isGroup  = participants.size > 1
        val threadId = if (knownThreadId > 0) knownThreadId
            else if (isGroup) SmsHelper.threadIdFor(ctx, participants)
            else SmsHelper.threadIdFor(ctx, setOf(sender))
        val senderName = SmsHelper.getContactName(ctx, sender)
        val name = if (isGroup)
            GroupNameStore.getName(ctx, participants)
                ?: participants.joinToString(", ") { SmsHelper.getContactName(ctx, it).substringBefore(" ") }
            else senderName
        val key = keyFor(sender, threadId, isGroup)

        // Accumulate messages for bundling
        pending.getOrPut(key) { mutableListOf() }.add(if (isGroup) "$senderName: $body" else body)
        val messages = pending[key]!!
        val now = System.currentTimeMillis()
        val justAlerted = now - (lastAlert[key] ?: 0L) in 0 until QUIET_MS
        if (!justAlerted) lastAlert[key] = now

        // Tapping the notification opens the exact conversation
        val openIntent = Intent(ctx, ConversationActivity::class.java).apply {
            putExtra("address", if (isGroup) participants.first() else sender)
            putExtra("contact_name", name)
            if (threadId > 0) putExtra("thread_id", threadId)
            if (isGroup) putStringArrayListExtra("participants", ArrayList(participants))
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            ctx, key.hashCode(), openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // MessagingStyle enables Samsung Buds and other wearables to read the message aloud,
        // announcing "SMS from [contact name]" as the service + sender.
        val person = Person.Builder().setName(name).build()
        val msgStyle = NotificationCompat.MessagingStyle(person)
            .setConversationTitle("SMS")
        messages.takeLast(6).forEach { msgStyle.addMessage(it, System.currentTimeMillis(), person) }

        val contentText = if (messages.size == 1) body else "${messages.size} new messages from $name"

        // Inline reply action
        val replyInput = RemoteInput.Builder(NotificationReplyReceiver.KEY_REPLY)
            .setLabel("Reply")
            .build()
        val replyIntent = Intent(ctx, NotificationReplyReceiver::class.java).apply {
            putExtra("address", sender)
            putExtra("thread_id", threadId)
            putExtra("contact_name", name)
        }
        val replyPi = PendingIntent.getBroadcast(
            ctx, key.hashCode() + 9000, replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_send, "Reply", replyPi)
            .addRemoteInput(replyInput)
            .setAllowGeneratedReplies(true)
            .setAuthenticationRequired(true)   // replying from the lock screen needs the phone unlocked
            .build()

        // Mark as Read action
        val markReadIntent = Intent(ctx, NotificationMarkReadReceiver::class.java).apply {
            putExtra("address", key)
            putExtra("thread_id", threadId)
        }
        val markReadPi = PendingIntent.getBroadcast(
            ctx, key.hashCode() + 9001, markReadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val markReadAction = NotificationCompat.Action.Builder(R.drawable.ic_clear, "Mark as Read", markReadPi)
            .setAuthenticationRequired(true)
            .build()

        val channelId = com.nexlink.app.ui.PrivateNotifications.smsChannel(
            ctx, NotificationPrefs.isPriorityContact(ctx, sender))

        val builder = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(notifIconRes(ctx))
            .setLargeIcon(buildAvatarIcon(name))
            .setContentTitle(name)
            .setContentText(contentText)
            .setStyle(msgStyle)
            .setContentIntent(pi)
            .apply { if (!isGroup) addAction(replyAction) }   // inline reply only knows 1:1
            .addAction(markReadAction)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setNumber(messages.size)
            .setOnlyAlertOnce(justAlerted)
            .setGroup("sms_${key.hashCode()}")
        com.nexlink.app.ui.PrivateNotifications.apply(
            ctx, builder, channelId, name, messages.size, pending.values.sumOf { it.size })

        ctx.getSystemService(NotificationManager::class.java)
            .notify(key.hashCode(), builder.build())
    }

    /** Called when the user opens the chat or marks it read. [key] comes from [keyFor]. */
    fun clearPending(ctx: Context, key: String) = synchronized(this) {
        pending.remove(key)
        lastAlert.remove(key)
        ctx.getSystemService(NotificationManager::class.java)
            .cancel(key.hashCode())
    }

    /** Called after an inline reply is sent — updates the notification to show "Replied". */
    fun notifyReplied(ctx: Context, sender: String, name: String, replyText: String) = synchronized(this) {
        val key = keyFor(sender, 0L, false)
        pending.remove(key)
        lastAlert.remove(key)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        // Show a brief "Replied" notification then auto-cancel
        val channelId = com.nexlink.app.ui.PrivateNotifications.channelFor(ctx, App.CH_SMS)
        val builder = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(notifIconRes(ctx))
            .setContentTitle(name)
            .setContentText("You: $replyText")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
        com.nexlink.app.ui.PrivateNotifications.apply(ctx, builder, channelId, name, 0, 0)
        nm.notify(key.hashCode(), builder.build())
    }

    fun notifIconRes(ctx: Context): Int = when (IconPrefs.getNotifIconIndex(ctx)) {
        1  -> R.drawable.ic_notif_custom_1
        2  -> R.drawable.ic_notif_custom_2
        3  -> R.drawable.ic_notif_custom_3
        4  -> R.drawable.ic_notif_custom_4
        5  -> R.drawable.ic_notif_custom_5
        6  -> R.drawable.ic_notif_custom_6
        7  -> R.drawable.ic_notif_custom_7
        8  -> R.drawable.ic_notif_custom_8
        9  -> R.drawable.ic_notif_custom_9
        10 -> R.drawable.ic_notif_custom_10
        else -> R.drawable.ic_notif_nexlink
    }

    private fun buildAvatarIcon(name: String): Bitmap {
        val size     = 128
        val bmp      = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas   = Canvas(bmp)
        val paint    = Paint(Paint.ANTI_ALIAS_FLAG)
        // Colour derived from the name so each contact gets a consistent colour
        val hue      = ((name.hashCode() and 0xFFFFFF) % 360).toFloat()
        val hsv      = floatArrayOf(hue, 0.55f, 0.75f)
        paint.color  = android.graphics.Color.HSVToColor(hsv)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color     = 0xFFFFFFFF.toInt()
        paint.textSize  = size * 0.46f
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        val initials = name.split(" ").take(2).joinToString("") { it.take(1).uppercase() }.ifBlank { "?" }
        val textY    = size / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(initials.take(2), size / 2f, textY, paint)
        return bmp
    }
}
