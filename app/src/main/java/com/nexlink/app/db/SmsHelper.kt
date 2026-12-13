package com.nexlink.app.db

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.nexlink.shared.Conversation
import com.nexlink.shared.SimInfo
import com.nexlink.shared.SmsMessage

private data class MmsPart(val uri: String, val mimeType: String, val name: String?, val textBody: String? = null)

object SmsHelper {

    // Shared by the UI and background loaders, so it must be thread-safe.
    private val contactCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    // Every saved phone number keyed by its last 9 digits, read in ONE query. Looking each number
    // up separately cost a query per chat on every list load, and two for numbers not in
    // contacts (which were never cached, so they were looked up again every time).
    @Volatile private var contactsByKey: Map<String, String>? = null

    /** Loads all contact numbers at once. Cheap to call again; refreshes the map. */
    fun preloadContacts(ctx: Context) {
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED) return
        val map = HashMap<String, String>()
        try {
            ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
                null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val num = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    map.putIfAbsent(addressKey(num), name)
                }
            }
        } catch (_: Exception) { return }
        contactsByKey = map
        contactCache.clear()
    }

    // ── Conversations ─────────────────────────────────────────────────────────

    private fun vault(ctx: Context) = com.nexlink.app.vault.Vault.isActive(ctx)

    /**
     * The chat for this set of people. With the private store on, chats live there and Android's
     * thread table is never touched (creating a thread there writes the numbers into it).
     */
    fun threadIdFor(ctx: Context, addresses: Collection<String>): Long =
        if (vault(ctx)) com.nexlink.app.vault.Vault.threadFor(ctx, addresses)
        else runCatching { Telephony.Threads.getOrCreateThreadId(ctx, addresses.toSet()) }.getOrDefault(0L)

    fun getConversations(ctx: Context, limit: Int = 500): List<Conversation> {
        if (vault(ctx)) return com.nexlink.app.vault.Vault.conversations(ctx, limit)
        return getProviderConversations(ctx, limit)
    }

    /** Conversations straight from Android's database — used by the one-time move. */
    internal fun getProviderConversations(ctx: Context, limit: Int = 500): List<Conversation> {
        val canonMap  = buildCanonicalAddressMap(ctx)
        val unreadMap = buildUnreadByThread(ctx)
        val selfKeys  = selfAddressKeys(ctx)
        val list      = mutableListOf<Conversation>()
        // Deduplicate: the same participants stored in different formats (0412… vs +61412…
        // vs 61412…) can end up as two threads. Key on *every* participant, so a group chat
        // is never collapsed into a 1:1 chat that happens to share its first member.
        val seenAt = mutableMapOf<String, Int>()
        try {
            ctx.contentResolver.query(
                Uri.parse("content://mms-sms/conversations?simple=true"),
                null, null, null, "date DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    if (limit > 0 && list.size >= limit) break
                    val tidIdx     = c.getColumnIndex("_id")
                    val dateIdx    = c.getColumnIndex("date")
                    val snippetIdx = c.getColumnIndex("snippet")
                    val recipIdx   = c.getColumnIndex("recipient_ids")
                    if (tidIdx < 0) continue
                    val threadId   = c.getLong(tidIdx)
                    val rawDate    = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                    val date       = if (rawDate < 1_000_000_000_000L) rawDate * 1000L else rawDate
                    val snippet    = if (snippetIdx >= 0) c.getString(snippetIdx) ?: "" else ""
                    val recipIds   = if (recipIdx >= 0) c.getString(recipIdx) ?: "" else ""
                    // Keep alphanumeric sender IDs ("Telstra", "MyGov", …) — they are real
                    // conversations, they just have no digits in the address.
                    var parts      = recipIds.trim().split(" ")
                        .mapNotNull { sid -> canonMap[sid.toLongOrNull() ?: -1L]?.trim() }
                        .filter { it.isNotBlank() }
                    // Whether the participants came from the canonical-address table. A thread it
                    // doesn't cover still has messages, so read the members off the thread itself —
                    // but that can only ever recover a partial set, and merging on a partial set is
                    // exactly what folded a group into a 1:1, so a recovered set is never deduped.
                    val resolved   = parts.isNotEmpty()
                    if (parts.isEmpty()) parts = addressesForThread(ctx, threadId, selfKeys)

                    // An empty shell of a thread (no participants, nothing ever said) is the one
                    // case worth skipping — otherwise a stale draft row would show as a chat.
                    if (parts.isEmpty() && snippet.isBlank() && date == 0L) continue

                    // Never drop a thread just because its participants could not be named. An
                    // outgoing-only group MMS resolves to nothing at all, and skipping it here is
                    // what made group chats disappear from the list; show it keyed on its thread id.
                    val key = if (resolved) parts.map { addressKey(it) }.sorted().joinToString("|")
                              else "thread:" + threadId
                    val at  = seenAt[key]
                    if (at != null) {
                        // Rows arrive newest-first, so the kept entry is the live one;
                        // just carry the duplicate thread's unread count across.
                        val kept = list[at]
                        list[at] = kept.copy(unreadCount = kept.unreadCount + (unreadMap[threadId] ?: 0))
                        continue
                    }

                    val primary    = parts.firstOrNull() ?: ""
                    val name       = when {
                        parts.size > 1  -> parts.joinToString(", ") { getContactName(ctx, it) }
                        parts.size == 1 -> getContactName(ctx, primary)
                        else            -> snippet.ifBlank { "Unknown sender" }
                    }
                    seenAt[key] = list.size
                    list += Conversation(
                        threadId    = threadId,
                        address     = primary,
                        participants = parts,
                        contactName = name,
                        lastMessage = snippet,
                        timestamp   = date,
                        unreadCount = unreadMap[threadId] ?: 0
                    )
                }
            }
        } catch (_: Exception) {}
        if (list.isEmpty()) return getConversationsFallback(ctx, limit)
        return list
    }

    /**
     * Every thread in Android's database with its participants — no de-duplication, so the
     * one-time move picks up messages from duplicate threads too (they merge by participants).
     */
    internal fun providerThreads(ctx: Context): List<Pair<Long, List<String>>> {
        val canon = buildCanonicalAddressMap(ctx)
        val self  = selfAddressKeys(ctx)
        val out = mutableListOf<Pair<Long, List<String>>>()
        try {
            ctx.contentResolver.query(Uri.parse("content://mms-sms/conversations?simple=true"),
                arrayOf("_id", "recipient_ids"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val tid = c.getLong(0)
                    var parts = (c.getString(1) ?: "").trim().split(" ")
                        .mapNotNull { canon[it.toLongOrNull() ?: -1L]?.trim() }.filter { it.isNotBlank() }
                    if (parts.isEmpty()) parts = addressesForThread(ctx, tid, self)
                    out += tid to parts
                }
            }
        } catch (_: Exception) {}
        return out
    }

    internal fun providerUnreadByThread(ctx: Context) = buildUnreadByThread(ctx)

    /**
     * An outgoing SMS the platform has accepted but not yet sent. A completed send moves the row
     * to MESSAGE_TYPE_SENT, so anything still here after a grace period never went out.
     */
    private fun isOutboundPending(type: Int) =
        type == Telephony.Sms.MESSAGE_TYPE_OUTBOX || type == Telephony.Sms.MESSAGE_TYPE_QUEUED

    /**
     * Collapses the many written forms of one address to a single comparable key.
     * Numbers reduce to their last 9 digits; alphanumeric sender IDs keep their text.
     */
    private fun addressKey(address: String): String {
        val digits = address.replace("[^\\d]".toRegex(), "")
        return when {
            digits.length >= 9  -> digits.takeLast(9)
            digits.isNotEmpty() -> digits
            else                -> address.trim().lowercase()
        }
    }

    /**
     * Recipient lookup for threads that the canonical-address table doesn't cover.
     *
     * For an MMS thread this must return *every* participant, not just whoever spoke last.
     * Reading only the sender collapsed a group onto that one member, so the dedup in
     * [getConversations] then merged the group into that member's 1:1 chat and the group
     * vanished — the same failure the participant-set key was meant to fix. An outgoing-only
     * group recovered nothing at all, because the FROM row of a message you sent is the literal
     * "insert-address-token", and the thread was then skipped outright.
     */
    private fun addressesForThread(ctx: Context, threadId: Long, selfKeys: Set<String>): List<String> {
        val found = LinkedHashSet<String>()
        try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS),
                "${Telephony.Sms.THREAD_ID} = ?", arrayOf(threadId.toString()),
                "${Telephony.Sms.DATE} DESC")?.use { c ->
                while (c.moveToNext() && found.size < 20)
                    c.getString(0)?.trim()?.takeIf { it.isNotBlank() }?.let { found += it }
            }
        } catch (_: Exception) {}
        // Always consult MMS too: a group thread's membership only exists there, and an SMS row
        // in the same thread names one person at a time.
        try {
            ctx.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID),
                "${Telephony.Mms.THREAD_ID} = ?", arrayOf(threadId.toString()),
                "${Telephony.Mms.DATE} DESC")?.use { c ->
                var scanned = 0
                while (c.moveToNext() && scanned < 20 && found.size < 20) {
                    scanned++
                    found += mmsAddresses(ctx, c.getLong(0))
                }
            }
        } catch (_: Exception) {}
        // Drop this device's own numbers. A group you sent to lists you among the addresses, and
        // keying on your own number would merge every such thread into a single row.
        return found.filter { addressKey(it) !in selfKeys }
    }

    /** Every address on one MMS — the sender (type 137 FROM) and each recipient (type 151 TO). */
    private fun mmsAddresses(ctx: Context, mmsId: Long): List<String> {
        val out = mutableListOf<String>()
        try {
            ctx.contentResolver.query(Uri.parse("content://mms/$mmsId/addr"),
                arrayOf("address"), "type = 137 OR type = 151", null, null)?.use { c ->
                while (c.moveToNext()) {
                    val a = c.getString(0)?.trim()
                    if (!a.isNullOrBlank() && a != "insert-address-token") out += a
                }
            }
        } catch (_: Exception) {}
        return out
    }

    /**
     * This device's own numbers in [addressKey] form, so the user can be excluded from a
     * participant list rebuilt out of raw MMS address rows.
     */
    private fun selfAddressKeys(ctx: Context): Set<String> {
        val keys = mutableSetOf<String>()
        try {
            getSims(ctx).forEach { sim ->
                sim.number?.trim()?.takeIf { it.isNotBlank() }?.let { keys += addressKey(it) }
            }
        } catch (_: Exception) {}
        keys += learnedSelfKeys(ctx)
        return keys
    }

    // ── This phone's own number, learned from incoming MMS ───────────────────
    //
    // Many SIMs don't store their own number, and READ_PHONE_STATE is never asked for, so
    // getSims() usually can't say which address on an MMS is "us". Left in, our own number
    // turns a 1:1 picture message into a two-person "group" — stored in a chat the
    // notification doesn't open, so the photo looks lost. An MMS addressed to exactly one
    // recipient was addressed to this phone, which tells us our number.

    private const val SELF_PREFS = "nexlink_self_numbers"

    private fun learnedSelfKeys(ctx: Context): Set<String> =
        runCatching { com.nexlink.app.vault.SecurePrefs.get(ctx, SELF_PREFS).getStringSet("keys", emptySet()) ?: emptySet() }
            .getOrDefault(emptySet())

    private fun learnSelf(ctx: Context, address: String) {
        val k = addressKey(address)
        val have = learnedSelfKeys(ctx)
        if (k in have) return
        runCatching {
            com.nexlink.app.vault.SecurePrefs.get(ctx, SELF_PREFS).edit()
                .putStringSet("keys", have + k).apply()
        }
    }

    /**
     * Everyone in an incoming MMS conversation except this phone: the sender, plus the other
     * recipients. [recipients] is the To + Cc list exactly as the PDU carries it (it includes us).
     */
    fun mmsParticipants(ctx: Context, sender: String?, recipients: List<String>): List<String> {
        val clean = recipients.map { it.substringBefore("/TYPE=").trim() }
            .filter { it.isNotBlank() && it != "insert-address-token" }
        val senderKey = sender?.let { addressKey(it) }
        val toUs = clean.filter { addressKey(it) != senderKey }.distinctBy { addressKey(it) }
        // Exactly one recipient: it's us. Remember it so group messages can drop it too.
        if (toUs.size == 1) learnSelf(ctx, toUs[0])
        val self = selfAddressKeys(ctx)
        val others = if (toUs.size == 1) emptyList() else toUs.filter { addressKey(it) !in self }
        return (listOfNotNull(sender?.takeIf { it.isNotBlank() }) + others).distinctBy { addressKey(it) }
    }

    private fun getConversationsFallback(ctx: Context, limit: Int): List<Conversation> {
        val list      = mutableListOf<Conversation>()
        val proj      = arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.THREAD_ID)
        val unreadMap = buildUnreadMap(ctx)
        val seen      = mutableSetOf<String>()
        try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, proj, null, null,
                "${Telephony.Sms.DATE} DESC")?.use { c ->
                while (c.moveToNext()) {
                    if (limit > 0 && seen.size >= limit) break
                    val addr = c.getString(0)?.trim()?.takeIf { it.isNotBlank() } ?: continue
                    if (!seen.add(addressKey(addr))) continue
                    list += Conversation(
                        threadId    = c.getLong(3),
                        address     = addr,
                        contactName = getContactName(ctx, addr),
                        lastMessage = c.getString(1) ?: "",
                        timestamp   = c.getLong(2),
                        unreadCount = unreadMap[addr] ?: 0
                    )
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun buildCanonicalAddressMap(ctx: Context): Map<Long, String> {
        val map = mutableMapOf<Long, String>()
        try {
            ctx.contentResolver.query(Uri.parse("content://mms-sms/canonical-addresses"),
                null, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val idIdx   = c.getColumnIndex("_id")
                    val addrIdx = c.getColumnIndex("address")
                    if (idIdx < 0 || addrIdx < 0) break
                    map[c.getLong(idIdx)] = c.getString(addrIdx) ?: continue
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun buildUnreadByThread(ctx: Context): Map<Long, Int> {
        val map = mutableMapOf<Long, Int>()
        fun addFrom(uri: Uri, threadCol: String) {
            try {
                ctx.contentResolver.query(uri, arrayOf(threadCol), "read = 0", null, null)
                    ?.use { c -> while (c.moveToNext()) { val t = c.getLong(0); map[t] = (map[t] ?: 0) + 1 } }
            } catch (_: Exception) {}
        }
        addFrom(Telephony.Sms.CONTENT_URI, Telephony.Sms.THREAD_ID)
        addFrom(Telephony.Mms.CONTENT_URI, Telephony.Mms.THREAD_ID)
        return map
    }

    private fun buildUnreadMap(ctx: Context): Map<String, Int> {
        val map = mutableMapOf<String, Int>()
        try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS),
                "${Telephony.Sms.READ} = 0", null, null)?.use { c ->
                while (c.moveToNext()) { val a = c.getString(0) ?: continue; map[a] = (map[a] ?: 0) + 1 }
            }
        } catch (_: Exception) {}
        return map
    }

    // ── Messages ──────────────────────────────────────────────────────────────

    fun getMessages(ctx: Context, address: String): List<SmsMessage> {
        if (vault(ctx)) {
            val v = com.nexlink.app.vault.Vault
            return v.messages(ctx, v.threadFor(ctx, listOf(address)))
        }
        val threadId = runCatching { Telephony.Threads.getOrCreateThreadId(ctx, address) }.getOrDefault(0L)
        return if (threadId > 0) getMessagesByThread(ctx, threadId, address)
               else (getSmsMessages(ctx, address) + getMmsMediaMessages(ctx, address)).sortedBy { it.timestamp }
    }

    fun getMessagesByThread(ctx: Context, threadId: Long, primaryAddress: String): List<SmsMessage> {
        if (vault(ctx)) return com.nexlink.app.vault.Vault.messages(ctx, threadId)
        return getProviderMessagesByThread(ctx, threadId, primaryAddress)
    }

    internal fun getProviderMessagesByThread(ctx: Context, threadId: Long, primaryAddress: String): List<SmsMessage> {
        val fromDb = (getSmsMessagesByThread(ctx, threadId) + getMmsMessagesByThread(ctx, threadId, primaryAddress))
            .sortedBy { it.timestamp }
        // Remove locally-stored sent entries that now appear in the real DB (Samsung wrote them back)
        SentMmsStore.dedup(ctx, primaryAddress, fromDb)
        val localSent = SentMmsStore.loadForAddress(ctx, primaryAddress)
        return (fromDb + localSent).sortedBy { it.timestamp }
    }

    private fun getSmsMessagesByThread(ctx: Context, threadId: Long): List<SmsMessage> {
        val list = mutableListOf<SmsMessage>()
        val proj = arrayOf(Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS,
                           Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE,
                           Telephony.Sms.STATUS)
        try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, proj,
                "${Telephony.Sms.THREAD_ID} = ?", arrayOf(threadId.toString()),
                "${Telephony.Sms.DATE} ASC")?.use { c ->
                while (c.moveToNext()) {
                    list += SmsMessage(
                        id             = c.getLong(0),
                        threadId       = c.getLong(1),
                        address        = c.getString(2) ?: "",
                        body           = c.getString(3) ?: "",
                        timestamp      = c.getLong(4),
                        isIncoming     = c.getInt(5) == Telephony.Sms.MESSAGE_TYPE_INBOX,
                        deliveryStatus = c.getInt(6),
                        isFailed       = c.getInt(5) == Telephony.Sms.MESSAGE_TYPE_FAILED,
                        isPendingSend  = isOutboundPending(c.getInt(5))
                    )
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun getMmsMessagesByThread(ctx: Context, threadId: Long, primaryAddress: String): List<SmsMessage> {
        val result = mutableListOf<SmsMessage>()
        try {
            // Step 1: fetch all MMS rows in this thread (1 query)
            data class MmsRow(val id: Long, val date: Long, val msgBox: Int)
            val rows = mutableListOf<MmsRow>()
            ctx.contentResolver.query(Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX),
                "${Telephony.Mms.THREAD_ID} = ?", arrayOf(threadId.toString()),
                "${Telephony.Mms.DATE} ASC")?.use { c ->
                while (c.moveToNext())
                    rows += MmsRow(c.getLong(0), c.getLong(1) * 1000L, c.getInt(2))
            }
            if (rows.isEmpty()) return result

            val ids  = rows.map { it.id }
            val idPh = ids.joinToString(",") { "?" }
            val idArgs = ids.map { it.toString() }.toTypedArray()

            // Step 2: batch-fetch all parts (1 query instead of N)
            // mediaPartsMap stores ALL parts per MMS so multi-image messages render every photo.
            val mediaPartsMap = mutableMapOf<Long, MutableList<MmsPart>>()
            val textPartMap   = mutableMapOf<Long, MmsPart>()
            ctx.contentResolver.query(
                Uri.parse("content://mms/part"),
                arrayOf("mid", Telephony.Mms.Part._ID, Telephony.Mms.Part.CONTENT_TYPE,
                        Telephony.Mms.Part.NAME, "text"),
                "mid IN ($idPh)", idArgs, null)?.use { c ->
                while (c.moveToNext()) {
                    val mid = c.getLong(0); val ct = c.getString(2) ?: continue
                    if (ct == "application/smil") continue
                    val partUri = "content://mms/part/${c.getLong(1)}"
                    if (ct.startsWith("text/")) {
                        if (!textPartMap.containsKey(mid)) {
                            val inline = c.getString(4)?.takeIf { it.isNotBlank() }
                                ?: readTextFromUri(ctx, Uri.parse(partUri))
                            textPartMap[mid] = MmsPart(partUri, ct, c.getString(3), inline)
                        }
                    } else {
                        mediaPartsMap.getOrPut(mid) { mutableListOf() }
                            .add(MmsPart(partUri, ct, c.getString(3)))
                    }
                }
            }

            // Step 3: batch-fetch sender addresses for incoming messages (1 query instead of N)
            val senderMap = mutableMapOf<Long, String>()
            val inIds = ids.filter { id -> rows.first { it.id == id }.msgBox == Telephony.Mms.MESSAGE_BOX_INBOX }
            if (inIds.isNotEmpty()) {
                val inPh   = inIds.joinToString(",") { "?" }
                val inArgs = inIds.map { it.toString() }.toTypedArray()
                try {
                    ctx.contentResolver.query(
                        Uri.parse("content://mms/addr"),
                        arrayOf("msg_id", "address"),
                        "msg_id IN ($inPh) AND type = 137", inArgs, null)?.use { c ->
                        while (c.moveToNext()) {
                            val addr = c.getString(1)
                            if (!addr.isNullOrBlank() && addr != "insert-address-token")
                                senderMap.putIfAbsent(c.getLong(0), addr)
                        }
                    }
                } catch (_: Exception) {
                    // Fallback: per-row query if batch addr query unsupported
                    for (id in inIds) {
                        getMmsSenderAddress(ctx, id)?.let { senderMap[id] = it }
                    }
                }
            }

            // Step 4: assemble results
            for (row in rows) {
                val mediaParts = mediaPartsMap[row.id] ?: emptyList()
                val textPart   = textPartMap[row.id]
                val isIn       = row.msgBox == Telephony.Mms.MESSAGE_BOX_INBOX
                val failed     = row.msgBox == Telephony.Mms.MESSAGE_BOX_FAILED
                val pending    = row.msgBox == Telephony.Mms.MESSAGE_BOX_OUTBOX
                val senderAddr = if (isIn) senderMap[row.id] else null

                if (mediaParts.isNotEmpty()) {
                    // Emit one bubble per media part — handles multi-image MMS properly.
                    // Extra parts get synthetic negative IDs so DiffUtil treats them as distinct.
                    mediaParts.forEachIndexed { idx, mediaPart ->
                        val isVoice = mediaPart.mimeType.startsWith("audio/")
                        val body = when {
                            isVoice                                  -> "🎤 Voice message"
                            mediaPart.mimeType.startsWith("image/") -> ""
                            mediaPart.mimeType.startsWith("video/") -> "🎬 Video"
                            else                                     -> "📎 ${mediaPart.name ?: "File"}"
                        }
                        result += SmsMessage(
                            id         = if (idx == 0) row.id else -(row.id + idx.toLong() * 1_000_000L),
                            threadId   = threadId,
                            address    = senderAddr ?: primaryAddress,
                            body       = body,
                            timestamp  = row.date + idx,  // 1 ms offset preserves display order
                            isIncoming = isIn,
                            senderName = senderAddr?.let { getContactName(ctx, it) },
                            isMms      = true,
                            isVoice    = isVoice,
                            mediaUri   = mediaPart.uri,
                            mimeType   = mediaPart.mimeType,
                            isFailed   = failed,
                            isPendingSend = pending
                        )
                    }
                    // Text caption emitted once, after the last image bubble
                    if (textPart != null) {
                        val caption = textPart.textBody?.takeIf { it.isNotBlank() }
                            ?: readTextFromUri(ctx, Uri.parse(textPart.uri)).takeIf { it.isNotBlank() }
                        if (caption != null) {
                            result += SmsMessage(
                                id         = -row.id,
                                threadId   = threadId,
                                address    = senderAddr ?: primaryAddress,
                                body       = caption,
                                timestamp  = row.date + mediaParts.size,
                                isIncoming = isIn,
                                senderName = senderAddr?.let { getContactName(ctx, it) },
                                isMms      = true,
                                isFailed   = failed,
                                isPendingSend = pending
                            )
                        }
                    }
                } else if (textPart != null) {
                    // Text-only MMS
                    val text = textPart.textBody?.takeIf { it.isNotBlank() }
                        ?: readTextFromUri(ctx, Uri.parse(textPart.uri)).takeIf { it.isNotBlank() }
                        ?: continue  // skip genuinely empty text MMS (delivery reports etc.)
                    result += SmsMessage(
                        id         = row.id,
                        threadId   = threadId,
                        address    = senderAddr ?: primaryAddress,
                        body       = text,
                        timestamp  = row.date,
                        isIncoming = isIn,
                        senderName = senderAddr?.let { getContactName(ctx, it) },
                        isMms      = true,
                        isFailed   = failed,
                        isPendingSend = pending
                    )
                }
            }
        } catch (_: Exception) {}
        return result
    }

    private fun readTextFromUri(ctx: Context, uri: Uri): String = try {
        ctx.contentResolver.openInputStream(uri)?.use { it.reader().readText().trim() } ?: ""
    } catch (_: Exception) { "" }

    private fun getMmsSenderAddress(ctx: Context, mmsId: Long): String? {
        ctx.contentResolver.query(Uri.parse("content://mms/$mmsId/addr"),
            arrayOf("address"), "type = 137", null, null)?.use { c ->
            if (c.moveToFirst()) {
                val a = c.getString(0)
                if (!a.isNullOrBlank() && a != "insert-address-token") return a
            }
        }
        return null
    }

    // Legacy address-based MMS fetch (fallback when thread_id unavailable)
    private fun getMmsMediaMessages(ctx: Context, address: String): List<SmsMessage> {
        val result = mutableListOf<SmsMessage>()
        try {
            val variants      = buildAddressVariants(address)
            val placeholders  = variants.joinToString(",") { "?" }
            val mmsIds        = mutableSetOf<Long>()
            ctx.contentResolver.query(Uri.parse("content://mms/addr"), arrayOf("mid"),
                "address IN ($placeholders)", variants.toTypedArray(), null)
                ?.use { c -> while (c.moveToNext()) mmsIds.add(c.getLong(0)) }
            if (mmsIds.isEmpty()) return result
            val idPh = mmsIds.joinToString(",") { "?" }
            ctx.contentResolver.query(Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX),
                "_id IN ($idPh)", mmsIds.map { it.toString() }.toTypedArray(),
                "${Telephony.Mms.DATE} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val mmsId   = c.getLong(0)
                    val date    = c.getLong(1) * 1000L
                    val isIn    = c.getInt(2) == Telephony.Mms.MESSAGE_BOX_INBOX
                    val part    = getMmsFirstMediaPart(ctx, mmsId) ?: continue
                    val isVoice = part.mimeType.startsWith("audio/")
                    val body = when {
                        part.mimeType == "text/plain"      -> part.textBody ?: ""
                        isVoice                             -> "🎤 Voice message"
                        part.mimeType.startsWith("image/") -> ""
                        part.mimeType.startsWith("video/") -> "🎬 Video"
                        else                               -> "📎 ${part.name ?: "File"}"
                    }
                    result += SmsMessage(mmsId, address = address, body = body, timestamp = date,
                        isIncoming = isIn, isMms = true, isVoice = isVoice,
                        mediaUri = if (part.mimeType == "text/plain") null else part.uri,
                        mimeType = if (part.mimeType == "text/plain") null else part.mimeType)
                }
            }
        } catch (_: Exception) {}
        return result
    }

    private fun getSmsMessages(ctx: Context, address: String): List<SmsMessage> {
        val list = mutableListOf<SmsMessage>()
        val proj = arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                           Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.STATUS)
        try {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, proj,
                "${Telephony.Sms.ADDRESS} = ?", arrayOf(address),
                "${Telephony.Sms.DATE} ASC")?.use { c ->
                while (c.moveToNext()) {
                    list += SmsMessage(
                        id         = c.getLong(0),
                        address    = c.getString(1) ?: address,
                        body       = c.getString(2) ?: "",
                        timestamp  = c.getLong(3),
                        isIncoming = c.getInt(4) == Telephony.Sms.MESSAGE_TYPE_INBOX,
                        deliveryStatus = c.getInt(5),
                        isFailed   = c.getInt(4) == Telephony.Sms.MESSAGE_TYPE_FAILED,
                        isPendingSend = isOutboundPending(c.getInt(4))
                    )
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun buildAddressVariants(address: String): List<String> {
        val digits   = address.replace("[^\\d]".toRegex(), "")
        val variants = mutableSetOf(address)
        if (digits.length >= 9) {
            variants += digits
            variants += digits.takeLast(9)
            if (digits.startsWith("61") && digits.length > 9) {
                variants += "0${digits.drop(2)}"; variants += "+$digits"
            } else if (digits.startsWith("0") && digits.length == 10) {
                variants += "61${digits.drop(1)}"; variants += "+61${digits.drop(1)}"
            }
        }
        return variants.toList()
    }

    private fun getMmsFirstMediaPart(ctx: Context, mmsId: Long): MmsPart? {
        var textFallback: MmsPart? = null
        ctx.contentResolver.query(Uri.parse("content://mms/part"),
            arrayOf(Telephony.Mms.Part._ID, Telephony.Mms.Part.CONTENT_TYPE, Telephony.Mms.Part.NAME, "text"),
            "mid = ?", arrayOf(mmsId.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                val ct = c.getString(1) ?: continue
                if (ct == "application/smil") continue
                if (ct.startsWith("text/")) {
                    if (textFallback == null)
                        textFallback = MmsPart("content://mms/part/${c.getLong(0)}", ct, c.getString(2), c.getString(3) ?: "")
                    continue
                }
                return MmsPart("content://mms/part/${c.getLong(0)}", ct, c.getString(2))
            }
        }
        return textFallback
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    fun deleteMessage(ctx: Context, id: Long, isMms: Boolean) {
        if (vault(ctx)) { com.nexlink.app.vault.Vault.deleteMessage(ctx, id); return }
        try {
            val uri = if (isMms) Telephony.Mms.CONTENT_URI else Telephony.Sms.CONTENT_URI
            ctx.contentResolver.delete(uri, "_id = ?", arrayOf(id.toString()))
        } catch (_: Exception) {}
    }

    fun deleteThread(ctx: Context, threadId: Long) {
        if (vault(ctx)) { com.nexlink.app.vault.Vault.deleteThread(ctx, threadId); return }
        try {
            ctx.contentResolver.delete(Uri.parse("content://mms-sms/conversations/$threadId"), null, null)
        } catch (_: Exception) {}
    }

    // ── Drawer helpers (media + files for thread) ─────────────────────────────

    fun getMediaUrisForThread(ctx: Context, threadId: Long): List<String> {
        if (vault(ctx)) return com.nexlink.app.vault.Vault.mediaForThread(ctx, threadId)
        val result = mutableListOf<String>()
        try {
            val mmsIds = mutableListOf<Long>()
            ctx.contentResolver.query(Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms._ID), "${Telephony.Mms.THREAD_ID} = ?",
                arrayOf(threadId.toString()), null)?.use { c ->
                while (c.moveToNext()) mmsIds.add(c.getLong(0))
            }
            if (mmsIds.isEmpty()) return result
            val ph = mmsIds.joinToString(",") { "?" }
            ctx.contentResolver.query(Uri.parse("content://mms/part"),
                arrayOf(Telephony.Mms.Part._ID, Telephony.Mms.Part.CONTENT_TYPE),
                "mid IN ($ph)", mmsIds.map { it.toString() }.toTypedArray(), null)?.use { c ->
                val idIdx = c.getColumnIndex(Telephony.Mms.Part._ID)
                val ctIdx = c.getColumnIndex(Telephony.Mms.Part.CONTENT_TYPE)
                while (c.moveToNext()) {
                    val ct = c.getString(ctIdx) ?: continue
                    if (ct.startsWith("image/") || ct.startsWith("video/"))
                        result.add("content://mms/part/${c.getLong(idIdx)}")
                }
            }
        } catch (_: Exception) {}
        return result
    }

    fun getFilesForThread(ctx: Context, threadId: Long): List<Pair<String, String>> {
        if (vault(ctx)) return com.nexlink.app.vault.Vault.filesForThread(ctx, threadId)
        val result = mutableListOf<Pair<String, String>>()
        try {
            val mmsIds = mutableListOf<Long>()
            ctx.contentResolver.query(Telephony.Mms.CONTENT_URI,
                arrayOf(Telephony.Mms._ID), "${Telephony.Mms.THREAD_ID} = ?",
                arrayOf(threadId.toString()), null)?.use { c ->
                while (c.moveToNext()) mmsIds.add(c.getLong(0))
            }
            if (mmsIds.isEmpty()) return result
            val ph = mmsIds.joinToString(",") { "?" }
            ctx.contentResolver.query(Uri.parse("content://mms/part"),
                arrayOf(Telephony.Mms.Part._ID, Telephony.Mms.Part.CONTENT_TYPE, Telephony.Mms.Part.NAME),
                "mid IN ($ph)", mmsIds.map { it.toString() }.toTypedArray(), null)?.use { c ->
                val idIdx   = c.getColumnIndex(Telephony.Mms.Part._ID)
                val ctIdx   = c.getColumnIndex(Telephony.Mms.Part.CONTENT_TYPE)
                val nameIdx = c.getColumnIndex(Telephony.Mms.Part.NAME)
                while (c.moveToNext()) {
                    val ct = c.getString(ctIdx) ?: continue
                    if (ct.startsWith("image/") || ct.startsWith("video/") ||
                        ct == "application/smil" || ct.startsWith("text/")) continue
                    val name = c.getString(nameIdx) ?: "file"
                    result.add(Pair("content://mms/part/${c.getLong(idIdx)}", name))
                }
            }
        } catch (_: Exception) {}
        return result
    }

    // ── Send ──────────────────────────────────────────────────────────────────

    fun fixStuckPendingMessages(ctx: Context) {
        if (vault(ctx)) return
        try {
            ctx.contentResolver.update(
                Telephony.Sms.CONTENT_URI,
                ContentValues().apply { put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_NONE) },
                "${Telephony.Sms.TYPE} = ? AND ${Telephony.Sms.STATUS} = ? AND ${Telephony.Sms.DATE} < ?",
                arrayOf(
                    Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                    Telephony.Sms.STATUS_PENDING.toString(),
                    (System.currentTimeMillis() - 30_000L).toString()
                )
            )
        } catch (_: Exception) {}
    }

    /**
     * Sends a message the user wrote: encrypts it if this chat has a secure session, then sends.
     * Every path that sends user text (compose, watch, notification reply, bridge, broadcasts)
     * should come through here so they all encrypt the same way.
     */
    fun sendText(ctx: Context, address: String, text: String, subscriptionId: Int = -1): Long {
        val wire = CryptoStore.outgoing(ctx, address, text)
        return sendSms(ctx, address, wire ?: text, subscriptionId, display = text, encrypted = wire != null)
    }

    /**
     * Sends an SMS (auto-splitting long bodies) and returns the stored row id (or -1).
     * [display] is what to keep in the chat when [body] is ciphertext; [store] = false sends
     * without keeping a copy (key exchanges are protocol traffic, not conversation).
     */
    fun sendSms(ctx: Context, address: String, body: String, subscriptionId: Int = -1,
                display: String = body, store: Boolean = true, encrypted: Boolean = false): Long {
        // Callers reached from outside the compose screen (Wear, RespondViaMessageService) don't
        // check SEND_SMS first, and the dispatch below would throw SecurityException at them. Fail
        // legibly instead, and before the row is inserted so the thread shows no phantom sent message.
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.SEND_SMS)
                != PackageManager.PERMISSION_GRANTED) {
            DebugLog.log(ctx, DebugLog.CAT_ERROR, address, "SMS not sent · SEND_SMS not granted")
            return -1L
        }

        // Insert with STATUS_NONE (single tick) — SmsSentReceiver upgrades to FAILED on error,
        // SmsDeliveredReceiver upgrades to COMPLETE (double tick) on carrier delivery report.
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address); put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT); put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_NONE)
        }
        val inVault = vault(ctx)
        val msgId: Long = when {
            !store -> -1L
            inVault -> {
                val v = com.nexlink.app.vault.Vault
                v.add(ctx, com.nexlink.app.vault.Vault.Msg(0, v.threadFor(ctx, listOf(address)), address, display,
                    System.currentTimeMillis(), v.BOX_SENT, v.STATUS_NONE, read = true, encrypted = encrypted))
            }
            else -> {
                val msgUri = try { ctx.contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, values) } catch (_: Exception) { null }
                msgUri?.lastPathSegment?.toLongOrNull() ?: -1L
            }
        }

        // sendTextMessage only carries a single ≤160-char segment (≤70 with any Unicode) and does
        // not auto-split, so an over-length body was silently never leaving the radio.
        val sm    = getSmsManager(ctx, subscriptionId)
        val parts = sm.divideMessage(body)
        val base  = (msgId and Int.MAX_VALUE.toLong()).toInt()
        val flags = android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT

        fun bc(action: String, reqCode: Int, tagRow: Boolean) = android.app.PendingIntent.getBroadcast(
            ctx.applicationContext, reqCode,
            android.content.Intent("${ctx.packageName}.$action").setPackage(ctx.packageName)
                .apply { if (tagRow) { putExtra("message_id", msgId); putExtra("vault", inVault) } },
            flags)

        if (parts.size <= 1) {
            val sentIntent     = if (msgId > 0) bc("SMS_SENT",      base xor 0x10000, true) else null
            val deliveryIntent = if (msgId > 0) bc("SMS_DELIVERED", base,             true) else null
            sm.sendTextMessage(address, null, body, sentIntent, deliveryIntent)
        } else {
            // Only the LAST part carries the row-status callback, so one dropped middle part
            // doesn't flip the whole row to FAILED before the tail even tries.
            val sentIntents = ArrayList<android.app.PendingIntent>(parts.size)
            val deldIntents = ArrayList<android.app.PendingIntent>(parts.size)
            for (i in parts.indices) {
                val last = i == parts.size - 1
                sentIntents.add(if (msgId > 0 && last) bc("SMS_SENT",      base xor 0x10000,  true)
                                else                   bc("SMS_SENT_PART", base + 0x20000 + i, false))
                deldIntents.add(if (msgId > 0 && last) bc("SMS_DELIVERED",      base,           true)
                                else                   bc("SMS_DELIVERED_PART", base + 0x40000 + i, false))
            }
            sm.sendMultipartTextMessage(address, null, parts, sentIntents, deldIntents)
        }

        DebugLog.log(ctx, DebugLog.CAT_SENT, address,
            "SMS queued · ${body.length} chars · ${parts.size} part(s) · row=$msgId" +
            (if (encrypted) " · 🔒" else "") + (if (!store) " · not stored" else "") +
            (if (subscriptionId >= 0) " · subId=$subscriptionId" else ""))
        return msgId
    }

    /**
     * Sends [text] to a group. Encrypted per member when this phone has per-message keys with
     * every one of them (see [GroupCrypto]); normal text otherwise. [keep] = false sends without
     * a copy in the chat (reactions).
     */
    fun sendGroupText(ctx: Context, threadId: Long, participants: List<String>, text: String, subId: Int = -1,
                      keep: Boolean = true): Long {
        val tid = if (threadId > 0) threadId else threadIdFor(ctx, participants)
        if (tid <= 0) throw Exception("Cannot resolve thread")
        val sealed = GroupCrypto.seal(ctx, participants, text)
        val parts = listOf(MmsPduBuilder.Part("text/plain", (sealed ?: text).toByteArray(Charsets.UTF_8)))
        sendViaMms(ctx, participants, parts, subId, display = text, encrypted = sealed != null, keep = keep)
        if (sealed != null) DebugLog.log(ctx, DebugLog.CAT_CRYPTO, participants.joinToString(","),
            "Group message encrypted for ${participants.size} members")
        return tid
    }

    fun sendVoiceMms(ctx: Context, to: String, audioFile: java.io.File, subId: Int = -1) {
        val parts = listOf(MmsPduBuilder.Part("audio/amr", audioFile.readBytes()))
        sendViaMms(ctx, listOf(to), parts, subId)
    }

    /**
     * Several attachments in ONE message — photos, videos, or a mix.
     *
     * Every part used to be labelled "image/jpeg" regardless of what it was,
     * which is fine while only photos can be picked and wrong the moment a
     * video can: the receiving phone is told the bytes are a JPEG and renders a
     * broken image rather than a video. The type is now resolved per URI and
     * carried through, and compressForMms already returns non-images untouched.
     */
    fun sendMultipleMediaMms(ctx: Context, to: String, uris: List<android.net.Uri>,
                             subId: Int = -1, extraRecipients: List<String> = emptyList()) {
        val recipients = (listOf(to) + extraRecipients).distinct()
        val parts = uris.mapNotNull { uri ->
            runCatching {
                val declared = ctx.contentResolver.getType(uri) ?: "image/jpeg"
                val (data, effectiveMime) = compressForMms(ctx, uri, declared)
                MmsPduBuilder.Part(effectiveMime, data)
            }.getOrNull()
        }
        if (parts.isEmpty()) throw Exception("None of those could be read")
        sendViaMms(ctx, recipients, parts, subId)
    }

    @Deprecated("Use sendMultipleMediaMms — this one labelled every part image/jpeg",
        ReplaceWith("sendMultipleMediaMms(ctx, to, uris, subId, extraRecipients)"))
    fun sendMultipleImagesMms(ctx: Context, to: String, uris: List<android.net.Uri>,
                              subId: Int = -1, extraRecipients: List<String> = emptyList()) =
        sendMultipleMediaMms(ctx, to, uris, subId, extraRecipients)

    fun sendMediaMms(ctx: Context, to: String, mediaUri: android.net.Uri, mimeType: String,
                     subId: Int = -1, extraRecipients: List<String> = emptyList()) {
        val recipients = (listOf(to) + extraRecipients).distinct()
        val (data, effectiveMime) = compressForMms(ctx, mediaUri, mimeType)
        android.util.Log.d("NexLink_MMS", "sendMediaMms: to=$to mime=$effectiveMime bytes=${data.size}")
        val parts = listOf(MmsPduBuilder.Part(effectiveMime, data))
        sendViaMms(ctx, recipients, parts, subId)
    }

    /**
     * Compresses images to fit within the MMS carrier limit. Non-image types are returned as-is.
     * Returns compressed bytes and effective MIME type (always image/jpeg for images).
     * Large photos are automatically downsampled rather than rejected.
     */
    private fun compressForMms(ctx: Context, mediaUri: android.net.Uri, mimeType: String): Pair<ByteArray, String> {
        val raw = ctx.contentResolver.openInputStream(mediaUri)?.use { it.readBytes() }
            ?: throw Exception("Cannot read media file")

        if (!mimeType.startsWith("image/")) return Pair(raw, mimeType)

        val MAX_BYTES = 1_100_000  // 1.1 MB — within most carriers' 1.2 MB limit
        val MAX_DIM   = 1920       // full HD is plenty for MMS

        // Decode bounds only to find initial sampling factor
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)

        var sample = 1
        var w = bounds.outWidth; var h = bounds.outHeight
        while (w > MAX_DIM || h > MAX_DIM) { sample *= 2; w /= 2; h /= 2 }

        var bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return Pair(raw, mimeType)

        var quality = 85
        var result: ByteArray
        do {
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, baos)
            result = baos.toByteArray()
            quality -= 10
        } while (result.size > MAX_BYTES && quality >= 20)

        // If quality floor reached and still over limit, geometric downscale to fit
        if (result.size > MAX_BYTES) {
            val ratio = kotlin.math.sqrt(MAX_BYTES.toDouble() / result.size).toFloat()
            val w2 = (bmp.width * ratio).toInt().coerceAtLeast(240)
            val h2 = (bmp.height * ratio).toInt().coerceAtLeast(240)
            val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, w2, h2, true)
            bmp.recycle()
            bmp = scaled
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, baos)
            result = baos.toByteArray()
        }

        bmp.recycle()
        android.util.Log.d("NexLink_MMS", "compressForMms: ${raw.size / 1024}KB → ${result.size / 1024}KB (q=${quality + 10})")
        return Pair(result, "image/jpeg")
    }

    @Suppress("DEPRECATION")
    private fun sendViaMms(ctx: Context, recipients: List<String>, parts: List<MmsPduBuilder.Part>,
                           subId: Int, display: String? = null, encrypted: Boolean = false,
                           keep: Boolean = true) {
        val txId = MmsPduBuilder.generateTxId()

        // The local row goes in FIRST, before anything that can fail.
        //
        // This used to run after the PDU was built, and a build failure did
        // `return` — not throw. The caller therefore saw a normal return, called
        // loadMessages(), and the optimistic row was replaced by a database that
        // had nothing in it. The message vanished when you left the conversation
        // and came back, the recipient never got it, and NOTHING said so: no
        // exception, no toast, only a DebugLog line nobody reads.
        //
        // Inserting first means every attempt leaves a visible row, exactly as
        // sendSms has always done, and a failure marks that row FAILED — which
        // the conversation already renders and already offers to retry.
        val threadId = threadIdFor(ctx, recipients)
        val inVault = vault(ctx)

        val outboxId: Long = if (!keep) -1L else if (inVault) runCatching {
            val v = com.nexlink.app.vault.Vault
            // [display] is the plain text when the wire text is a sealed group message.
            val text = display ?: parts.filter { it.contentType.startsWith("text/") }.joinToString("\n") { String(it.bytes, Charsets.UTF_8) }
            val media = parts.filterNot { it.contentType.startsWith("text/") }.map {
                com.nexlink.app.vault.Vault.Part(com.nexlink.app.vault.VaultMediaProvider.save(ctx, it.bytes), it.contentType, outboxPartName(it.contentType))
            }
            v.add(ctx, com.nexlink.app.vault.Vault.Msg(0, threadId, recipients.first(), text, System.currentTimeMillis(),
                v.BOX_OUTBOX, read = true, isMms = true, parts = media, encrypted = encrypted))
        }.getOrDefault(-1L) else {
            val outboxUri = runCatching { insertToOutbox(ctx, recipients, parts, txId, threadId) }.getOrNull()
            outboxUri?.lastPathSegment?.toLongOrNull() ?: -1L
        }
        android.util.Log.d("NexLink_MMS", "sendViaMms: outbox row=$outboxId vault=$inVault threadId=$threadId")

        val pduBytes = try {
            MmsPduBuilder.build(ctx, recipients, parts, txId)
        } catch (e: Throwable) {
            android.util.Log.e("NexLink_MMS", "sendViaMms: PduComposer FAILED", e)
            DebugLog.log(ctx, DebugLog.CAT_ERROR, recipients.joinToString(","),
                "MMS build failed: ${e.message}")
            markMmsFailed(ctx, outboxId)
            // THROW. A silent return here is what made the message disappear.
            throw Exception("That message could not be prepared: ${e.message}")
        }
        DebugLog.log(ctx, DebugLog.CAT_SENT, recipients.joinToString(","),
            "MMS queued · ${parts.size} part(s) [${parts.joinToString { it.contentType }}] · " +
            "${pduBytes.size} B · txId=$txId")
        android.util.Log.d("NexLink_MMS", "sendViaMms: recipients=$recipients txId=$txId pdu=${pduBytes.size}B subId=$subId")

        val contentUri = MmsFileProvider.writePdu(ctx, pduBytes)
        android.util.Log.d("NexLink_MMS", "sendViaMms: pdu uri=$contentUri")

        @Suppress("DEPRECATION")
        val configOverrides = android.os.Bundle().apply {
            putBoolean(android.telephony.SmsManager.MMS_CONFIG_GROUP_MMS_ENABLED, true)
            putInt(android.telephony.SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 1_200_000)
        }
        getSmsManager(ctx, subId).sendMultimediaMessage(
            ctx.applicationContext, contentUri, null, configOverrides, makeSentIntent(ctx, outboxId))
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({ java.io.File(ctx.cacheDir, contentUri.lastPathSegment ?: "").delete() }, 180_000L)
    }

    /**
     * Flip an outbox row to FAILED so it stays visible and retryable.
     *
     * The conversation already renders MESSAGE_BOX_FAILED as a failed message
     * with a retry, so a dispatch that cannot even start should land there
     * rather than leaving the user with nothing to look at or act on.
     */
    private fun markMmsFailed(ctx: Context, outboxId: Long) {
        if (outboxId <= 0) return
        if (vault(ctx)) {
            com.nexlink.app.vault.Vault.setStatus(ctx, outboxId, box = com.nexlink.app.vault.Vault.BOX_FAILED); return
        }
        runCatching {
            ctx.contentResolver.update(
                android.content.ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, outboxId),
                ContentValues().apply {
                    put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_FAILED)
                }, null, null)
        }
    }

    private fun insertToOutbox(ctx: Context, recipients: List<String>,
                               parts: List<MmsPduBuilder.Part>, txId: String,
                               threadId: Long = 0L): Uri {
        val mmsUri = ctx.contentResolver.insert(Telephony.Mms.CONTENT_URI, ContentValues().apply {
            put(Telephony.Mms.MESSAGE_TYPE,  128)   // M-Send.req = 0x80
            put(Telephony.Mms.MESSAGE_BOX,   Telephony.Mms.MESSAGE_BOX_OUTBOX)
            put(Telephony.Mms.CONTENT_TYPE,  "application/vnd.wap.multipart.related")
            put(Telephony.Mms.DATE,          System.currentTimeMillis() / 1000L)
            put(Telephony.Mms.READ,          1)
            put("tr_id",                     txId)
            if (threadId > 0) put(Telephony.Mms.THREAD_ID, threadId)
        }) ?: throw Exception("insertToOutbox: insert failed")

        val id      = android.content.ContentUris.parseId(mmsUri)
        val addrUri = Uri.parse("content://mms/$id/addr")
        val partUri = Uri.parse("content://mms/$id/part")

        // FROM address
        ctx.contentResolver.insert(addrUri, ContentValues().apply {
            put("address", "insert-address-token"); put("type", 137); put("charset", 106)
        })
        // TO addresses
        for (to in recipients) {
            ctx.contentResolver.insert(addrUri, ContentValues().apply {
                put("address", MmsPduBuilder.normalizeToE164(to)); put("type", 151); put("charset", 106)
            })
        }
        // Media parts (Samsung may use these to recompose the PDU)
        for (part in parts) {
            // The provider only gives a part a backing file when it is NOT text/plain or SMIL, so
            // text must go in the `text` column. Streaming it threw FileNotFoundException, which left
            // the row with an empty body (the conversation skips empty text MMS, so a group text showed
            // its clock and then vanished) and lost the row id, so no sent/failed result could land on it.
            val isText = part.contentType.startsWith("text/")
            val pUri = ctx.contentResolver.insert(partUri, ContentValues().apply {
                put(Telephony.Mms.Part.CONTENT_TYPE, part.contentType)
                put(Telephony.Mms.Part.NAME, outboxPartName(part.contentType))
                if (isText) {
                    put(Telephony.Mms.Part.CHARSET, 106)
                    put(Telephony.Mms.Part.TEXT, String(part.bytes, Charsets.UTF_8))
                }
            }) ?: continue
            if (!isText) runCatching { ctx.contentResolver.openOutputStream(pUri)?.use { it.write(part.bytes) } }
                .onFailure { android.util.Log.w("NexLink_MMS", "insertToOutbox: part write failed", it) }
        }

        android.util.Log.d("NexLink_MMS", "insertToOutbox: $mmsUri txId=$txId parts=${parts.size}")
        return mmsUri
    }

    private fun outboxPartName(mime: String) = when {
        mime.contains("jpeg") || mime.contains("jpg") -> "photo.jpg"
        mime.contains("png")      -> "photo.png"
        mime.contains("amr")      -> "voice.amr"
        mime.contains("mp4")      -> "video.mp4"
        mime.contains("3gp")      -> "video.3gp"
        mime.startsWith("audio/") -> "audio.mp3"
        mime.startsWith("text/")  -> "message.txt"
        else                      -> "file.dat"
    }

    /**
     * On API 31+ the deprecated [android.telephony.SmsManager.getDefault] can bind to no valid
     * subscription on dual-SIM / eSIM handsets and drop the send with no exception and no sent
     * broadcast. Resolve the default SMS subscription explicitly instead.
     */
    @Suppress("DEPRECATION")
    private fun getSmsManager(ctx: Context, subId: Int): android.telephony.SmsManager {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val basemgr = ctx.getSystemService(android.telephony.SmsManager::class.java)
            val sub     = if (subId >= 0) subId else defaultSmsSubId()
            return if (sub >= 0) basemgr.createForSubscriptionId(sub) else basemgr
        }
        return if (subId >= 0) android.telephony.SmsManager.getSmsManagerForSubscriptionId(subId)
               else            android.telephony.SmsManager.getDefault()
    }

    @Suppress("DEPRECATION")
    private fun defaultSmsSubId(): Int = runCatching {
        val a = android.telephony.SmsManager.getDefaultSmsSubscriptionId()
        if (a >= 0) a else android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId()
    }.getOrDefault(-1)

    private fun makeSentIntent(ctx: Context, outboxId: Long = -1L) = android.app.PendingIntent.getBroadcast(
        ctx.applicationContext,
        (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
        android.content.Intent("${ctx.packageName}.MMS_SENT")
            .setPackage(ctx.packageName)
            .putExtra("outbox_id", outboxId)
            .putExtra("vault", vault(ctx)),
        android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
    )

    // ── Mark read ─────────────────────────────────────────────────────────────

    fun markRead(ctx: Context, address: String) {
        if (vault(ctx)) {
            val v = com.nexlink.app.vault.Vault
            v.markRead(ctx, v.threadFor(ctx, listOf(address))); return
        }
        val values = ContentValues().apply { put(Telephony.Sms.READ, 1) }
        try { ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, values,
            "${Telephony.Sms.ADDRESS} = ? AND ${Telephony.Sms.READ} = 0", arrayOf(address)) } catch (_: Exception) {}
    }

    fun markReadByThread(ctx: Context, threadId: Long) {
        if (vault(ctx)) { com.nexlink.app.vault.Vault.markRead(ctx, threadId); return }
        val values = ContentValues().apply { put("read", 1) }
        try {
            ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, values,
                "${Telephony.Sms.THREAD_ID} = ? AND read = 0", arrayOf(threadId.toString()))
            ctx.contentResolver.update(Telephony.Mms.CONTENT_URI, values,
                "${Telephony.Mms.THREAD_ID} = ? AND read = 0", arrayOf(threadId.toString()))
        } catch (_: Exception) {}
    }

    // ── Misc ──────────────────────────────────────────────────────────────────

    fun isDefaultSmsApp(ctx: Context): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val rm = ctx.getSystemService(android.app.role.RoleManager::class.java)
            rm?.isRoleHeld(android.app.role.RoleManager.ROLE_SMS) == true
        } else {
            Telephony.Sms.getDefaultSmsPackage(ctx) == ctx.packageName
        }
    }

    /**
     * Persists an incoming SMS into the inbox and returns the inserted row Uri (null on failure).
     *
     * The row is explicitly pinned to the canonical thread id resolved the same way the
     * conversation UI resolves it (getOrCreateThreadId). Without this, the provider's implicit
     * thread assignment could differ from the thread the UI opens — the message would be stored
     * but invisible in the chat, producing "notification arrived but message missing" (seen
     * most often with link SMS). Returning the Uri also lets callers log a genuine store failure
     * instead of silently swallowing it while still posting a notification.
     */
    fun saveIncomingSms(ctx: Context, address: String, body: String, encrypted: Boolean = false): Uri? {
        if (vault(ctx)) {
            val v = com.nexlink.app.vault.Vault
            val id = runCatching {
                v.add(ctx, com.nexlink.app.vault.Vault.Msg(0, v.threadFor(ctx, listOf(address)), address, body,
                    System.currentTimeMillis(), v.BOX_INBOX, read = false, encrypted = encrypted))
            }.getOrElse { android.util.Log.e("NexLink_SMS", "vault store failed: ${it.message}"); return null }
            return Uri.parse("content://${ctx.packageName}.vaultmedia/msg/$id")
        }
        val threadId = runCatching {
            Telephony.Threads.getOrCreateThreadId(ctx, address)
        }.getOrDefault(0L)
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address); put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis()); put(Telephony.Sms.DATE_SENT, System.currentTimeMillis())
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX); put(Telephony.Sms.READ, 0); put(Telephony.Sms.SEEN, 0)
            if (threadId > 0) put(Telephony.Sms.THREAD_ID, threadId)
        }
        return try {
            val uri = ctx.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
            if (uri == null) android.util.Log.e("NexLink_SMS", "saveIncomingSms: insert returned null (addr=$address len=${body.length})")
            else android.util.Log.d("NexLink_SMS", "saveIncomingSms: stored $uri thread=$threadId")
            uri
        } catch (e: Exception) {
            android.util.Log.e("NexLink_SMS", "saveIncomingSms: insert threw: ${e.message}")
            null
        }
    }

    fun getContactName(ctx: Context, address: String): String {
        if (address.isBlank()) return address
        contactCache[address]?.let { return it }
        if (contactsByKey == null) preloadContacts(ctx)
        contactsByKey?.let { m ->
            val name = m[addressKey(address)] ?: address   // not a contact: remember that too
            contactCache[address] = name
            return name
        }
        // Try the number as-is first, then try alternate Australian formats (+614xx ↔ 04xx).
        val candidates = mutableListOf(address)
        val digits = address.replace("[^\\d]".toRegex(), "")
        when {
            address.startsWith("+614") && digits.length == 11 ->
                candidates += "0${digits.drop(2)}"         // +61412345678 → 0412345678
            address.startsWith("04") && digits.length == 10 ->
                candidates += "+61${digits.drop(1)}"       // 0412345678 → +61412345678
            address.startsWith("614") && digits.length == 11 ->
                candidates += "0${digits.drop(2)}"         // 61412345678 → 0412345678
        }
        for (candidate in candidates) {
            try {
                val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon().appendPath(candidate).build()
                ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) { val n = it.getString(0); contactCache[address] = n; return n } }
            } catch (_: Exception) {}
        }
        contactCache[address] = address
        return address
    }

    @SuppressLint("MissingPermission")
    fun getSims(ctx: Context): List<SimInfo> {
        return try {
            val sm = ctx.getSystemService(android.telephony.SubscriptionManager::class.java) ?: return emptyList()
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return emptyList()
            (sm.activeSubscriptionInfoList ?: emptyList()).map { sub ->
                SimInfo(sub.subscriptionId, sub.displayName?.toString() ?: "SIM ${sub.simSlotIndex + 1}",
                    sub.simSlotIndex, sub.number?.takeIf { it.isNotBlank() })
            }
        } catch (_: Exception) { emptyList() }
    }
}
