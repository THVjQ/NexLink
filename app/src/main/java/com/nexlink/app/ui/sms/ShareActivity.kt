package com.nexlink.app.ui.sms

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.nexlink.app.R
import com.nexlink.app.databinding.ActivityShareBinding
import com.nexlink.app.db.DeepLinkHelper
import com.nexlink.app.db.NotificationPrefs
import com.nexlink.app.db.NotificationStore
import com.nexlink.app.db.SmsHelper
import com.nexlink.app.db.SocialNotification
import com.nexlink.app.ui.NexPopup
import com.nexlink.app.ui.clearSearchBox
import com.nexlink.app.ui.contacts.Contact
import com.nexlink.app.ui.contacts.ContactLoader
import com.nexlink.app.ui.contacts.ContactsAdapter
import com.nexlink.app.vault.Vault
import com.nexlink.shared.Conversation

/**
 * Where to send something shared from another app. Built from the main page's own rows and tabs so
 * it looks like NexLink, and reaches anyone: a chat, a contact never messaged, or a typed number.
 */
class ShareActivity : AppCompatActivity() {

    private lateinit var b: ActivityShareBinding

    private var sharedText: String? = null
    private var sharedUri:  String? = null
    private var sharedMime: String? = null

    private var tab = R.id.nav_sms
    private var conversations: List<Conversation>? = null   // null = still loading
    private var contacts:      List<Contact>?      = null

    private val chatAdapter    = ConversationAdapter(onClick = ::pickConversation)
    private val contactAdapter = ContactsAdapter(::pickContact, ::pickContact, showActions = false)
    private val inboxAdapter   = InboxAdapter(::pickInbox)

    override fun onCreate(savedInstanceState: Bundle?) {
        com.nexlink.app.App.applyDarkMode(this)
        super.onCreate(savedInstanceState)
        b = ActivityShareBinding.inflate(layoutInflater)
        setContentView(b.root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(0, sys.top, 0, ime.bottom)
            b.bottomNav.isVisible = ime.bottom == 0   // the tabs would only take room from the results
            insets
        }

        if (!readShare()) { finish(); return }

        b.tvSharePreview.text = sharedText?.replace('\n', ' ')?.take(70)
            ?: when (sharedMime?.substringBefore("/")) {
                "image" -> "📷 Photo"
                "video" -> "🎬 Video"
                "audio" -> "🎵 Audio"
                else    -> "📎 File"
            }

        b.recycler.layoutManager = LinearLayoutManager(this)
        b.btnClose.setOnClickListener { finish() }
        b.btnClear.setOnClickListener { b.etSearch.clearSearchBox() }
        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b2: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { render() }
        })
        b.bannerUseNumber.setOnClickListener {
            val number = b.etSearch.text.toString().replace("\\s".toRegex(), "")
            openChat(number, SmsHelper.getContactName(this, number))
        }
        b.fabNewChat.setOnClickListener {
            ContactPickerSheet(
                multiSelect  = false,
                onSinglePick = { contact, number -> openChat(number, contact.name) },
                titleText    = "Share to"
            ).show(supportFragmentManager, "share_picker")
        }

        b.bottomNav.menu.findItem(R.id.nav_inbox).isVisible = NotificationPrefs.isInboxEnabled(this)
        b.bottomNav.setOnItemSelectedListener { showTab(it.itemId); true }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    b.etSearch.clearSearchBox() -> {}
                    tab != R.id.nav_sms         -> b.bottomNav.selectedItemId = R.id.nav_sms
                    else                        -> finish()
                }
            }
        })

        showTab(R.id.nav_sms)
        Thread {
            val convs = ChatList.arranged(this, ChatList.visible(this, SmsHelper.getConversations(this)))
            runOnUiThread { conversations = convs; render() }
            val people = ContactLoader.load(this)
            runOnUiThread { contacts = people; render() }
        }.start()
    }

    /** Reads what was shared. False if there is nothing to send. */
    private fun readShare(): Boolean {
        if (intent.action != Intent.ACTION_SEND) return false
        val type = intent.type ?: ""
        if (type.startsWith("text/") || type.isEmpty()) {
            // EXTRA_TEXT first, then EXTRA_SUBJECT as fallback (some apps put URLs there)
            sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
                ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() }
        }
        if (sharedText == null) {
            @Suppress("DEPRECATION")
            val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            sharedUri  = uri?.toString()
            sharedMime = if (uri != null) type.ifEmpty { "*/*" } else null
        }
        return sharedText != null || sharedUri != null
    }

    private fun showTab(id: Int) {
        tab = id
        b.etSearch.clearSearchBox()
        b.recycler.adapter = when (id) {
            R.id.nav_inbox    -> inboxAdapter
            R.id.nav_contacts -> contactAdapter
            // Contacts follow the chats while searching, so someone new is found here too.
            else              -> ConcatAdapter(chatAdapter, contactAdapter)
        }
        b.searchRow.isVisible  = id != R.id.nav_inbox
        b.fabNewChat.isVisible = id == R.id.nav_sms
        render()
    }

    private fun render() {
        val q = b.etSearch.text?.toString()?.trim().orEmpty()
        val isNumber = ContactLoader.looksLikeNumber(q)
        b.btnClear.isVisible = q.isNotEmpty()
        b.bannerUseNumber.isVisible = isNumber && tab != R.id.nav_inbox
        b.tvUseNumberValue.text = q

        val people = contacts.orEmpty().filter { c ->
            q.isEmpty() || c.name.contains(q, true) || c.numbers.any { ContactLoader.numberMatches(it, q) }
        }
        val count = when (tab) {
            R.id.nav_inbox -> {
                val items = NotificationStore.notifications.value.orEmpty()
                    .groupBy { it.platform to it.sender }
                    .mapNotNull { (_, msgs) -> msgs.maxByOrNull { it.timestamp } }
                    .sortedByDescending { it.timestamp }
                inboxAdapter.setData(items); items.size
            }
            R.id.nav_contacts -> { contactAdapter.setData(people); people.size }
            else -> {
                val chats = conversations.orEmpty().filter {
                    q.isEmpty() || it.contactName.contains(q, true) ||
                        it.participants.any { p -> ContactLoader.numberMatches(p, q) }
                }
                // A person already listed as a chat isn't repeated underneath.
                val listed = chats.filter { it.participants.size <= 1 }
                    .map { Vault.addressKey(it.address) }.toSet()
                val extra = if (q.isEmpty()) emptyList()
                    else people.filter { c -> c.numbers.none { Vault.addressKey(it) in listed } }
                chatAdapter.setData(chats)
                contactAdapter.setData(extra)
                chats.size + extra.size
            }
        }
        val loading = when (tab) {
            R.id.nav_inbox    -> false
            R.id.nav_contacts -> contacts == null
            else              -> conversations == null || (q.isNotEmpty() && contacts == null)
        }
        b.tvEmpty.isVisible = count == 0 && !loading && !isNumber
        b.tvEmpty.text = when {
            q.isNotEmpty()           -> "No one found — type a full number to send to it"
            tab == R.id.nav_sms      -> "No chats yet — tap the button below to pick someone"
            tab == R.id.nav_contacts -> "No contacts"
            else                     -> "No messages yet"
        }
    }

    private fun pickConversation(conv: Conversation) =
        openChat(conv.address, conv.contactName, conv.threadId, conv.participants)

    private fun pickContact(c: Contact, anchor: View) {
        if (c.numbers.size <= 1) openChat(c.number, c.name)
        else NexPopup.show(anchor, c.numbers.map { num ->
            NexPopup.Item(num, R.drawable.ic_sms) { openChat(num, c.name) }
        })
    }

    private fun pickInbox(n: SocialNotification) {
        sharedText?.let { text ->
            com.nexlink.app.ui.ClipboardGuard.copyText(this, text)
            Toast.makeText(this, "Copied — paste in ${n.platform}", Toast.LENGTH_SHORT).show()
        }
        DeepLinkHelper.openPlatform(this, n.platform)
        finish()
    }

    private fun openChat(address: String, name: String, threadId: Long = 0L,
                         participants: List<String> = emptyList()) {
        startActivity(Intent(this, ConversationActivity::class.java).apply {
            putExtra("address", address)
            putExtra("contact_name", name)
            if (threadId > 0) putExtra("thread_id", threadId)
            if (participants.isNotEmpty()) putStringArrayListExtra("participants", ArrayList(participants))
            // NexLink's own task, so Back from the chat lands on the main page.
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            sharedText?.let { putExtra("share_text", it) }
            sharedUri?.let {
                putExtra("share_uri", it)
                putExtra("share_mime", sharedMime)
                // The other app's permission to read the file ends with this screen. The clip
                // passes it on to the chat; the flag alone, with the address in an extra, doesn't.
                clipData = ClipData.newRawUri("", Uri.parse(it))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        })
        finish()
    }

    private class InboxAdapter(private val onClick: (SocialNotification) -> Unit) :
        RecyclerView.Adapter<InboxAdapter.InboxVH>() {

        private var items = listOf<SocialNotification>()
        fun setData(list: List<SocialNotification>) { items = list; notifyDataSetChanged() }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            InboxVH(LayoutInflater.from(parent.context).inflate(R.layout.item_notification, parent, false))

        override fun onBindViewHolder(holder: InboxVH, pos: Int) {
            val n = items[pos]
            val color = platformColor(n.platform)
            holder.tvAvatar.text = n.sender.split(" ").take(2)
                .joinToString("") { it.take(1).uppercase() }.ifBlank { "?" }
            holder.tvAvatar.background.mutate().setTint(color and 0x00FFFFFF or 0x33000000)
            holder.tvName.text     = n.sender
            holder.tvPlatform.text = n.platform
            holder.tvPlatform.setTextColor(color)
            holder.tvText.text     = n.text
            holder.tvTime.text     = ""
            holder.tvCount.visibility     = View.GONE
            holder.btnOpenCall.visibility = View.GONE
            holder.itemView.setOnClickListener { onClick(n) }
        }

        private fun platformColor(platform: String) = when (platform) {
            "Signal"    -> 0xFF3a9bd5.toInt()
            "Telegram"  -> 0xFF229ed9.toInt()
            "WhatsApp"  -> 0xFF25d366.toInt()
            "Messenger" -> 0xFF0099ff.toInt()
            "Discord"   -> 0xFF5865F2.toInt()
            "Instagram" -> 0xFFE1306C.toInt()
            "Steam"     -> 0xFF1A9FFF.toInt()
            else        -> 0xFF6c5ce7.toInt()
        }

        class InboxVH(v: View) : RecyclerView.ViewHolder(v) {
            val tvAvatar:   TextView    = v.findViewById(R.id.tvAvatar)
            val tvName:     TextView    = v.findViewById(R.id.tvName)
            val tvPlatform: TextView    = v.findViewById(R.id.tvPlatform)
            val tvText:     TextView    = v.findViewById(R.id.tvText)
            val tvTime:     TextView    = v.findViewById(R.id.tvTime)
            val tvCount:    TextView    = v.findViewById(R.id.tvCount)
            val btnOpenCall: ImageButton = v.findViewById(R.id.btnOpenCall)
        }
    }
}
