package com.nexlink.app.receivers

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import com.klinker.android.send_message.MmsReceivedReceiver

/**
 * Handles the MMS_RECEIVED broadcast fired by TransactionService (android-smsmms) after
 * the MMS PDU has been downloaded from the carrier MMSC and stored in content://mms.
 * The base class already handles: reading the temp file, calling DownloadRequest.persist()
 * to store the PDU, sending NotifyRespInd + AcknowledgeInd ACKs back to the MMSC, and
 * cleaning up the temp file.  We just need to notify the user.
 */
class NexLinkMmsReceivedReceiver : MmsReceivedReceiver() {

    override fun onMessageReceived(ctx: Context, messageUri: Uri?) {
        android.util.Log.d("NexLink_MMS", "onMessageReceived: uri=$messageUri")
        messageUri ?: return
        val id = ContentUris.parseId(messageUri)

        // Addr type 137 (0x89) = FROM in MMS PDU headers
        var sender = "Unknown"
        ctx.contentResolver.query(
            Uri.parse("content://mms/$id/addr"),
            arrayOf("address"), "type = 137", null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                sender = cursor.getString(0)
                    ?.substringBefore("/TYPE=")?.trim()?.ifBlank { null } ?: "Unknown"
            }
        }

        // Detect media type from parts for the notification preview
        var label = "📎 MMS"
        ctx.contentResolver.query(
            Uri.parse("content://mms/$id/part"),
            arrayOf("ct"), null, null, null
        )?.use { cursor ->
            var done = false
            while (cursor.moveToNext() && !done) {
                when {
                    cursor.getString(0)?.startsWith("image/") == true -> { label = "📷 Photo"; done = true }
                    cursor.getString(0)?.startsWith("video/") == true -> { label = "🎥 Video"; done = true }
                    cursor.getString(0)?.startsWith("audio/") == true -> { label = "🎤 Audio"; done = true }
                    cursor.getString(0)?.startsWith("text/plain") == true -> label = "Message"
                }
            }
        }

        // Skip phantom notifications where the sender couldn't be resolved and no real
        // content was detected — these are usually read-receipts or delivery reports.
        if (sender == "Unknown" && label == "📎 MMS") return

        if (com.nexlink.app.vault.Vault.isActive(ctx)) moveToVault(ctx, id, sender)

        SmsNotifier.notify(ctx, sender, label)
    }

    /**
     * This download path (android-smsmms) always writes into Android's database first. With the
     * private store on, copy the message into it and delete the original straight away.
     */
    private fun moveToVault(ctx: Context, id: Long, sender: String) {
        runCatching {
            val v = com.nexlink.app.vault.Vault
            val self = com.nexlink.app.db.SmsHelper.getSims(ctx).mapNotNull { it.number?.let { n -> v.addressKey(n) } }.toSet()
            val people = mutableListOf<String>()
            ctx.contentResolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address"),
                "type = 137 OR type = 151 OR type = 130", null, null)?.use { c ->
                while (c.moveToNext()) c.getString(0)?.substringBefore("/TYPE=")?.trim()
                    ?.takeIf { it.isNotBlank() && it != "insert-address-token" && v.addressKey(it) !in self }
                    ?.let { people += it }
            }
            if (people.isEmpty() && sender != "Unknown") people += sender
            val texts = mutableListOf<String>()
            val parts = mutableListOf<com.nexlink.app.vault.Vault.Part>()
            ctx.contentResolver.query(Uri.parse("content://mms/$id/part"),
                arrayOf("_id", "ct", "name", "text"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val ct = c.getString(1) ?: continue
                    if (ct == "application/smil") continue
                    if (ct.startsWith("text/")) { c.getString(3)?.trim()?.takeIf { it.isNotBlank() }?.let { texts += it }; continue }
                    val bytes = ctx.contentResolver.openInputStream(Uri.parse("content://mms/part/${c.getLong(0)}"))
                        ?.use { it.readBytes() } ?: continue
                    parts += com.nexlink.app.vault.Vault.Part(com.nexlink.app.vault.VaultMediaProvider.save(ctx, bytes), ct, c.getString(2))
                }
            }
            v.add(ctx, com.nexlink.app.vault.Vault.Msg(0, v.threadFor(ctx, people.distinctBy { v.addressKey(it) }),
                if (sender != "Unknown") sender else people.firstOrNull() ?: "", texts.joinToString("\n"),
                System.currentTimeMillis(), v.BOX_INBOX, read = false, isMms = true, parts = parts))
            ctx.contentResolver.delete(Uri.parse("content://mms/$id"), null, null)
        }.onFailure { android.util.Log.e("NexLink_MMS", "moveToVault failed: ${it.message}") }
    }

    override fun onError(ctx: Context, contentLocation: String) {
        android.util.Log.e("NexLink_MMS", "Download failed: $contentLocation")
    }
}
