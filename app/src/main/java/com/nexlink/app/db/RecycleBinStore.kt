package com.nexlink.app.db

import android.content.Context
import com.nexlink.shared.Conversation
import com.nexlink.shared.SmsMessage
import org.json.JSONArray
import org.json.JSONObject

data class DeletedConversation(
    val threadId: Long,
    val address: String,
    val contactName: String,
    val lastMessage: String,
    val timestamp: Long,
    val deletedAt: Long
)

data class DeletedMessage(
    val id: Long,
    val threadId: Long,
    val address: String,
    val body: String,
    val timestamp: Long,
    val isMms: Boolean,
    val deletedAt: Long
)

object RecycleBinStore {
    private const val PREFS      = "nx_recycle_bin"
    private const val KEY_CONVS  = "deleted_convs"
    private const val KEY_MSGS   = "deleted_msgs"
    private val EXPIRY_MS        = com.nexlink.app.vault.Vault.BIN_DAYS * 24L * 60 * 60 * 1000  // 7 days
    const val DAYS = com.nexlink.app.vault.Vault.BIN_DAYS

    // With the private store on, the bin IS the store: deleted messages are kept there (encrypted)
    // and restoring brings them back for real. The prefs-based list below is the pre-2.7.0 bin,
    // which could only remember what was deleted — Android's database had already lost it.
    private fun vault(ctx: Context) = com.nexlink.app.vault.Vault.isActive(ctx)

    fun restoreConversation(ctx: Context, threadId: Long) {
        if (vault(ctx)) com.nexlink.app.vault.Vault.restoreThread(ctx, threadId) else remove(ctx, threadId)
    }

    fun purgeConversation(ctx: Context, threadId: Long) {
        if (vault(ctx)) com.nexlink.app.vault.Vault.purgeThread(ctx, threadId) else remove(ctx, threadId)
    }

    fun restoreMessage(ctx: Context, id: Long) {
        if (vault(ctx)) com.nexlink.app.vault.Vault.restoreMessage(ctx, id)
    }

    fun purgeMessage(ctx: Context, id: Long) {
        if (vault(ctx)) com.nexlink.app.vault.Vault.purgeMessage(ctx, id)
        else saveMsgs(ctx, getMessages(ctx).filter { it.id != id })
    }

    /** True when Restore actually brings the message back. */
    fun canRestore(ctx: Context) = vault(ctx)

    // ── Conversations ──────────────────────────────────────────────────────────

    fun add(ctx: Context, conv: Conversation) {
        if (vault(ctx)) return
        val list = getAll(ctx).toMutableList()
        list.removeAll { it.threadId == conv.threadId }
        list.add(0, DeletedConversation(conv.threadId, conv.address, conv.contactName,
            conv.lastMessage, conv.timestamp, System.currentTimeMillis()))
        if (list.size > 100) list.subList(100, list.size).clear()
        saveConvs(ctx, list)
    }

    fun remove(ctx: Context, threadId: Long) {
        saveConvs(ctx, getAll(ctx).filter { it.threadId != threadId })
    }

    fun getAll(ctx: Context): List<DeletedConversation> {
        if (vault(ctx)) return com.nexlink.app.vault.Vault.binThreads(ctx).map {
            DeletedConversation(it.thread.id, it.thread.participants.firstOrNull() ?: "", it.name,
                it.thread.snippet, it.thread.date, it.thread.deletedAt)
        }
        val json = com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS).getString(KEY_CONVS, null)
            ?: return emptyList()
        val all = try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DeletedConversation(o.getLong("threadId"), o.getString("address"),
                    o.getString("contactName"), o.getString("lastMessage"),
                    o.getLong("timestamp"), o.getLong("deletedAt"))
            }
        } catch (_: Exception) { emptyList() }
        val cutoff = System.currentTimeMillis() - EXPIRY_MS
        val active = all.filter { it.deletedAt >= cutoff }
        if (active.size != all.size) saveConvs(ctx, active)
        return active
    }

    fun clear(ctx: Context) {
        if (vault(ctx)) { com.nexlink.app.vault.Vault.purgeBin(ctx, all = true); return }
        saveConvs(ctx, emptyList())
        saveMsgs(ctx, emptyList())
    }

    private fun saveConvs(ctx: Context, list: List<DeletedConversation>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("threadId", d.threadId); put("address", d.address)
                put("contactName", d.contactName); put("lastMessage", d.lastMessage)
                put("timestamp", d.timestamp); put("deletedAt", d.deletedAt)
            })
        }
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS).edit().putString(KEY_CONVS, arr.toString()).apply()
    }

    // ── Messages ───────────────────────────────────────────────────────────────

    fun addMessage(ctx: Context, msg: SmsMessage) {
        if (vault(ctx)) return
        val list = getMessages(ctx).toMutableList()
        list.removeAll { it.id == msg.id }
        list.add(0, DeletedMessage(msg.id, msg.threadId, msg.address, msg.body,
            msg.timestamp, msg.isMms, System.currentTimeMillis()))
        if (list.size > 500) list.subList(500, list.size).clear()
        saveMsgs(ctx, list)
    }

    fun getMessages(ctx: Context): List<DeletedMessage> {
        if (vault(ctx)) return com.nexlink.app.vault.Vault.binMessages(ctx).map {
            DeletedMessage(it.msg.id, it.msg.threadId, it.name.ifBlank { it.msg.address }, it.msg.body,
                it.msg.ts, it.msg.isMms, it.msg.deletedAt)
        }
        val json = com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS).getString(KEY_MSGS, null)
            ?: return emptyList()
        val all = try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DeletedMessage(o.getLong("id"), o.getLong("threadId"), o.getString("address"),
                    o.getString("body"), o.getLong("timestamp"), o.getBoolean("isMms"),
                    o.getLong("deletedAt"))
            }
        } catch (_: Exception) { emptyList() }
        val cutoff = System.currentTimeMillis() - EXPIRY_MS
        val active = all.filter { it.deletedAt >= cutoff }
        if (active.size != all.size) saveMsgs(ctx, active)
        return active
    }

    private fun saveMsgs(ctx: Context, list: List<DeletedMessage>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id); put("threadId", d.threadId); put("address", d.address)
                put("body", d.body); put("timestamp", d.timestamp)
                put("isMms", d.isMms); put("deletedAt", d.deletedAt)
            })
        }
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS).edit().putString(KEY_MSGS, arr.toString()).apply()
    }
}
