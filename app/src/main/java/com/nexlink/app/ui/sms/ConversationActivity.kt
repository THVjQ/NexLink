package com.nexlink.app.ui.sms

import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PorterDuff
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.nexlink.app.R
import com.nexlink.app.databinding.ActivityConversationBinding
import com.nexlink.app.ui.NexPopup
import com.nexlink.app.ui.applySystemBarInsetsPadding
import com.nexlink.app.ui.clearSearchBox
import com.nexlink.app.db.ChatCustomizationStore
import com.nexlink.app.db.CryptoStore
import com.nexlink.app.db.GroupNameStore
import com.nexlink.app.db.NotificationPrefs
import com.nexlink.app.db.ReadTracker
import com.nexlink.app.db.RecycleBinStore
import com.nexlink.app.db.ReplacedThreadStore
import com.nexlink.app.db.SentMmsStore
import com.nexlink.shared.SimInfo
import com.nexlink.app.db.SmsHelper
import com.nexlink.shared.SmsMessage
import com.nexlink.app.receivers.SmsNotifier
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class ConversationActivity : AppCompatActivity() {

    private lateinit var b: ActivityConversationBinding
    private lateinit var adapter: BubbleAdapter
    private lateinit var address: String

    private var threadId     = 0L
    private var participants = listOf<String>()
    private val isGroup get() = participants.size > 1

    private var sims        = listOf<SimInfo>()
    private var selectedSimId = -1
    private var encryptionListenerActive = false

    private var mediaRecorder: MediaRecorder? = null
    private var audioFile: File? = null
    private var isRecording = false
    private var cameraUri: android.net.Uri? = null

    private val loading = AtomicBoolean(false)
    private val debounceHandler = Handler(Looper.getMainLooper())
    private val debounceLoad = Runnable { loadMessages() }

    // Must match BubbleAdapter's STUCK_SEND_MS — the reload only exists so the adapter re-evaluates.
    private val STUCK_SEND_GRACE_MS = 60_000L
    private val stuckHandler = Handler(Looper.getMainLooper())
    private val stuckCheck   = Runnable { loadMessages() }

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: android.content.Context, intent: android.content.Intent) {
            val addr = intent.getStringExtra("address") ?: return
            // Refresh if this session change is for the current conversation
            if (sameNumber(addr, address)) refreshEncryptionState()
        }
    }

    // Debounced: rapid-fire DB notifications collapse to one reload
    private fun scheduleLoad() {
        debounceHandler.removeCallbacks(debounceLoad)
        debounceHandler.postDelayed(debounceLoad, 150)
    }

    private val smsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { scheduleLoad() }
    }
    private val mmsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { scheduleLoad() }
    }

    // ── Launchers ─────────────────────────────────────────────────────────────

    private val reqCameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) launchCamera() else Toast.makeText(this, "Camera permission needed", Toast.LENGTH_SHORT).show() }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success -> if (success) cameraUri?.let { sendAttachment(it, "image/jpeg") } }

    private val galleryLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { sendAttachment(it, contentResolver.getType(it) ?: "image/*") } }

    /**
     * Photos AND videos, several at once, in one message.
     *
     * PickMultipleVisualMedia rather than GetMultipleContents: it opens the
     * system photo picker, which shows images and video together, and it needs
     * NO media permission — which keeps §2.8's sixth invariant intact. The old
     * contract could only be given one MIME filter, so "image/*" excluded video
     * and "*/*" would have offered PDFs in a photo flow.
     */
    private val mediaMultiLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(20)
    ) { uris ->
        if (uris.size == 1) sendAttachment(uris[0], contentResolver.getType(uris[0]) ?: "image/*")
        else if (uris.isNotEmpty()) sendMultipleMedia(uris)
    }

    private val videoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { sendAttachment(it, contentResolver.getType(it) ?: "video/*") } }

    private val audioLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { sendAttachment(it, contentResolver.getType(it) ?: "audio/*") } }

    private val fileLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { sendAttachment(it, contentResolver.getType(it) ?: "application/octet-stream") } }

    private val wallpaperLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ChatCustomizationStore.setWallpaper(this, address, it.toString())
            applyCustomWallpaper()
            Toast.makeText(this, "Wallpaper set", Toast.LENGTH_SHORT).show()
        }
    }

    private val chatIconLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            try { contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            ChatCustomizationStore.setIcon(this, address, it.toString())
            Toast.makeText(this, "Chat icon updated", Toast.LENGTH_SHORT).show()
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        com.nexlink.app.App.applyDarkMode(this)
        super.onCreate(savedInstanceState)
        b = ActivityConversationBinding.inflate(layoutInflater)
        setContentView(b.root)

        // Edge-to-edge: apply status-bar top inset + keyboard bottom inset to the main content pane only.
        // Targeting contentLayout (not the DrawerLayout root) keeps the drawer panel unaffected.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(b.contentLayout) { v, insets ->
            val sys    = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime    = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(ime.bottom, sys.bottom)
            v.setPadding(0, sys.top, 0, bottom)
            insets
        }

        b.drawerPanel.applySystemBarInsetsPadding()   // "Chat Info" sat under the clock

        address      = intent.getStringExtra("address") ?: ""
        threadId     = intent.getLongExtra("thread_id", 0L)
        participants = intent.getStringArrayListExtra("participants") ?: listOf(address)
        val name     = intent.getStringExtra("contact_name") ?: address

        setSupportActionBar(b.toolbar)
        supportActionBar?.title = name
        val rcsOn = NotificationPrefs.isRcsEnabled(this)
        supportActionBar?.subtitle = when {
            isGroup -> participants.size.toString() + " participants"
            rcsOn   -> "RCS · $address"
            else    -> address
        }
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        b.toolbar.setNavigationOnClickListener { leaveChat() }
        onBackPressedDispatcher.addCallback(this, backCallback)

        if (!isGroup && address.isNotEmpty()) {
            if (!NotificationPrefs.hasSeenEncryptionPrompt(this)) {
                showEncryptionOnboardingDialog()
            } else if (NotificationPrefs.isEncryptionEnabled(this)) {
                initiateEncryptionIfNeeded()
            }
        }

        adapter = BubbleAdapter(
            isGroup   = isGroup,
            onForward = { msg -> showForwardPicker(msg) },
            onDelete  = { msg ->
                RecycleBinStore.addMessage(this, msg)
                Thread {
                    SmsHelper.deleteMessage(this, msg.id, msg.isMms)
                    loadMessages()
                }.start()
            },
            onResend  = { msg -> resendMessage(msg) }
        )
        adapter.onFixEncryption = { if (!isGroup) confirmResetSecure() }
        adapter.canReact = { address.isNotEmpty() }
        adapter.onReact = { _, body, emoji -> sendReaction(body, emoji) }
        adapter.isRcsConversation = NotificationPrefs.isRcsEnabled(this)
        b.recycler.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        b.recycler.adapter = adapter
        b.btnLoadEarlier.visibility = View.GONE
        b.dividerLoadEarlier.visibility = View.GONE

        Thread {
            val s = SmsHelper.getSims(this)
            runOnUiThread {
                sims = s
                if (s.size > 1) {
                    selectedSimId = s[0].subscriptionId
                    b.tvSimIndicator.text = simLabel(s[0])
                    b.tvSimIndicator.visibility = View.VISIBLE
                }
            }
        }.start()

        b.tvSimIndicator.setOnClickListener { showSimPicker(sendAfter = false) }
        b.btnSend.setOnClickListener { sendMessage() }
        b.btnSend.setOnLongClickListener {
            if (sims.size > 1) showSimPicker(sendAfter = true) else sendMessage()
            true
        }
        b.btnAttach.setOnClickListener { showAttachPicker() }

        b.btnVoice.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                Toast.makeText(this, "Microphone permission granted — hold to record", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Hold to record a voice message", Toast.LENGTH_SHORT).show()
            }
        }
        b.btnVoice.setOnTouchListener { _, event ->
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN   -> { startRecording(); true }
                MotionEvent.ACTION_UP     -> { stopAndSendRecording(); true }
                MotionEvent.ACTION_CANCEL -> { cancelRecording(); true }
                else -> false
            }
        }

        // Pre-fill forwarded message if any
        intent.getStringExtra("forward_text")?.let { b.etInput.setText(it) }

        // Handle shared content from other apps
        intent.getStringExtra("share_text")?.let {
            b.etInput.setText(it)
            b.etInput.setSelection(it.length)
        }
        val shareUri  = intent.getStringExtra("share_uri")
        val shareMime = intent.getStringExtra("share_mime")
        // Only on the first creation: turning the phone would otherwise send the file again.
        if (savedInstanceState == null && shareUri != null && shareMime != null) {
            b.recycler.post { sendAttachment(Uri.parse(shareUri), shareMime) }
        }

        // Apply custom wallpaper if set
        applyCustomWallpaper()

        // Setup drawer
        setupDrawer()

        loadMessages()
        if (threadId > 0) {
            SmsHelper.markReadByThread(this, threadId)
        } else {
            SmsHelper.markRead(this, address)
        }
        ReadTracker.markRead(this, address)
        SmsNotifier.clearPending(this, SmsNotifier.keyFor(address, threadId, isGroup))
    }

    /** Back: close the info panel, then clear a message search, then go to the main page. */
    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            when {
                // Closing the panel leaves the search results on screen; the next Back clears them.
                b.drawerLayout.isDrawerOpen(GravityCompat.END) -> b.drawerLayout.closeDrawer(GravityCompat.END)
                b.etDrawerSearch.clearSearchBox() -> {}
                else -> leaveChat()
            }
        }
    }

    /**
     * Goes back one step. Opened from a notification or a share there is no main page underneath,
     * and simply finishing would close the app — so open it.
     */
    private fun leaveChat() {
        if (isTaskRoot) startActivity(android.content.Intent(this, com.nexlink.app.MainActivity::class.java))
        finish()
    }

    private fun applyCustomWallpaper() {
        val wpUri = ChatCustomizationStore.getWallpaper(this, address)
        if (wpUri != null) {
            try {
                val bmp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P)
                    android.graphics.ImageDecoder.decodeBitmap(
                        android.graphics.ImageDecoder.createSource(contentResolver, android.net.Uri.parse(wpUri)))
                else @Suppress("DEPRECATION")
                    android.provider.MediaStore.Images.Media.getBitmap(contentResolver, android.net.Uri.parse(wpUri))
                val drawable = android.graphics.drawable.BitmapDrawable(resources, bmp)
                // Extend wallpaper all the way to the top behind the toolbar
                b.contentLayout.background = drawable
                b.recycler.background = null
                // See-through, in the colour the title and icons are readable on
                b.toolbar.setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(
                    getColor(com.nexlink.app.R.color.surface), 0xCC))
            } catch (_: Exception) {}
        } else {
            b.contentLayout.setBackgroundColor(getColor(com.nexlink.app.R.color.bg))
            b.toolbar.setBackgroundColor(getColor(com.nexlink.app.R.color.surface))
        }
    }

    private fun showEncryptionOnboardingDialog() {
        NotificationPrefs.markEncryptionPromptSeen(this)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Enable End-to-End Encryption?")
            .setMessage(
                "NexLink can automatically encrypt your messages with contacts who also " +
                "have NexLink installed.\n\n" +
                "When encryption is active, a small key exchange message is sent to your " +
                "contact to set up the secure channel — they will see a brief explanation " +
                "if they don't have NexLink.\n\n" +
                "You can turn this on or off at any time from the chat info panel."
            )
            .setPositiveButton("Turn On Encryption") { _, _ ->
                NotificationPrefs.setEncryptionEnabled(this, true)
                initiateEncryptionIfNeeded()
            }
            .setNegativeButton("Not Now", null)
            .setCancelable(true)
            .show()
    }

    private fun initiateEncryptionIfNeeded() {
        Thread {
            val sessionKey  = CryptoStore.getSessionKey(this, address)
            val sessionReady = CryptoStore.isSessionReady(this, address)
            when {
                sessionKey != null && sessionReady ->
                    runOnUiThread { supportActionBar?.subtitle = "🔒 End-to-end encrypted" }
                sessionKey != null && !sessionReady ->
                    // We have their key, awaiting confirmation they have ours
                    runOnUiThread { supportActionBar?.subtitle = "🔑 Key exchange pending…" }
                !CryptoStore.hasSentKey(this, address) -> {
                    CryptoStore.markKeySent(this, address)
                    CryptoStore.markInitiatedTo(this, address)
                    sendPromoIfEnabled()
                    SmsHelper.sendSms(this, address, CryptoStore.buildKeyExchange(this, address), -1, store = false)
                    runOnUiThread { supportActionBar?.subtitle = "🔑 Key exchange sent…" }
                }
                else ->
                    runOnUiThread { supportActionBar?.subtitle = "🔑 Awaiting reply…" }
            }
        }.start()
    }

    private fun refreshEncryptionState() {
        Thread {
            val sessionKey   = CryptoStore.getSessionKey(this, address)
            val sessionReady = CryptoStore.isSessionReady(this, address)
            val encEnabled   = NotificationPrefs.isEncryptionEnabled(this)
            runOnUiThread {
                when {
                    sessionKey != null && sessionReady ->
                        supportActionBar?.subtitle = "🔒 End-to-end encrypted"
                    sessionKey != null ->
                        supportActionBar?.subtitle = "🔑 Key exchange pending…"
                    CryptoStore.hasSentKey(this, address) ->
                        supportActionBar?.subtitle = "🔑 Awaiting reply…"
                    else -> {}
                }
                // Also refresh the drawer switch/status
                b.switchChatEncryption.isChecked = sessionKey != null && sessionReady && encEnabled
                b.tvEncryptionStatus.text = when {
                    sessionKey != null && sessionReady -> "End-to-end encrypted"
                    sessionKey != null -> "Key sent — awaiting confirmation"
                    CryptoStore.hasSentKey(this, address) -> "Key sent — awaiting reply"
                    else -> "Not active"
                }
                b.btnResendKey.visibility = if (sessionKey != null || CryptoStore.hasSentKey(this, address)) View.VISIBLE else View.GONE
            }
            // Reload so decrypted messages render if session just became ready
            if (sessionReady) loadMessages()
        }.start()
    }

    private fun sameNumber(a: String, b: String): Boolean {
        if (a == b) return true
        fun tail9(n: String) = n.replace("[^\\d]".toRegex(), "").takeLast(9)
        return tail9(a) == tail9(b) && tail9(a).isNotEmpty()
    }

    private fun setupDrawer() {
        // Encryption status in drawer
        Thread {
            val sessionKey   = CryptoStore.getSessionKey(this, address)
            val sessionReady = CryptoStore.isSessionReady(this, address)
            runOnUiThread {
                b.switchChatEncryption.isChecked = sessionKey != null && sessionReady &&
                    NotificationPrefs.isEncryptionEnabled(this)
                b.tvEncryptionStatus.text = when {
                    sessionKey != null && sessionReady -> "End-to-end encrypted"
                    sessionKey != null -> "Key sent — awaiting confirmation"
                    CryptoStore.hasSentKey(this, address) -> "Key sent — awaiting reply"
                    else -> "Not active"
                }
                b.btnResendKey.visibility =
                    if (sessionKey != null || CryptoStore.hasSentKey(this, address)) View.VISIBLE else View.GONE
                encryptionListenerActive = true
            }
        }.start()

        b.switchChatEncryption.setOnCheckedChangeListener { _, isChecked ->
            if (!encryptionListenerActive) return@setOnCheckedChangeListener
            if (!isChecked) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Disable Encryption for this chat?")
                    .setMessage("Messages to this contact will no longer be encrypted.")
                    .setPositiveButton("Disable") { _, _ ->
                        Toast.makeText(this, "Encryption disabled for this chat", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel") { _, _ -> b.switchChatEncryption.isChecked = true }
                    .show()
            } else {
                CryptoStore.clearSession(this, address)
                Thread {
                    sendPromoIfEnabled()
                    SmsHelper.sendSms(this, address, CryptoStore.buildKeyExchange(this, address), -1, store = false)
                    CryptoStore.markKeySent(this, address)
                    CryptoStore.markInitiatedTo(this, address)
                    runOnUiThread { Toast.makeText(this, "Key exchange sent", Toast.LENGTH_SHORT).show() }
                }.start()
            }
        }

        b.btnVerifyCode.setOnClickListener { showVerifyDialog() }
        b.btnResetSecure.setOnClickListener { confirmResetSecure() }

        b.btnResendKey.setOnClickListener {
            Thread {
                CryptoStore.markKeySent(this, address)
                CryptoStore.markInitiatedTo(this, address)
                val token = CryptoStore.buildKeyExchange(this, address)
                sendPromoIfEnabled()
                SmsHelper.sendSms(this, address, token, -1, store = false)
                runOnUiThread { Toast.makeText(this, "Key exchange sent", Toast.LENGTH_SHORT).show() }
            }.start()
        }

        // Custom Icon — photo from gallery
        b.rowCustomIcon.setOnClickListener { v ->
            NexPopup.show(v, listOf(
                NexPopup.Item("Choose from gallery", R.drawable.ic_camera) { chatIconLauncher.launch("image/*") },
                NexPopup.Item("Remove icon", R.drawable.ic_clear, isDestructive = true) {
                    ChatCustomizationStore.setIcon(this, address, "")
                    Toast.makeText(this, "Icon removed", Toast.LENGTH_SHORT).show()
                }
            ))
        }

        // Custom Wallpaper picker
        b.rowCustomWallpaper.setOnClickListener { v ->
            NexPopup.show(v, listOf(
                NexPopup.Item("Choose from gallery", R.drawable.ic_camera) { wallpaperLauncher.launch("image/*") },
                NexPopup.Item("Remove wallpaper", R.drawable.ic_clear, isDestructive = true) {
                    ChatCustomizationStore.clearWallpaper(this, address)
                    b.recycler.background = null
                    b.contentLayout.setBackgroundColor(getColor(R.color.bg))
                    b.toolbar.setBackgroundColor(getColor(R.color.surface))
                    Toast.makeText(this, "Wallpaper removed", Toast.LENGTH_SHORT).show()
                }
            ))
        }

        // Priority contact toggle (only for 1-to-1 chats)
        if (!isGroup) {
            b.rowPriorityContact.visibility = View.VISIBLE
            b.switchPriorityContact.isChecked = NotificationPrefs.isPriorityContact(this, address)
            b.switchPriorityContact.setOnCheckedChangeListener { _, isChecked ->
                NotificationPrefs.setPriorityContact(this, address, isChecked)
                if (isChecked) {
                    val nm = getSystemService(android.app.NotificationManager::class.java)
                    if (!nm.isNotificationPolicyAccessGranted) {
                        Toast.makeText(this,
                            "Grant Do Not Disturb access so NexLink can bypass DND for this contact.",
                            Toast.LENGTH_LONG).show()
                        startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    }
                }
            }
        } else {
            b.rowPriorityContact.visibility = View.GONE
        }

        // Search messages: filter shown inside main recycler, results visible behind semi-transparent drawer
        b.etDrawerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, before: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                adapter.setSearchFilter(s?.toString()?.trim() ?: "")
            }
        })

        // Load media/files into drawer recycler
        loadDrawerMedia()
        b.tabMedia.setOnClickListener { loadDrawerMedia() }
        b.tabFiles.setOnClickListener { loadDrawerFiles() }
    }

    private enum class DrawerTab { MEDIA, FILES }
    private var drawerTab = DrawerTab.MEDIA

    private fun setDrawerTab(tab: DrawerTab) {
        drawerTab = tab
        val onAccent = resources.getColor(R.color.on_accent, null)
        val muted = resources.getColor(R.color.muted, null)
        b.tabMedia.setTextColor(if (tab == DrawerTab.MEDIA) onAccent else muted)
        b.tabMedia.setBackgroundResource(if (tab == DrawerTab.MEDIA) R.drawable.bg_card_selected else R.drawable.bg_card_unselected)
        b.tabFiles.setTextColor(if (tab == DrawerTab.FILES) onAccent else muted)
        b.tabFiles.setBackgroundResource(if (tab == DrawerTab.FILES) R.drawable.bg_card_selected else R.drawable.bg_card_unselected)
    }

    private fun loadDrawerMedia() {
        setDrawerTab(DrawerTab.MEDIA)
        if (threadId <= 0) { b.drawerRecycler.adapter = null; return }
        Thread {
            val uris = SmsHelper.getMediaUrisForThread(this, threadId)
            runOnUiThread {
                if (uris.isEmpty()) {
                    b.drawerRecycler.adapter = null
                    return@runOnUiThread
                }
                b.drawerRecycler.layoutManager = GridLayoutManager(this, 3)
                b.drawerRecycler.adapter = DrawerMediaAdapter(uris) { uri ->
                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                        setDataAndType(android.net.Uri.parse(uri), "image/*")
                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try { startActivity(intent) } catch (_: Exception) {}
                }
            }
        }.start()
    }

    private fun loadDrawerFiles() {
        setDrawerTab(DrawerTab.FILES)
        if (threadId <= 0) { b.drawerRecycler.adapter = null; return }
        Thread {
            val files = SmsHelper.getFilesForThread(this, threadId)
            runOnUiThread {
                if (files.isEmpty()) {
                    b.drawerRecycler.adapter = null
                    return@runOnUiThread
                }
                b.drawerRecycler.layoutManager = LinearLayoutManager(this)
                b.drawerRecycler.adapter = DrawerFileAdapter(files) { pair ->
                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                        setDataAndType(android.net.Uri.parse(pair.first), pair.second)
                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try { startActivity(intent) } catch (_: Exception) {}
                }
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, smsObserver)
        contentResolver.registerContentObserver(android.net.Uri.parse("content://mms"), true, mmsObserver)
        contentResolver.registerContentObserver(com.nexlink.app.vault.Vault.changeUri(this), true, smsObserver)
        val filter = IntentFilter("com.nexlink.app.SESSION_ESTABLISHED")
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sessionReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(sessionReceiver, filter)
        }
        loadMessages()
        // Dismiss the SMS notification whenever the chat is visible — covers both
        // tapping the notification AND navigating here from the conversation list.
        if (address.isNotEmpty()) {
            SmsNotifier.clearPending(this, SmsNotifier.keyFor(address, threadId, isGroup))
            val tid = threadId
            Thread {   // the private store decrypts the thread to update it — keep it off the UI thread
                SmsHelper.markRead(this, address)
                ReadTracker.markRead(this, address)
                if (tid > 0) SmsHelper.markReadByThread(this, tid)
            }.start()
        }
    }

    override fun onPause() {
        super.onPause()
        contentResolver.unregisterContentObserver(smsObserver)
        contentResolver.unregisterContentObserver(mmsObserver)
        try { unregisterReceiver(sessionReceiver) } catch (_: Exception) {}
        stuckHandler.removeCallbacks(stuckCheck)
        cancelRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        stuckHandler.removeCallbacks(stuckCheck)
        cancelRecording()
    }

    // ── Options menu ─────────────────────────────────────────────────────────

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_conversation, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        // "Add to contacts" only makes sense for 1-to-1 chats (not groups)
        menu.findItem(R.id.action_add_contact)?.isVisible = !isGroup
        // Same screen either way: from a 1:1 it is how you turn the chat into a group.
        menu.findItem(R.id.action_group_members)?.title =
            if (isGroup) "Group members" else "Add people"
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_add_contact) {
            val intent = android.content.Intent(android.provider.ContactsContract.Intents.Insert.ACTION).apply {
                type = android.provider.ContactsContract.RawContacts.CONTENT_TYPE
                putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, address)
            }
            try { startActivity(intent) }
            catch (_: Exception) { Toast.makeText(this, "No contacts app available", Toast.LENGTH_SHORT).show() }
            return true
        }
        if (item.itemId == R.id.action_call) {
            if (address.isBlank()) return true
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE)
                == PackageManager.PERMISSION_GRANTED) {
                startActivity(android.content.Intent(this,
                    com.nexlink.app.ui.calls.DialerActivity::class.java).apply {
                    data = Uri.parse("tel:$address")
                    putExtra("contact_name", supportActionBar?.title?.toString() ?: address)
                })
            } else {
                ActivityCompat.requestPermissions(this,
                    arrayOf(Manifest.permission.CALL_PHONE), 200)
            }
            return true
        }
        if (item.itemId == R.id.action_group_members) {
            showMembersDialog()
            return true
        }
        if (item.itemId == R.id.action_chat_info) {
            b.drawerLayout.openDrawer(Gravity.END)
            return true
        }
        if (item.itemId == R.id.action_rename_group) {
            val input = android.widget.EditText(this).apply {
                hint = if (isGroup) "Group name" else "Chat name"
                setText(supportActionBar?.title?.toString() ?: "")
                setPadding(48, 24, 48, 24)
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(if (isGroup) "Rename group" else "Rename chat")
                .setView(input)
                .setPositiveButton("Save") { _, _ ->
                    val newName = input.text.toString().trim().ifEmpty { return@setPositiveButton }
                    GroupNameStore.setName(this, participants, newName)
                    supportActionBar?.title = newName
                }
                .setNegativeButton("Cancel", null)
                .show()
            return true
        }
        if (item.itemId == R.id.action_delete_conversation) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Delete conversation")
                .setMessage("This will delete all messages in this conversation.")
                .setPositiveButton("Delete") { _, _ ->
                    Thread {
                        if (threadId > 0) SmsHelper.deleteThread(this, threadId)
                        runOnUiThread { leaveChat() }
                    }.start()
                }
                .setNegativeButton("Cancel", null)
                .show()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    // ── Default SMS app check ─────────────────────────────────────────────────

    private fun requireDefaultSmsApp(): Boolean {
        if (SmsHelper.isDefaultSmsApp(this)) return true
        MaterialAlertDialogBuilder(this)
            .setTitle("Default SMS app required")
            .setMessage("To send media, voice messages, or group texts, NexLink must be set as your default SMS app.")
            .setPositiveButton("Open settings") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val rm = getSystemService(android.app.role.RoleManager::class.java)
                    startActivity(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_SMS))
                } else {
                    startActivity(android.content.Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        return false
    }

    // ── Messages ──────────────────────────────────────────────────────────────

    // ── Encryption: safety codes, key-change and out-of-sync notices, reset ──────

    private var lastFailedCount = 0

    private fun securityBarPrefs() = com.nexlink.app.vault.SecurePrefs.get(this, "nx_security_bar")

    /**
     * One slim line above the chat, only when something needs attention:
     *  - the contact's security code changed (new phone, reinstall — or someone in the middle);
     *  - more than one message here couldn't be unlocked.
     * Dismissing hides it until it happens again (a new key change, or another failure).
     */
    private var groupBarDismissed = false

    /** Group chats: say whether texts are encrypted, and who is stopping it when they aren't. */
    private fun refreshGroupSecurity() {
        val count = participants.size.toString() + " participants"
        val G = com.nexlink.app.db.GroupCrypto
        if (!NotificationPrefs.isEncryptionEnabled(this) || !com.nexlink.app.vault.Vault.isActive(this)) {
            supportActionBar?.subtitle = count
            b.barSecurity.visibility = View.GONE
            return
        }
        val missing = G.missing(this, participants)
        if (missing.isEmpty()) {
            supportActionBar?.subtitle = "$count · 🔒 texts encrypted"
            b.barSecurity.visibility = View.GONE
            return
        }
        supportActionBar?.subtitle = "$count · not encrypted"
        if (groupBarDismissed) { b.barSecurity.visibility = View.GONE; return }
        b.tvSecurityBar.text = "🔓 Not encrypted · ${missing.size} of ${participants.size} need a secure chat with you"
        b.btnSecurityBarAction.text = "Who?"
        b.btnSecurityBarAction.setOnClickListener {
            val names = missing.joinToString("\n") { "• " + SmsHelper.getContactName(this, it) }
            MaterialAlertDialogBuilder(this)
                .setTitle("Encrypting this group")
                .setMessage("Group texts are encrypted once you have a secure (🔒) chat with every member " +
                    "on NexLink. Still needed:\n\n$names\n\nOpen a chat with each of them here to set it " +
                    "up. Photos and attachments in groups are not encrypted.")
                .setPositiveButton("OK", null).show()
        }
        b.btnSecurityBarClose.setOnClickListener { groupBarDismissed = true; b.barSecurity.visibility = View.GONE }
        b.barSecurity.visibility = View.VISIBLE
    }

    private fun refreshSecurityBar(msgs: List<com.nexlink.shared.SmsMessage>) {
        if (isGroup) { refreshGroupSecurity(); return }
        if (address.isEmpty()) { b.barSecurity.visibility = View.GONE; return }
        val name = intent.getStringExtra("contact_name") ?: address
        val failed = msgs.count { it.body == com.nexlink.app.receivers.UNREADABLE_MARKER }
        lastFailedCount = failed
        val dismissedAt = securityBarPrefs().getInt("fail_$address", 0)
        when {
            CryptoStore.keyChanged(this, address) -> {
                b.tvSecurityBar.text = "🔑 $name's security code changed"
                b.btnSecurityBarAction.text = "Verify"
                b.btnSecurityBarAction.setOnClickListener { showVerifyDialog() }
                b.btnSecurityBarClose.setOnClickListener {
                    CryptoStore.dismissKeyChanged(this, address); b.barSecurity.visibility = View.GONE
                }
                b.barSecurity.visibility = View.VISIBLE
            }
            failed >= 2 && failed > dismissedAt -> {
                b.tvSecurityBar.text = "🔒 Encryption out of sync"
                b.btnSecurityBarAction.text = "Fix"
                b.btnSecurityBarAction.setOnClickListener { confirmResetSecure() }
                b.btnSecurityBarClose.setOnClickListener {
                    securityBarPrefs().edit().putInt("fail_$address", failed).apply()
                    b.barSecurity.visibility = View.GONE
                }
                b.barSecurity.visibility = View.VISIBLE
            }
            else -> b.barSecurity.visibility = View.GONE
        }
        b.btnVerifyCode.visibility = if (CryptoStore.safetyCode(this, address) != null) View.VISIBLE else View.GONE
        b.btnResetSecure.visibility = if (CryptoStore.getSessionKey(this, address) != null) View.VISIBLE else View.GONE
    }

    private fun showVerifyDialog() {
        val code = CryptoStore.safetyCode(this, address)
        val name = intent.getStringExtra("contact_name") ?: address
        if (code == null) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Security code not ready")
                .setMessage("The code appears once both phones have swapped keys on NexLink 2.7 or newer. " +
                    "If this chat was set up on an older version, tap Reset secure connection once.")
                .setPositiveButton("OK", null).show()
            return
        }
        val verified = CryptoStore.isVerified(this, address)
        // Four rows of three groups reads more easily than one long line.
        val groups = code.split(" ")
        val pretty = groups.chunked(3).joinToString("\n") { it.joinToString("   ") }
        val tv = android.widget.TextView(this).apply {
            text = pretty
            textSize = 20f
            typeface = android.graphics.Typeface.MONOSPACE
            gravity = android.view.Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(48, 32, 48, 8)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (verified) "✅ Verified with $name" else "Verify with $name")
            .setMessage("Compare these numbers with the ones on $name's phone, in person or on a call. " +
                "If they match, nobody can be reading your encrypted messages in between.")
            .setView(tv)
            .setPositiveButton(if (verified) "Done" else "They match") { _, _ ->
                if (!verified) {
                    CryptoStore.setVerified(this, address, true)
                    Toast.makeText(this, "Marked as verified", Toast.LENGTH_SHORT).show()
                }
                b.barSecurity.visibility = View.GONE
            }
            .setNeutralButton(if (verified) "Unverify" else "Not now") { _, _ ->
                if (verified) CryptoStore.setVerified(this, address, false)
            }
            .show()
    }

    private fun confirmResetSecure() {
        val name = intent.getStringExtra("contact_name") ?: address
        MaterialAlertDialogBuilder(this)
            .setTitle("Reset secure connection?")
            .setMessage("Sends $name a fresh encryption key and starts new message keys on both phones. " +
                "Messages that already failed to unlock can't be recovered — ask $name to send them again.")
            .setPositiveButton("Reset") { _, _ ->
                Thread {
                    val wire = CryptoStore.resetConnection(this, address)
                    SmsHelper.sendSms(this, address, wire, -1, store = false)
                    securityBarPrefs().edit().putInt("fail_$address", lastFailedCount).apply()
                    runOnUiThread {
                        b.barSecurity.visibility = View.GONE
                        Toast.makeText(this, "New key sent to $name", Toast.LENGTH_SHORT).show()
                        supportActionBar?.subtitle = "🔑 Key exchange sent…"
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun reactionChatKey() =
        com.nexlink.app.db.Reactions.chatKey(if (isGroup) participants else listOf(address))

    /**
     * Sends a reaction. Encrypted whenever the chat is (1:1 with keys, or a group where every
     * member has them) — an encrypted chat never falls back to plain text for it. Otherwise it
     * goes as a readable "Reacted 👍 to “…”", which other texting apps understand too.
     */
    private fun sendReaction(body: String, emoji: String?) {
        val R = com.nexlink.app.db.Reactions
        val addr = address
        val group = isGroup
        val members = participants
        val tid = threadId
        val sim = selectedSimId
        if (group && !requireDefaultSmsApp()) return
        Thread {
            val sent = runCatching {
                if (group) {
                    // sendGroupText seals it when the group can be encrypted.
                    val text = if (com.nexlink.app.db.GroupCrypto.canEncrypt(this, members))
                        R.payload(emoji, body) else R.plainText(emoji, body)
                    SmsHelper.sendGroupText(this, tid, members, text, sim, keep = false)
                } else {
                    val wire = CryptoStore.outgoing(this, addr, R.payload(emoji, body))
                    if (wire != null) SmsHelper.sendSms(this, addr, wire, sim, store = false, encrypted = true)
                    else SmsHelper.sendSms(this, addr, R.plainText(emoji, body), sim, store = false)
                }
                true
            }.getOrElse { e ->
                runOnUiThread { Toast.makeText(this, "Reaction not sent: ${e.message}", Toast.LENGTH_LONG).show() }
                false
            }
            if (sent) R.set(this, reactionChatKey(), R.ref(body), R.ME, emoji)
        }.start()
    }

    private fun loadMessages() {
        if (!loading.compareAndSet(false, true)) return
        Thread {
            // Clear any outgoing messages stuck in STATUS_PENDING (clock icon) older than 30 s.
            SmsHelper.fixStuckPendingMessages(this)
            // Auto-resolve thread ID for new group conversations
            if (threadId == 0L && isGroup) {
                threadId = SmsHelper.threadIdFor(this, participants)
            }
            val vault = com.nexlink.app.vault.Vault
            val inVault = vault.isActive(this)
            if (inVault && threadId == 0L && address.isNotEmpty()) threadId = SmsHelper.threadIdFor(this, listOf(address))
            val firstLoad = adapter.itemCount == 0
            // Big chat not yet in memory: paint the newest messages first so the screen fills
            // straight away, then swap in the whole history once it has been decrypted.
            val notice = Runnable { if (adapter.itemCount == 0) b.tvChatLoading.visibility = View.VISIBLE }
            if (firstLoad) runOnUiThread {
                b.tvChatLoading.text = "Decrypting messages…"
                b.tvChatLoading.postDelayed(notice, 200)
            }
            if (inVault && firstLoad && threadId > 0 && !vault.isCached(threadId)) {
                val recent = vault.recentMessages(this, threadId, 60)
                runOnUiThread {
                    adapter.setData(recent)
                    if (recent.isNotEmpty()) b.recycler.scrollToPosition(adapter.itemCount - 1)
                    b.tvChatLoading.removeCallbacks(notice)
                    b.tvChatLoading.visibility = View.GONE
                }
            }
            val msgs = if (threadId > 0) SmsHelper.getMessagesByThread(this, threadId, address)
                       else SmsHelper.getMessages(this, address)
            val reactions = if (address.isNotEmpty())
                com.nexlink.app.db.Reactions.forChat(this, reactionChatKey()) else emptyMap()
            runOnUiThread {
                loading.set(false)
                b.tvChatLoading.removeCallbacks(notice)
                b.tvChatLoading.visibility = View.GONE
                // Only follow to the bottom if the user was already there (they may have started
                // scrolling up while the full history was loading).
                val lm = b.recycler.layoutManager as? LinearLayoutManager
                // On the first load the newest-first step may not have been laid out yet, so its
                // position can't be read — opening a chat always lands on the newest message.
                val atBottom = firstLoad || lm == null || adapter.itemCount == 0 ||
                    lm.findLastVisibleItemPosition() >= adapter.itemCount - 2
                adapter.setData(msgs)
                adapter.setReactions(this, reactions)
                if (msgs.isNotEmpty() && atBottom) b.recycler.scrollToPosition(adapter.itemCount - 1)
                scheduleStuckSendCheck(msgs)
                refreshSecurityBar(msgs)
            }
        }.start()
    }

    /**
     * A send that stalls writes nothing further to the database, so no content observer ever fires
     * and the row would keep its clock until the user left and came back. Re-check once the
     * youngest pending message crosses the stuck threshold, and only then.
     */
    private fun scheduleStuckSendCheck(msgs: List<SmsMessage>) {
        stuckHandler.removeCallbacks(stuckCheck)
        val youngestPending = msgs.filter { !it.isIncoming && it.id > 0 && it.isPendingSend }
            .maxOfOrNull { it.timestamp } ?: return
        val due = STUCK_SEND_GRACE_MS - (System.currentTimeMillis() - youngestPending)
        if (due > 0) stuckHandler.postDelayed(stuckCheck, due + 500L)
    }

    private fun sendMessage() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "SMS permission required", Toast.LENGTH_SHORT).show()
            return
        }
        val text = b.etInput.text.toString().trim()
        if (text.isEmpty() || address.isEmpty()) return
        if (isGroup && !requireDefaultSmsApp()) return
        b.etInput.text?.clear()
        // Show the message immediately; the MMS stack writes to the DB asynchronously
        if (isGroup) {
            adapter.addOptimistic(SmsMessage(
                id = -System.currentTimeMillis(), threadId = threadId,
                address = address, body = text,
                timestamp = System.currentTimeMillis(), isIncoming = false, isMms = true
            ))
            b.recycler.scrollToPosition(adapter.itemCount - 1)
        }
        Thread {
            try {
                if (isGroup) {
                    val resolvedTid = SmsHelper.sendGroupText(this, threadId, participants, text, selectedSimId)
                    if (threadId == 0L && resolvedTid > 0L) threadId = resolvedTid
                } else {
                    SmsHelper.sendText(this, address, text, selectedSimId)
                }
                runOnUiThread { loadMessages() }
            } catch (e: SecurityException) {
                runOnUiThread { requireDefaultSmsApp() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Send failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    /**
     * Retries a message whose send failed. The failed telephony row is removed once the retry is
     * away, so it replaces the dead row instead of leaving a duplicate. The body is re-sent verbatim —
     * for an encrypted conversation it is already ciphertext, so re-encrypting would double-wrap it.
     */
    private fun resendMessage(msg: SmsMessage) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "SMS permission required", Toast.LENGTH_SHORT).show()
            return
        }
        if (msg.isMms && !requireDefaultSmsApp()) return
        Thread {
            try {
                when {
                    msg.isMms && msg.mediaUri != null ->
                        // extraRecipients matters here: without it a failed group picture would
                        // resend to the first member only, quietly dropping everyone else.
                        SmsHelper.sendMediaMms(this, address, Uri.parse(msg.mediaUri),
                            msg.mimeType ?: "application/octet-stream", selectedSimId,
                            extraRecipients = if (isGroup) participants.filter { it != address } else emptyList())
                    msg.isMms || isGroup -> {
                        val recipients = if (participants.isNotEmpty()) participants else listOf(address)
                        val resolvedTid = SmsHelper.sendGroupText(this, threadId, recipients, msg.body, selectedSimId)
                        if (threadId == 0L && resolvedTid > 0L) threadId = resolvedTid
                    }
                    // In the private store the body is the plain text (re-encrypted as a new
                    // message); before it, the body is already ciphertext and goes as-is.
                    com.nexlink.app.vault.Vault.isActive(this) -> SmsHelper.sendText(this, address, msg.body, selectedSimId)
                    else -> SmsHelper.sendSms(this, address, msg.body, selectedSimId)
                }
                // Only once the retry is away — an MMS attachment lives in the parts of the failed
                // row itself, so deleting first would take the media with it.
                if (msg.id > 0) {
                    // The failed copy is replaced, not deleted by the user — don't put it in the bin.
                    if (com.nexlink.app.vault.Vault.isActive(this)) com.nexlink.app.vault.Vault.purgeMessage(this, msg.id)
                    else SmsHelper.deleteMessage(this, msg.id, msg.isMms)
                }
                runOnUiThread {
                    Toast.makeText(this, "Resending…", Toast.LENGTH_SHORT).show()
                    loadMessages()
                }
            } catch (e: SecurityException) {
                runOnUiThread { requireDefaultSmsApp() }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Resend failed: ${e.message}", Toast.LENGTH_LONG).show()
                    loadMessages()
                }
            }
        }.start()
    }

    // ── Group membership ──────────────────────────────────────────────────────

    /**
     * Lists who is in the conversation, with a Remove button per person and a way to add more.
     *
     * MMS has no "add to group" operation: a thread *is* its recipient set, so a different set is
     * a different thread. Rather than pretend otherwise, changing the membership opens the
     * conversation for the new set — which is also what the carrier does the moment you send to a
     * different list of people. The old group is hidden from the list (see [ReplacedThreadStore]),
     * never deleted.
     *
     * [members] lets the contact picker hand back a list that isn't in [participants] yet, so the
     * dialog can reopen showing pending additions.
     */
    private fun showMembersDialog(members: List<String>? = null) {
        val current = MembersDialog.clean(members ?: participants)
        if (current.isEmpty()) {
            Toast.makeText(this, "No one to show in this conversation", Toast.LENGTH_SHORT).show()
            return
        }
        MembersDialog.show(this,
            title       = if (current.size > 1) "Group members" else "Members",
            members     = current,
            onAddPeople = { kept -> openAddPeoplePicker(kept) },
            onSave      = { kept -> applyMembership(kept) })
    }

    /** Contact picker for adding people, merged onto whoever is still kept. */
    private fun openAddPeoplePicker(current: List<String>) {
        ContactPickerSheet(
            multiSelect  = true,
            onSinglePick = { _, number -> showMembersDialog(current + number) },
            onGroupPick  = { contacts -> showMembersDialog(current + contacts.map { it.number }) },
            titleText    = "Add people"
        ).show(supportFragmentManager, "add_people")
    }

    /**
     * Opens the conversation for a changed participant set, carrying the group name across so a
     * renamed group keeps its name after someone is added or removed.
     */
    private fun applyMembership(newMembers: List<String>) {
        val cleaned = MembersDialog.clean(newMembers)
        if (cleaned.isEmpty()) return
        // Compare on the same normalised key the thread list uses, so a number merely rewritten
        // as +61… doesn't read as a membership change.
        if (cleaned.map { memberKey(it) }.sorted() == participants.map { memberKey(it) }.sorted()) {
            Toast.makeText(this, "No changes", Toast.LENGTH_SHORT).show()
            return
        }
        val existingName = GroupNameStore.getName(this, participants)
        val newName      = if (cleaned.size > 1)
                               existingName ?: cleaned.joinToString(", ") { SmsHelper.getContactName(this, it) }
                           else SmsHelper.getContactName(this, cleaned.first())

        MaterialAlertDialogBuilder(this)
            .setTitle(if (cleaned.size > 1) "Start group with ${cleaned.size} people?" else "Start chat")
            .setMessage("A group message is addressed to a fixed set of people, so changing who is " +
                        "in it starts a new group with the new set, and new messages go there. " +
                        "The old group is tucked away, not deleted, and comes back if anyone " +
                        "replies in it.")
            .setPositiveButton("Continue") { _, _ ->
                if (cleaned.size > 1 && existingName != null) GroupNameStore.setName(this, cleaned, existingName)
                // Only a group is "replaced". Adding people to a 1:1 leaves that 1:1 a real chat.
                if (isGroup) ReplacedThreadStore.markReplaced(this, threadId)
                startActivity(android.content.Intent(this, ConversationActivity::class.java).apply {
                    putExtra("address", cleaned.first())
                    putExtra("contact_name", newName)
                    putExtra("thread_id", 0L)
                    putStringArrayListExtra("participants", ArrayList(cleaned))
                })
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Last 9 digits, matching the thread list's dedup key; alphanumeric senders keep their text. */
    private fun memberKey(address: String) = MembersDialog.memberKey(address)

    // ── Attachments ───────────────────────────────────────────────────────────

    private fun showAttachPicker() {
        NexPopup.show(b.btnAttach, listOf(
            NexPopup.Item("Camera",     R.drawable.ic_camera) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) launchCamera()
                else reqCameraPermLauncher.launch(Manifest.permission.CAMERA)
            },
            NexPopup.Item("Photo",           R.drawable.ic_attach)  { galleryLauncher.launch("image/*") },
            NexPopup.Item("Photos & videos", R.drawable.ic_attach)  {
                mediaMultiLauncher.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            },
            NexPopup.Item("Video",           R.drawable.ic_attach)  { videoLauncher.launch("video/*") },
            NexPopup.Item("Audio file",      R.drawable.ic_mic)     { audioLauncher.launch("audio/*") },
            NexPopup.Item("File",            R.drawable.ic_attach)  { fileLauncher.launch("*/*") }
        ))
    }

    private fun launchCamera() {
        val dir = File(cacheDir, "attachments").also { it.mkdirs() }
        val tmp = File(dir, "photo_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", tmp)
        cameraUri = uri
        cameraLauncher.launch(uri)
    }

    private fun sendMultipleMedia(uris: List<android.net.Uri>) {
        if (address.isEmpty()) return
        if (!requireDefaultSmsApp()) return
        val optimistic = SmsMessage(
            id = -System.currentTimeMillis(), threadId = threadId, address = address, body = "",
            timestamp = System.currentTimeMillis(), isIncoming = false, isMms = true,
            mediaUri = uris.first().toString(),
            mimeType = contentResolver.getType(uris.first()) ?: "image/jpeg"
        )
        adapter.addOptimistic(optimistic)
        b.recycler.scrollToPosition(adapter.itemCount - 1)
        Thread {
            try {
                SentMmsStore.save(this, optimistic)
                SmsHelper.sendMultipleMediaMms(this, address, uris, selectedSimId,
                    extraRecipients = if (isGroup) participants.drop(1) else emptyList())
                runOnUiThread { loadMessages() }
            } catch (e: SecurityException) {
                runOnUiThread { requireDefaultSmsApp() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Send failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun sendAttachment(uri: android.net.Uri, mimeType: String) {
        if (address.isEmpty()) return
        if (!requireDefaultSmsApp()) return

        // Images are auto-compressed by compressForMms — no pre-check needed.
        // Non-image files (audio, video, docs) can't be compressed so enforce the carrier limit.
        val isImage = mimeType.startsWith("image/")
        if (!isImage) {
            val maxBytes = 2L * 1024 * 1024
            val fileBytes = runCatching {
                contentResolver.query(uri,
                    arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getLong(0) else 0L
                } ?: 0L
            }.getOrDefault(0L)
            if (fileBytes > maxBytes) {
                val sizeMb = "%.1f".format(fileBytes / 1_048_576.0)
                Toast.makeText(this,
                    "File too large (${sizeMb} MB). Maximum MMS size is 2 MB.",
                    Toast.LENGTH_LONG).show()
                return
            }
        }

        val optimisticMsg = SmsMessage(
            id          = -(System.currentTimeMillis()),
            threadId    = threadId,
            address     = address,
            body        = when {
                mimeType.startsWith("audio/") -> "🎤 Voice message"
                mimeType.startsWith("video/") -> "🎬 Video"
                else                          -> ""
            },
            timestamp   = System.currentTimeMillis(),
            isIncoming  = false,
            isMms       = true,
            isVoice     = mimeType.startsWith("audio/"),
            mediaUri    = uri.toString(),
            mimeType    = if (mimeType.startsWith("image/")) "image/jpeg" else mimeType
        )
        adapter.addOptimistic(optimisticMsg)
        b.recycler.scrollToPosition(adapter.itemCount - 1)

        Thread {
            try {
                SentMmsStore.save(this, optimisticMsg)
                SmsHelper.sendMediaMms(this, address, uri, mimeType, selectedSimId,
                    extraRecipients = if (isGroup) participants.drop(1) else emptyList())
                runOnUiThread { loadMessages() }
            } catch (e: SecurityException) {
                runOnUiThread { requireDefaultSmsApp() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Send failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    // ── Forward ───────────────────────────────────────────────────────────────

    private fun showForwardPicker(msg: SmsMessage) {
        Thread {
            val convs = SmsHelper.getConversations(this, 20)
            runOnUiThread {
                val names = convs.map { it.contactName.ifBlank { it.address } }.toTypedArray()
                MaterialAlertDialogBuilder(this)
                    .setTitle("Forward to…")
                    .setItems(names) { _, i ->
                        val c = convs[i]
                        android.content.Intent(this, ConversationActivity::class.java).also { intent ->
                            intent.putExtra("address", c.address)
                            intent.putExtra("contact_name", c.contactName)
                            intent.putExtra("thread_id", c.threadId)
                            intent.putStringArrayListExtra("participants", ArrayList(c.participants))
                            intent.putExtra("forward_text", msg.body)
                            startActivity(intent)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }.start()
    }

    // ── SIM picker ────────────────────────────────────────────────────────────

    private fun showSimPicker(sendAfter: Boolean) {
        val items = sims.map { simLabel(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Choose SIM")
            .setItems(items) { _, i ->
                selectedSimId = sims[i].subscriptionId
                b.tvSimIndicator.text = simLabel(sims[i])
                b.tvSimIndicator.visibility = View.VISIBLE
                if (sendAfter) sendMessage()
            }
            .show()
    }

    // Sends the promo as a SEPARATE SMS (if enabled) then returns just the bare key token.
    // Keeping the token in its own SMS avoids multi-part fragmentation that can break parsing.
    private fun sendPromoIfEnabled() {
        if (!NotificationPrefs.isKeyExchangePromoEnabled(this)) return
        val promo = "This is an automated key exchange message from NexLink. " +
            "Your contact is establishing an end-to-end encrypted channel. " +
            "No action is required on your part — this message can be safely disregarded."
        SmsHelper.sendSms(this, address, promo, -1)
    }

    private fun simLabel(sim: SimInfo): String {
        val num = sim.number?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
        return "SIM ${sim.slotIndex + 1}: ${sim.displayName}$num"
    }

    // ── Voice recording ───────────────────────────────────────────────────────

    private fun startRecording() {
        try {
            audioFile = File(cacheDir, "voice_${System.currentTimeMillis()}.amr")
            mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this)
                            else @Suppress("DEPRECATION") MediaRecorder()
            mediaRecorder!!.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.AMR_NB)
                setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                setOutputFile(audioFile!!.absolutePath)
                prepare(); start()
            }
            isRecording = true
            b.btnVoice.setColorFilter(Color.RED, PorterDuff.Mode.SRC_IN)
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot record: ${e.message}", Toast.LENGTH_SHORT).show()
            cancelRecording()
        }
    }

    private fun stopAndSendRecording() {
        if (!isRecording) return
        try { mediaRecorder?.stop(); mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null; isRecording = false
        b.btnVoice.clearColorFilter()
        val file = audioFile ?: return
        audioFile = null
        if (!file.exists() || file.length() < 500) { file.delete(); return }
        if (!requireDefaultSmsApp()) { file.delete(); return }

        val audioUri = android.net.Uri.fromFile(file)
        val optimisticVoice = SmsMessage(
            id         = -System.currentTimeMillis(),
            address    = address,
            body       = "🎤 Voice message",
            timestamp  = System.currentTimeMillis(),
            isIncoming = false,
            isMms      = true,
            isVoice    = true,
            mediaUri   = audioUri.toString(),
            mimeType   = "audio/amr"
        )
        adapter.addOptimistic(optimisticVoice)
        b.recycler.scrollToPosition(adapter.itemCount - 1)

        Thread {
            try {
                SentMmsStore.save(this, optimisticVoice)
                SmsHelper.sendVoiceMms(this, address, file, selectedSimId)
                runOnUiThread { loadMessages() }
            } catch (e: SecurityException) {
                file.delete()
                runOnUiThread { Toast.makeText(this,
                    "Voice messages require NexLink as the default SMS app.",
                    Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                file.delete()
                runOnUiThread { Toast.makeText(this, "Voice send failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun cancelRecording() {
        try { mediaRecorder?.stop(); mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null; isRecording = false
        b.btnVoice.clearColorFilter()
        audioFile?.delete(); audioFile = null
    }
}
