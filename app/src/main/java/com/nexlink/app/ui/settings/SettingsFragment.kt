package com.nexlink.app.ui.settings

import com.nexlink.app.db.PrivacyPrefs
import com.nexlink.app.ui.AppLock

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.*
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.nexlink.app.R
import com.nexlink.app.databinding.FragmentSettingsBinding
import com.nexlink.app.ui.NexPopup
import com.nexlink.app.db.BlockStore
import com.nexlink.app.db.DeletedConversation
import com.nexlink.app.db.DeletedMessage
import com.nexlink.app.db.IconPrefs
import com.nexlink.app.db.NotificationPrefs
import com.nexlink.app.db.RecycleBinStore
import com.nexlink.app.db.SmsBackupHelper
import com.nexlink.app.services.NexLinkNotificationListener
import androidx.activity.result.contract.ActivityResultContracts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsFragment : Fragment() {

    private sealed class BinEntry {
        abstract val deletedAt: Long
        data class Conv(val d: DeletedConversation) : BinEntry() { override val deletedAt get() = d.deletedAt }
        data class Msg(val d: DeletedMessage)       : BinEntry() { override val deletedAt get() = d.deletedAt }
    }

    private var _b: FragmentSettingsBinding? = null
    private val b get() = _b!!
    private var socialsExpanded = false

    // Passphrase held only between the dialog and the file picker returning.
    private var pendingPass: CharArray? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val pass = pendingPass; pendingPass = null
        if (uri == null || pass == null) return@registerForActivityResult
        val ctx = requireContext()
        val wait = progressDialog("Making locked backup…")
        Thread {
            try {
                val count = ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    com.nexlink.app.vault.VaultBackup.export(ctx, out, pass)
                } ?: 0
                activity?.runOnUiThread {
                    wait.dismiss()
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle("Locked backup saved")
                        .setMessage("$count messages. Keep the passphrase somewhere safe — without it the backup can't be opened, by anyone, including you.")
                        .setPositiveButton("OK", null).show()
                }
            } catch (e: Exception) {
                activity?.runOnUiThread { wait.dismiss(); Toast.makeText(ctx, "Backup failed: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally { java.util.Arrays.fill(pass, ' ') }
        }.start()
    }

    private val restoreLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        askPassphrase(confirm = false) { pass ->
            val ctx = requireContext()
            val wait = progressDialog("Restoring…")
            Thread {
                try {
                    val n = ctx.contentResolver.openInputStream(uri)?.use { inp ->
                        com.nexlink.app.vault.VaultBackup.import(ctx, inp, pass)
                    } ?: 0
                    activity?.runOnUiThread { wait.dismiss(); Toast.makeText(ctx, "Restored $n messages", Toast.LENGTH_LONG).show(); refreshVault() }
                } catch (e: com.nexlink.app.vault.VaultBackup.WrongPassphrase) {
                    activity?.runOnUiThread { wait.dismiss(); Toast.makeText(ctx, e.message, Toast.LENGTH_LONG).show() }
                } catch (e: Exception) {
                    activity?.runOnUiThread { wait.dismiss(); Toast.makeText(ctx, "Restore failed: ${e.message}", Toast.LENGTH_LONG).show() }
                } finally { java.util.Arrays.fill(pass, ' ') }
            }.start()
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        val ctx = requireContext()
        Thread {
            try {
                val result = ctx.contentResolver.openInputStream(uri)?.use { inp ->
                    SmsBackupHelper.importFromXml(ctx, inp)
                } ?: SmsBackupHelper.ImportResult(0, 0)
                activity?.runOnUiThread {
                    Toast.makeText(ctx,
                        "Imported ${result.imported} messages (${result.skipped} skipped)",
                        Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                activity?.runOnUiThread {
                    Toast.makeText(ctx, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    override fun onCreateView(i: LayoutInflater, c: ViewGroup?, s: Bundle?): View {
        _b = FragmentSettingsBinding.inflate(i, c, false); return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        b.btnNotifAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        b.btnAccessibility.setOnClickListener {
            com.nexlink.app.ui.SentCaptureDisclosure.show(requireContext())
        }
        b.btnAppSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", requireContext().packageName, null)
            })
        }
        b.btnSetDefaultSms.setOnClickListener {
            (activity as? com.nexlink.app.MainActivity)?.requestDefaultSmsRole()
        }
        b.btnBuyMeCoffee.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://buymeacoffee.com/THVjQ")))
        }

        b.btnExportSms.setOnClickListener {
            if (!com.nexlink.app.vault.Vault.isActive(requireContext())) {
                Toast.makeText(requireContext(), "Available once your messages are in private storage", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            askPassphrase(confirm = true) { pass ->
                pendingPass = pass
                val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                exportLauncher.launch("NexLink_backup_$ts.nxbackup")
            }
        }
        b.btnRestoreBackup.setOnClickListener {
            if (!com.nexlink.app.vault.Vault.isActive(requireContext())) {
                Toast.makeText(requireContext(), "Available once your messages are in private storage", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            restoreLauncher.launch(arrayOf("*/*"))
        }
        b.btnRemoveCopies.setOnClickListener { confirmRemoveCopies() }
        b.btnSwitchApp.setOnClickListener { confirmSwitchApp() }

        b.btnImportSms.setOnClickListener {
            val ctx = requireContext()
            if (!com.nexlink.app.db.SmsHelper.isDefaultSmsApp(ctx)) {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Default SMS app required")
                    .setMessage("To import messages, NexLink must be set as your default SMS app.")
                    .setPositiveButton("Open settings") { _, _ ->
                        (activity as? com.nexlink.app.MainActivity)?.requestDefaultSmsRole()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                return@setOnClickListener
            }
            importLauncher.launch(arrayOf("text/xml", "application/xml", "*/*"))
        }

        b.btnReportBug.setOnClickListener { BugReport.send(requireContext()) }

        val ctx = requireContext()

        // RCS toggle
        b.switchRcs.isChecked = NotificationPrefs.isRcsEnabled(ctx)
        b.switchRcs.setOnCheckedChangeListener { _, isChecked ->
            NotificationPrefs.setRcsEnabled(ctx, isChecked)
        }

        // Encryption master toggle
        b.switchEncryption.isChecked = NotificationPrefs.isEncryptionEnabled(ctx)
        b.switchEncryption.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked) {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Disable Encryption?")
                    .setMessage("Messages will no longer be encrypted. This cannot be undone for existing sessions without re-sending a key exchange.")
                    .setPositiveButton("Disable") { _, _ -> NotificationPrefs.setEncryptionEnabled(ctx, false) }
                    .setNegativeButton("Cancel") { _, _ -> b.switchEncryption.isChecked = true }
                    .show()
            } else {
                NotificationPrefs.setEncryptionEnabled(ctx, true)
            }
        }

        // Key exchange promo toggle
        b.switchKeyExchangePromo.isChecked = NotificationPrefs.isKeyExchangePromoEnabled(ctx)
        b.switchKeyExchangePromo.setOnCheckedChangeListener { _, isChecked ->
            NotificationPrefs.setKeyExchangePromoEnabled(ctx, isChecked)
        }

        // Social Inbox master switch
        b.switchInbox.isChecked = NotificationPrefs.isInboxEnabled(ctx)
        applyInboxVisibility()
        b.switchInbox.setOnCheckedChangeListener { _, isChecked ->
            NotificationPrefs.setInboxEnabled(ctx, isChecked)
            applyInboxVisibility()
            (activity as? com.nexlink.app.MainActivity)?.refreshInboxTab()
            if (isChecked && !hasNotificationAccess()) {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Allow Notification Access")
                    .setMessage("The Inbox reads WhatsApp, Signal, Telegram and Messenger notifications.\n\nTap Grant, then enable NexLink in the list.")
                    .setPositiveButton("Grant") { _, _ ->
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                    .setNegativeButton("Not Now", null)
                    .show()
            }
        }

        // Suppress-source toggle
        b.switchSuppressSource.isChecked = NotificationPrefs.isSuppressSourceEnabled(ctx)
        b.switchSuppressSource.setOnCheckedChangeListener { _, isChecked ->
            NotificationPrefs.setSuppressSource(ctx, isChecked)
        }

        // Suppress call notifications toggle
        b.switchSuppressCallNotifs.isChecked = NotificationPrefs.isSuppressCallNotifs(ctx)
        b.switchSuppressCallNotifs.setOnCheckedChangeListener { _, isChecked ->
            NotificationPrefs.setSuppressCallNotifs(ctx, isChecked)
        }

        // Pass-through media toggle
        b.switchPassThroughMedia.isChecked = NotificationPrefs.isPassThroughMedia(ctx)
        b.switchPassThroughMedia.setOnCheckedChangeListener { _, isChecked ->
            NotificationPrefs.setPassThroughMedia(ctx, isChecked)
        }

        // Platform toggles
        val platformSwitches = mapOf(
            "Signal"    to b.switchPlatformSignal,
            "Telegram"  to b.switchPlatformTelegram,
            "WhatsApp"  to b.switchPlatformWhatsapp,
            "Messenger" to b.switchPlatformMessenger,
            "Discord"   to b.switchPlatformDiscord,
            "Instagram" to b.switchPlatformInstagram,
            "Steam"     to b.switchPlatformSteam
        )
        platformSwitches.forEach { (platform, switch) ->
            switch.isChecked = NotificationPrefs.isPlatformEnabled(ctx, platform)
            switch.setOnCheckedChangeListener { _, isChecked ->
                NotificationPrefs.setPlatformEnabled(ctx, platform, isChecked)
            }
        }

        // Social platforms collapsible
        b.cardSocialPlatforms.visibility = View.GONE
        b.btnToggleSocials.setOnClickListener {
            socialsExpanded = !socialsExpanded
            b.cardSocialPlatforms.visibility = if (socialsExpanded) View.VISIBLE else View.GONE
            b.btnToggleSocials.setImageResource(
                if (socialsExpanded) com.nexlink.app.R.drawable.ic_expand_less
                else com.nexlink.app.R.drawable.ic_expand_more
            )
        }

        setupSecurity()
        refreshVault()

        // Blocked Numbers
        refreshBlockedCount()
        b.rowBlockedNumbers.setOnClickListener { showBlockedNumbersDialog() }

        // Recycle Bin
        refreshRecycleBinCount()
        b.rowRecycleBin.setOnClickListener { showRecycleBinDialog() }

        // Share Contact (QR)
        b.rowShareContact.setOnClickListener { showQrContactDialog() }

        // Appearance — Dark Mode
        refreshDarkModeLabel()
        b.rowDarkMode.setOnClickListener { showDarkModeDialog(it) }

        // Appearance — App Icon
        refreshIconLabels()
        b.rowAppIcon.setOnClickListener { showAppIconDialog() }
        b.rowNotifIcon.setOnClickListener { showNotifIconDialog() }

        // Connectivity — Computer Bridge
        refreshBridgeSummary()
        b.rowBridge.setOnClickListener {
            startActivity(Intent(requireContext(), com.nexlink.app.ui.bridge.BridgeSettingsActivity::class.java))
        }

        // Developer — Debug console
        refreshDebugSummary()
        b.rowDebug.setOnClickListener {
            startActivity(Intent(requireContext(), DebugActivity::class.java))
        }
    }

    private fun refreshBridgeSummary() {
        val ctx = context ?: return
        b.tvBridgeSummary.text = when {
            com.nexlink.app.db.BridgePrefs.isEnabled(ctx) && com.nexlink.app.db.BridgePrefs.isLinked(ctx) ->
                "Connected — ${com.nexlink.app.db.BridgePrefs.serverHost(ctx)}"
            com.nexlink.app.db.BridgePrefs.isDisclaimerAccepted(ctx) &&
                com.nexlink.app.db.BridgePrefs.getServerUrl(ctx).isNotBlank() ->
                "Setup incomplete"
            else -> "Off"
        }
    }

    private fun refreshDebugSummary() {
        val ctx = context ?: return
        val total = com.nexlink.app.db.DebugLog.all(ctx).size
        b.tvDebugSummary.text = if (total == 0)
            "Sent, received & shown messages, diagnostics"
        else
            "$total events · sent ${com.nexlink.app.db.DebugLog.count(ctx, com.nexlink.app.db.DebugLog.CAT_SENT)}, " +
            "received ${com.nexlink.app.db.DebugLog.count(ctx, com.nexlink.app.db.DebugLog.CAT_RECEIVED)}, " +
            "shown ${com.nexlink.app.db.DebugLog.count(ctx, com.nexlink.app.db.DebugLog.CAT_SHOWN)}"
    }

    private fun hasNotificationAccess(): Boolean {
        val ctx = context ?: return false
        val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
        return android.content.ComponentName(ctx, NexLinkNotificationListener::class.java).flattenToString() in enabled
    }

    /** The social-app settings only mean anything while the Social Inbox is on. */
    private fun applyInboxVisibility() {
        val on = NotificationPrefs.isInboxEnabled(requireContext())
        val vis = if (on) View.VISIBLE else View.GONE
        listOf(b.rowSuppressSource, b.rowSuppressCallNotifs, b.rowPassThroughMedia,
            b.rowSocialsHeader, b.btnNotifAccess, b.statusNotif.parent as View,
            b.btnAccessibility, b.statusAccessibility.parent as View).forEach { it.visibility = vis }
        if (!on) b.cardSocialPlatforms.visibility = View.GONE
        else if (socialsExpanded) b.cardSocialPlatforms.visibility = View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
        refreshVault()
        refreshBlockedCount()
        refreshRecycleBinCount()
        refreshDarkModeLabel()
        refreshIconLabels()
        refreshDebugSummary()
        refreshBridgeSummary()

        // Refresh all switch states in case they were changed externally
        val ctx = context ?: return
        b.switchRcs.isChecked = NotificationPrefs.isRcsEnabled(ctx)
        b.switchEncryption.isChecked = NotificationPrefs.isEncryptionEnabled(ctx)
        b.switchKeyExchangePromo.isChecked = NotificationPrefs.isKeyExchangePromoEnabled(ctx)
        b.switchSuppressSource.isChecked = NotificationPrefs.isSuppressSourceEnabled(ctx)
        b.switchSuppressCallNotifs.isChecked = NotificationPrefs.isSuppressCallNotifs(ctx)
        b.switchPassThroughMedia.isChecked = NotificationPrefs.isPassThroughMedia(ctx)

        val platformSwitches = mapOf(
            "Signal"    to b.switchPlatformSignal,
            "Telegram"  to b.switchPlatformTelegram,
            "WhatsApp"  to b.switchPlatformWhatsapp,
            "Messenger" to b.switchPlatformMessenger,
            "Discord"   to b.switchPlatformDiscord,
            "Instagram" to b.switchPlatformInstagram,
            "Steam"     to b.switchPlatformSteam
        )
        platformSwitches.forEach { (platform, switch) ->
            switch.isChecked = NotificationPrefs.isPlatformEnabled(ctx, platform)
        }
    }

    private fun refreshBlockedCount() {
        val ctx = context ?: return
        val count = BlockStore.blockedSet(ctx).size
        b.tvBlockedCount.text = if (count == 0) "No blocked numbers" else "$count blocked"
    }

    private fun refreshRecycleBinCount() {
        val ctx = context ?: return
        Thread {   // the private store has to look the bin up — not on the UI thread
            val convCount = RecycleBinStore.getAll(ctx).size
            val msgCount  = RecycleBinStore.getMessages(ctx).size
            activity?.runOnUiThread { if (_b != null) showBinCount(convCount, msgCount) }
        }.start()
    }

    private fun showBinCount(convCount: Int, msgCount: Int) {
        val total = convCount + msgCount
        b.tvRecycleBinCount.text = when {
            total == 0   -> "Empty"
            convCount > 0 && msgCount > 0 ->
                "$convCount chat${if (convCount != 1) "s" else ""}, $msgCount message${if (msgCount != 1) "s" else ""}"
            convCount > 0 ->
                "$convCount deleted chat${if (convCount != 1) "s" else ""}"
            else ->
                "$msgCount deleted message${if (msgCount != 1) "s" else ""}"
        }
    }

    private fun showBlockedNumbersDialog() {
        val ctx = requireContext()
        val blocked = BlockStore.blockedSet(ctx).toList()
        if (blocked.isEmpty()) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Blocked Numbers")
                .setMessage("No blocked numbers.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val dp = ctx.resources.displayMetrics.density
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
        }
        var dialog: AlertDialog? = null
        dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("Blocked Numbers")
            .setView(android.widget.ScrollView(ctx).apply { addView(container) })
            .setNegativeButton("Close", null)
            .show()
        blocked.forEach { num ->
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((20 * dp).toInt(), (14 * dp).toInt(), (20 * dp).toInt(), (14 * dp).toInt())
                isClickable = true; isFocusable = true
            }
            row.addView(android.widget.TextView(ctx).apply {
                text = num; textSize = 15f
                setTextColor(resources.getColor(R.color.text, null))
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            container.addView(row)
            row.setOnClickListener {
                NexPopup.show(row, listOf(
                    NexPopup.Item("Unblock", R.drawable.ic_clear, isDestructive = true) {
                        dialog?.dismiss()
                        BlockStore.unblock(ctx, num)
                        refreshBlockedCount()
                        Toast.makeText(ctx, "Unblocked $num", Toast.LENGTH_SHORT).show()
                    }
                ))
            }
        }
    }

    private fun showRecycleBinDialog() {
        val ctx = requireContext()
        Thread {
            val convs = RecycleBinStore.getAll(ctx)
            val msgs  = RecycleBinStore.getMessages(ctx)
            activity?.runOnUiThread { if (_b != null) showRecycleBinDialog(convs, msgs) }
        }.start()
    }

    private fun showRecycleBinDialog(convs: List<com.nexlink.app.db.DeletedConversation>,
                                     msgs: List<com.nexlink.app.db.DeletedMessage>) {
        val ctx = requireContext()
        if (convs.isEmpty() && msgs.isEmpty()) {
            MaterialAlertDialogBuilder(ctx).setTitle("Recycle Bin").setMessage("The recycle bin is empty.")
                .setPositiveButton("OK", null).show()
            return
        }
        NexPopup.show(b.rowRecycleBin, buildList {
            add(NexPopup.Item("All (${convs.size + msgs.size})", R.drawable.ic_inbox) {
                showBinSection(ctx, (convs.map { BinEntry.Conv(it) } + msgs.map { BinEntry.Msg(it) })
                    .sortedByDescending { it.deletedAt })
            })
            if (convs.isNotEmpty()) add(NexPopup.Item("Chats (${convs.size})", R.drawable.ic_sms) {
                showBinSection(ctx, convs.map { BinEntry.Conv(it) })
            })
            if (msgs.isNotEmpty()) add(NexPopup.Item("Messages (${msgs.size})", R.drawable.ic_compose) {
                showBinSection(ctx, msgs.map { BinEntry.Msg(it) })
            })
            add(NexPopup.Item("Clear all", R.drawable.ic_delete, isDestructive = true) {
                MaterialAlertDialogBuilder(ctx).setTitle("Clear recycle bin?")
                    .setMessage("All items will be permanently removed.")
                    .setPositiveButton("Clear") { _, _ -> RecycleBinStore.clear(ctx); refreshRecycleBinCount() }
                    .setNegativeButton("Cancel", null).show()
            })
        })
    }

    private fun showBinSection(ctx: android.content.Context, entries: List<BinEntry>) {
        val now = System.currentTimeMillis()
        fun daysLeft(at: Long) = (RecycleBinStore.DAYS - ((now - at) / 86_400_000)).coerceAtLeast(0)
        val dp = ctx.resources.displayMetrics.density

        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        var dialog: AlertDialog? = null
        dialog = MaterialAlertDialogBuilder(ctx).setTitle("Recycle Bin")
            .setView(android.widget.ScrollView(ctx).apply { addView(container) })
            .setNegativeButton("Close", null)
            .show()

        entries.forEach { entry ->
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding((20 * dp).toInt(), (14 * dp).toInt(), (20 * dp).toInt(), (14 * dp).toInt())
                isClickable = true; isFocusable = true
            }
            when (entry) {
                is BinEntry.Conv -> {
                    val d = entry.d
                    row.addView(android.widget.TextView(ctx).apply {
                        text = "💬 ${d.contactName.ifBlank { d.address }}"
                        textSize = 14f; setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(resources.getColor(R.color.text, null))
                    })
                    if (d.lastMessage.isNotBlank()) row.addView(android.widget.TextView(ctx).apply {
                        text = d.lastMessage.take(80); textSize = 12f
                        setTextColor(resources.getColor(R.color.muted, null))
                    })
                    row.addView(android.widget.TextView(ctx).apply {
                        text = "${daysLeft(d.deletedAt)} days left"; textSize = 11f
                        setTextColor(resources.getColor(R.color.accent, null))
                    })
                    row.setOnClickListener {
                        NexPopup.show(row, listOf(
                            NexPopup.Item("Restore", R.drawable.ic_open_in_app) {
                                dialog?.dismiss()
                                Thread { RecycleBinStore.restoreConversation(ctx, d.threadId) }.start()
                                refreshRecycleBinCount()
                                Toast.makeText(ctx, "Conversation restored", Toast.LENGTH_SHORT).show()
                            },
                            NexPopup.Item("Delete permanently", R.drawable.ic_delete, isDestructive = true) {
                                dialog?.dismiss()
                                Thread { RecycleBinStore.purgeConversation(ctx, d.threadId) }.start()
                                refreshRecycleBinCount()
                                Toast.makeText(ctx, "Permanently deleted", Toast.LENGTH_SHORT).show()
                            }
                        ))
                    }
                }
                is BinEntry.Msg -> {
                    val d = entry.d
                    row.addView(android.widget.TextView(ctx).apply {
                        text = "✉ ${d.address}"
                        textSize = 14f; setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(resources.getColor(R.color.text, null))
                    })
                    row.addView(android.widget.TextView(ctx).apply {
                        text = d.body.trim().take(80).ifBlank { "(media)" }; textSize = 12f
                        setTextColor(resources.getColor(R.color.muted, null))
                    })
                    row.addView(android.widget.TextView(ctx).apply {
                        text = "${daysLeft(d.deletedAt)} days left"; textSize = 11f
                        setTextColor(resources.getColor(R.color.accent, null))
                    })
                    row.setOnClickListener {
                        NexPopup.show(row, buildList {
                            if (RecycleBinStore.canRestore(ctx)) add(NexPopup.Item("Restore", R.drawable.ic_open_in_app) {
                                dialog?.dismiss()
                                Thread { RecycleBinStore.restoreMessage(ctx, d.id) }.start()
                                refreshRecycleBinCount()
                                Toast.makeText(ctx, "Message restored", Toast.LENGTH_SHORT).show()
                            })
                            add(NexPopup.Item("Delete permanently", R.drawable.ic_delete, isDestructive = true) {
                                dialog?.dismiss()
                                Thread { RecycleBinStore.purgeMessage(ctx, d.id) }.start()
                                refreshRecycleBinCount()
                                Toast.makeText(ctx, "Message permanently deleted", Toast.LENGTH_SHORT).show()
                            })
                        })
                    }
                }
            }
            container.addView(row)
            // Thin divider
            container.addView(android.view.View(ctx).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1
                ).apply { marginStart = (20 * dp).toInt() }
                setBackgroundColor(ctx.getColor(com.nexlink.app.R.color.divider))
            })
        }
    }

    private fun showQrContactDialog() {
        val ctx = requireContext()
        val dialogView = layoutInflater.inflate(com.nexlink.app.R.layout.dialog_qr_contact, null)
        val dialog = MaterialAlertDialogBuilder(ctx).setView(dialogView).create()

        val ivQr         = dialogView.findViewById<android.widget.ImageView>(com.nexlink.app.R.id.ivQrCode)
        val tvQrTitle    = dialogView.findViewById<android.widget.TextView>(com.nexlink.app.R.id.tvQrTitle)
        val tvIndex      = dialogView.findViewById<android.widget.TextView>(com.nexlink.app.R.id.tvContactIndex)
        val btnPrev      = dialogView.findViewById<android.widget.ImageButton>(com.nexlink.app.R.id.btnPrev)
        val btnNext      = dialogView.findViewById<android.widget.ImageButton>(com.nexlink.app.R.id.btnNext)
        val btnAdd       = dialogView.findViewById<android.widget.ImageButton>(com.nexlink.app.R.id.btnAddContact)
        val rowDetails   = dialogView.findViewById<android.view.View>(com.nexlink.app.R.id.rowDetails)
        val ivToggleArrow= dialogView.findViewById<android.widget.ImageView>(com.nexlink.app.R.id.ivDetailsArrow)
        val layoutDetails= dialogView.findViewById<android.view.View>(com.nexlink.app.R.id.layoutDetails)
        val etTitle      = dialogView.findViewById<android.widget.EditText>(com.nexlink.app.R.id.etTitle)
        val etFirst      = dialogView.findViewById<android.widget.EditText>(com.nexlink.app.R.id.etFirstName)
        val etLast       = dialogView.findViewById<android.widget.EditText>(com.nexlink.app.R.id.etLastName)
        val etPhone      = dialogView.findViewById<android.widget.EditText>(com.nexlink.app.R.id.etPhone)
        val etEmail      = dialogView.findViewById<android.widget.EditText>(com.nexlink.app.R.id.etEmail)
        val btnSave      = dialogView.findViewById<android.widget.Button>(com.nexlink.app.R.id.btnSaveContact)
        val btnDelete    = dialogView.findViewById<android.widget.Button>(com.nexlink.app.R.id.btnDeleteContact)

        val prefs = com.nexlink.app.vault.SecurePrefs.get(ctx, "nx_qr_contact")
        val emptyContact = mapOf("title" to "", "first" to "", "last" to "", "phone" to "", "email" to "")
        val contacts = loadQrContacts(prefs).toMutableList()
        if (contacts.isEmpty()) contacts.add(emptyContact)
        var currentIndex = 0

        fun generateQr(vcard: String) {
            try {
                val writer = com.google.zxing.qrcode.QRCodeWriter()
                val matrix = writer.encode(vcard, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512)
                val bmp = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.RGB_565)
                for (x in 0 until 512) for (y in 0 until 512)
                    bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                ivQr.setImageBitmap(bmp)
            } catch (e: Exception) {
                Toast.makeText(ctx, "QR error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        fun buildVcard(c: Map<String, String>) = buildString {
            appendLine("BEGIN:VCARD"); appendLine("VERSION:3.0")
            val name = "${c["first"].orEmpty()} ${c["last"].orEmpty()}".trim()
            if (name.isNotEmpty()) appendLine("FN:$name")
            val phone = c["phone"].orEmpty()
            if (phone.isNotEmpty()) appendLine("TEL:$phone")
            val email = c["email"].orEmpty()
            if (email.isNotEmpty()) appendLine("EMAIL:$email")
            appendLine("END:VCARD")
        }

        fun refresh() {
            val c = contacts[currentIndex]
            tvIndex.text = "${currentIndex + 1} / ${contacts.size}"
            btnPrev.isEnabled = currentIndex > 0
            btnNext.isEnabled = currentIndex < contacts.size - 1
            val title = c["title"].orEmpty()
            tvQrTitle.text = title
            tvQrTitle.visibility = if (title.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            etTitle.setText(title)
            etFirst.setText(c["first"].orEmpty())
            etLast.setText(c["last"].orEmpty())
            etPhone.setText(c["phone"].orEmpty())
            etEmail.setText(c["email"].orEmpty())
            generateQr(buildVcard(c))
        }

        btnPrev.setOnClickListener { if (currentIndex > 0) { currentIndex--; refresh() } }
        btnNext.setOnClickListener { if (currentIndex < contacts.size - 1) { currentIndex++; refresh() } }
        btnAdd.setOnClickListener {
            contacts.add(emptyContact.toMutableMap())
            currentIndex = contacts.size - 1
            saveQrContacts(prefs, contacts)
            refresh()
        }

        var detailsVisible = false
        rowDetails.setOnClickListener {
            detailsVisible = !detailsVisible
            layoutDetails.visibility = if (detailsVisible) android.view.View.VISIBLE else android.view.View.GONE
            ivToggleArrow.setImageResource(
                if (detailsVisible) com.nexlink.app.R.drawable.ic_expand_less
                else com.nexlink.app.R.drawable.ic_expand_more
            )
        }

        btnSave.setOnClickListener {
            val updated = mapOf(
                "title" to etTitle.text.toString().trim(),
                "first" to etFirst.text.toString().trim(),
                "last"  to etLast.text.toString().trim(),
                "phone" to etPhone.text.toString().trim(),
                "email" to etEmail.text.toString().trim()
            )
            contacts[currentIndex] = updated
            saveQrContacts(prefs, contacts)
            val title = updated["title"].orEmpty()
            tvQrTitle.text = title
            tvQrTitle.visibility = if (title.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            generateQr(buildVcard(updated))
            Toast.makeText(ctx, "Contact saved", Toast.LENGTH_SHORT).show()
        }

        btnDelete.setOnClickListener {
            if (contacts.size == 1) {
                contacts[0] = emptyContact.toMutableMap()
            } else {
                contacts.removeAt(currentIndex)
                if (currentIndex >= contacts.size) currentIndex = contacts.size - 1
            }
            saveQrContacts(prefs, contacts)
            refresh()
        }

        refresh()
        dialog.show()
    }

    private fun loadQrContacts(prefs: android.content.SharedPreferences): List<Map<String, String>> {
        val json = prefs.getString("contacts_list", null)
        if (json != null) {
            return try {
                val arr = org.json.JSONArray(json)
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    mapOf("title" to o.optString("title"), "first" to o.optString("first"),
                          "last"  to o.optString("last"),  "phone" to o.optString("phone"),
                          "email" to o.optString("email"))
                }
            } catch (_: Exception) { emptyList() }
        }
        // Migrate legacy single-contact prefs
        val first = prefs.getString("first", "").orEmpty()
        val last  = prefs.getString("last",  "").orEmpty()
        val phone = prefs.getString("phone", "").orEmpty()
        val email = prefs.getString("email", "").orEmpty()
        if (first.isNotEmpty() || phone.isNotEmpty()) {
            return listOf(mapOf("title" to "", "first" to first, "last" to last, "phone" to phone, "email" to email))
        }
        return emptyList()
    }

    private fun saveQrContacts(prefs: android.content.SharedPreferences, contacts: List<Map<String, String>>) {
        val arr = org.json.JSONArray()
        contacts.forEach { c ->
            arr.put(org.json.JSONObject().apply {
                put("title", c["title"].orEmpty()); put("first", c["first"].orEmpty())
                put("last",  c["last"].orEmpty());  put("phone", c["phone"].orEmpty())
                put("email", c["email"].orEmpty())
            })
        }
        prefs.edit().putString("contacts_list", arr.toString()).apply()
    }

    private fun updatePermissionStatus() {
        val ctx = requireContext()
        fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

        b.statusSms.text      = if (granted(Manifest.permission.READ_SMS)) "Granted ✓" else "Not granted"
        b.statusContacts.text = if (granted(Manifest.permission.READ_CONTACTS)) "Granted ✓" else "Not granted"
        b.statusCalls.text    = if (granted(Manifest.permission.READ_CALL_LOG)) "Granted ✓" else "Not granted"
        b.statusPhone.text    = if (granted(Manifest.permission.CALL_PHONE)) "Granted ✓" else "Not granted"

        val enabledListeners = Settings.Secure.getString(
            ctx.contentResolver, "enabled_notification_listeners"
        ) ?: ""
        val listenerComp = ComponentName(ctx, NexLinkNotificationListener::class.java).flattenToString()
        b.statusNotif.text = if (listenerComp in enabledListeners) "Granted ✓" else "Not granted — tap button below"

        val accessibilityEnabled = try {
            val enabledServices = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val accessComp = ComponentName(ctx, com.nexlink.app.services.NexLinkAccessibilityService::class.java).flattenToString()
            accessComp in enabledServices
        } catch (_: Exception) { false }
        b.statusAccessibility.text = if (accessibilityEnabled) "Enabled ✓" else "Not enabled — tap button below"

        val isDefault = com.nexlink.app.db.SmsHelper.isDefaultSmsApp(ctx)
        b.btnSetDefaultSms.visibility = if (isDefault) View.GONE else View.VISIBLE
    }

    // ── Dark mode ─────────────────────────────────────────────────────────────

    // ── Private storage ───────────────────────────────────────────────────────

    private fun progressDialog(text: String) = MaterialAlertDialogBuilder(requireContext())
        .setMessage(text).setCancelable(false).show()

    /** Passphrase prompt. [confirm] asks twice (for a new backup) and enforces 8+ characters. */
    private fun askPassphrase(confirm: Boolean, then: (CharArray) -> Unit) {
        val ctx = requireContext()
        val pad = (16 * resources.displayMetrics.density).toInt()
        fun field(hint: String) = android.widget.EditText(ctx).apply {
            this.hint = hint
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        val p1 = field("Passphrase")
        val p2 = field("Same passphrase again")
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad * 3 / 2, pad / 2, pad * 3 / 2, 0)
            addView(p1); if (confirm) addView(p2)
        }
        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (confirm) "Choose a passphrase" else "Backup passphrase")
            .setMessage(if (confirm) "At least 8 characters. There is no way to recover it if it's lost." else null)
            .setView(box)
            .setPositiveButton("OK", null)
            .setNegativeButton("Cancel", null)
            .show()
        dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val a = p1.text.toString()
            when {
                confirm && a.length < 8 -> p1.error = "At least 8 characters"
                confirm && a != p2.text.toString() -> p2.error = "Doesn't match"
                a.isEmpty() -> p1.error = "Enter the passphrase"
                else -> { dlg.dismiss(); then(a.toCharArray()); p1.text.clear(); p2.text.clear() }
            }
        }
    }

    private fun refreshVault() {
        val ctx = context ?: return
        Thread {
            val v = com.nexlink.app.vault.Vault
            val mig = com.nexlink.app.vault.VaultMigration
            val active = v.isActive(ctx)
            val count = if (active) v.messageCount(ctx) else 0L
            val left = if (active && com.nexlink.app.db.SmsHelper.isDefaultSmsApp(ctx)) mig.providerCount(ctx) else 0
            activity?.runOnUiThread {
                if (_b == null) return@runOnUiThread
                b.tvVaultStatus.text = when {
                    active          -> "Private storage: on"
                    mig.isRunning() -> "Private storage: moving messages… ${mig.progress(ctx)}%"
                    else            -> "Private storage: waiting"
                }
                b.tvVaultDetail.text = when {
                    active && left > 0 -> "$count messages, encrypted. $left original copies are still in Android's database."
                    active             -> "$count messages, encrypted. Nothing left in Android's database."
                    mig.isRunning()    -> "Copying your messages in. You can keep using NexLink meanwhile."
                    else               -> "Starts once NexLink is your default texting app."
                }
                b.btnRemoveCopies.visibility = if (active && left > 0) View.VISIBLE else View.GONE
                b.btnRemoveCopies.text = "Remove $left copies from Android's messages"
            }
        }.start()
    }

    private fun confirmRemoveCopies() {
        val ctx = requireContext()
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Remove the originals?")
            .setMessage("Every text and MMS will be deleted from Android's shared message database. " +
                "NexLink keeps its encrypted copy.\n\nAfter this, other apps — and Google's phone backup — " +
                "can no longer see your messages. Making a locked backup first is a good idea.")
            .setPositiveButton("Remove") { _, _ ->
                val wait = progressDialog("Removing…")
                Thread {
                    val n = runCatching { com.nexlink.app.vault.VaultMigration.removeProviderCopies(ctx) }
                    activity?.runOnUiThread {
                        wait.dismiss()
                        Toast.makeText(ctx, n.fold({ "Removed $it copies" }, { "Couldn't remove: ${it.message}" }), Toast.LENGTH_LONG).show()
                        refreshVault()
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun confirmSwitchApp() {
        val ctx = requireContext()
        if (!com.nexlink.app.vault.Vault.isActive(ctx)) {
            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)); return
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Switch texting apps")
            .setMessage("NexLink will first copy your messages back into Android's shared database so your next app can show them, then open Android's default-apps screen.\n\nEncrypted NexLink chats are copied as readable text.")
            .setPositiveButton("Continue") { _, _ ->
                val wait = progressDialog("Handing your messages over…")
                Thread {
                    val r = runCatching { com.nexlink.app.vault.VaultMigration.handBack(ctx) }
                    activity?.runOnUiThread {
                        wait.dismiss()
                        r.onSuccess {
                            Toast.makeText(ctx, "$it messages handed over. Now pick your new texting app.", Toast.LENGTH_LONG).show()
                            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                        }.onFailure { Toast.makeText(ctx, "Couldn't hand over: ${it.message}", Toast.LENGTH_LONG).show() }
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ── Security ──────────────────────────────────────────────────────────────

    private fun setupSecurity() {
        val ctx = requireContext()

        b.switchAppLock.isChecked = PrivacyPrefs.isAppLockEnabled(ctx)
        refreshLockTimeoutRow()
        b.switchAppLock.setOnCheckedChangeListener { sw, isChecked ->
            if (isChecked == PrivacyPrefs.isAppLockEnabled(ctx)) return@setOnCheckedChangeListener
            if (isChecked && !AppLock.canLock(ctx)) {
                sw.isChecked = false
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Set a screen lock first")
                    .setMessage("App lock uses your phone's fingerprint, face or PIN. This phone doesn't have one set up yet. Add one in your phone's Settings → Security, then turn App lock on.")
                    .setPositiveButton("OK", null)
                    .show()
                return@setOnCheckedChangeListener
            }
            PrivacyPrefs.setAppLockEnabled(ctx, isChecked)
            if (isChecked) AppLock.onEnabled()
            activity?.let { AppLock.refresh(it) }
            refreshLockTimeoutRow()
        }
        b.rowLockTimeout.setOnClickListener { anchor ->
            NexPopup.show(anchor, PrivacyPrefs.TIMEOUTS.map { secs ->
                NexPopup.Item(PrivacyPrefs.timeoutLabel(secs), R.drawable.ic_lock) {
                    PrivacyPrefs.setLockTimeoutSeconds(ctx, secs)
                    refreshLockTimeoutRow()
                }
            })
        }

        b.tvLockScreenNotifsValue.text = PrivacyPrefs.LOCKSCREEN_LABELS[PrivacyPrefs.lockScreenLevel(ctx)]
        b.rowLockScreenNotifs.setOnClickListener { anchor ->
            NexPopup.show(anchor, PrivacyPrefs.LOCKSCREEN_LABELS.mapIndexed { i, label ->
                NexPopup.Item(label, R.drawable.ic_lock) {
                    PrivacyPrefs.setLockScreenLevel(ctx, i)
                    b.tvLockScreenNotifsValue.text = label
                }
            })
        }

        b.switchWatchAlerts.isChecked = PrivacyPrefs.isWatchAlerts(ctx)
        b.switchWatchAlerts.setOnCheckedChangeListener { _, on -> PrivacyPrefs.setWatchAlerts(ctx, on) }

        b.switchBlockScreenshots.isChecked = PrivacyPrefs.isBlockScreenshots(ctx)
        b.switchBlockScreenshots.setOnCheckedChangeListener { _, on ->
            PrivacyPrefs.setBlockScreenshots(ctx, on)
            activity?.let { AppLock.refresh(it) }
        }

        b.switchIncognitoKeyboard.isChecked = PrivacyPrefs.isIncognitoKeyboard(ctx)
        b.switchIncognitoKeyboard.setOnCheckedChangeListener { _, on -> PrivacyPrefs.setIncognitoKeyboard(ctx, on) }

        b.switchClearClipboard.isChecked = PrivacyPrefs.isClearClipboard(ctx)
        b.switchClearClipboard.setOnCheckedChangeListener { _, on -> PrivacyPrefs.setClearClipboard(ctx, on) }
    }

    private fun refreshLockTimeoutRow() {
        val ctx = context ?: return
        val on = PrivacyPrefs.isAppLockEnabled(ctx)
        b.rowLockTimeout.visibility = if (on) View.VISIBLE else View.GONE
        b.dividerLockTimeout.visibility = if (on) View.VISIBLE else View.GONE
        b.tvLockTimeoutValue.text = PrivacyPrefs.timeoutLabel(PrivacyPrefs.lockTimeoutSeconds(ctx))
    }

    private fun refreshDarkModeLabel() {
        val ctx = context ?: return
        b.tvDarkModeValue.text = when (NotificationPrefs.getDarkMode(ctx)) {
            1    -> "Light"
            2    -> "Dark"
            else -> "System default"
        }
    }

    private fun showDarkModeDialog(anchor: View) {
        val ctx = requireContext()
        NexPopup.show(anchor, listOf("System default", "Light", "Dark").mapIndexed { i, label ->
            NexPopup.Item(label, R.drawable.ic_settings) {
                NotificationPrefs.setDarkMode(ctx, i)
                AppCompatDelegate.setDefaultNightMode(when (i) {
                    1    -> AppCompatDelegate.MODE_NIGHT_NO
                    2    -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                })
                refreshDarkModeLabel()
            }
        })
    }

    // ── Icon settings ─────────────────────────────────────────────────────────

    private val iconNames = arrayOf(
        "Default", "Design 1", "Design 2", "Design 3", "Design 4", "Design 5",
        "Design 6", "Design 7", "Design 8", "Design 9", "Design 10"
    )

    private val appIconDrawables = intArrayOf(
        R.mipmap.ic_launcher,
        R.mipmap.ic_launcher_1,  R.mipmap.ic_launcher_2,  R.mipmap.ic_launcher_3,
        R.mipmap.ic_launcher_4,  R.mipmap.ic_launcher_5,  R.mipmap.ic_launcher_6,
        R.mipmap.ic_launcher_7,  R.mipmap.ic_launcher_8,  R.mipmap.ic_launcher_9,
        R.mipmap.ic_launcher_10, R.mipmap.ic_launcher_11, R.mipmap.ic_launcher_12
    )

    /**
     * Named by colour, not numbered.
     *
     * These replaced "Design 1".."Design 10", which told the user nothing about
     * which one they were choosing — the whole point of the grid is that you
     * pick the one you like the look of, and the label should agree with what
     * you can see. Default stays first and stays the default.
     */
    private val appIconNames = arrayOf("Default", "Ocean", "Midnight", "Teal", "Violet", "Paper", "Clay", "Navy", "Amber", "Rust", "Coral", "Sage", "Sand")

    private val notifIconDrawables = intArrayOf(
        R.drawable.ic_notif_nexlink,
        R.drawable.ic_notif_custom_1, R.drawable.ic_notif_custom_2, R.drawable.ic_notif_custom_3,
        R.drawable.ic_notif_custom_4, R.drawable.ic_notif_custom_5, R.drawable.ic_notif_custom_6,
        R.drawable.ic_notif_custom_7, R.drawable.ic_notif_custom_8, R.drawable.ic_notif_custom_9,
        R.drawable.ic_notif_custom_10
    )

    private fun refreshIconLabels() {
        val ctx = context ?: return
        b.tvAppIconValue.text   = appIconNames.getOrElse(IconPrefs.getAppIconIndex(ctx)) { "Default" }
        b.tvNotifIconValue.text = iconNames.getOrElse(IconPrefs.getNotifIconIndex(ctx)) { "Default" }
    }

    private fun showIconPickerDialog(
        title: String,
        drawables: IntArray,
        current: Int,
        // The app-icon grid and the notification-icon grid share this dialog and
        // no longer have the same number of entries, so the labels come with the
        // drawables rather than from one array that fits neither.
        labels: Array<String>,
        onSelect: (Int) -> Unit
    ) {
        val ctx = requireContext()
        val dp = ctx.resources.displayMetrics.density
        fun Int.px() = (this * dp).toInt()

        val grid = android.widget.GridView(ctx).apply {
            numColumns = 3
            setPadding(8.px(), 8.px(), 8.px(), 8.px())
            horizontalSpacing = 4.px()
            verticalSpacing = 4.px()
        }

        var dialog: AlertDialog? = null

        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = drawables.size
            override fun getItem(i: Int) = drawables[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(pos: Int, cv: View?, parent: ViewGroup): View {
                val cell = android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                    setPadding(8.px(), 12.px(), 8.px(), 8.px())
                    if (pos == current) {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = 12f * dp
                            setStroke((2f * dp).toInt(), ContextCompat.getColor(ctx, R.color.accent))
                            setColor(ContextCompat.getColor(ctx, R.color.surface2))
                        }
                    }
                }
                val iv = android.widget.ImageView(ctx).apply {
                    layoutParams = android.widget.LinearLayout.LayoutParams(52.px(), 52.px())
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    try { setImageResource(drawables[pos]) } catch (_: Exception) {}
                }
                val tv = android.widget.TextView(ctx).apply {
                    text = labels.getOrElse(pos) { "" }
                    textSize = 11f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(ContextCompat.getColor(ctx, if (pos == current) R.color.accent else R.color.text2))
                    setPadding(0, 4.px(), 0, 0)
                }
                cell.addView(iv)
                cell.addView(tv)
                return cell
            }
        }

        grid.adapter = adapter

        dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setView(grid)
            .setNegativeButton("Cancel", null)
            .create()

        grid.setOnItemClickListener { _, _, pos, _ ->
            onSelect(pos)
            dialog?.dismiss()
        }

        dialog.show()
    }

    private fun showAppIconDialog() {
        val ctx = requireContext()
        val current = IconPrefs.getAppIconIndex(ctx)
        showIconPickerDialog("App Icon", appIconDrawables, current, appIconNames) { which ->
            IconPrefs.setAppIconIndex(ctx, which)
            switchAppIcon(ctx, which)
            if (IconPrefs.getNotifIconIndex(ctx) == 0 || IconPrefs.getNotifIconIndex(ctx) == current) {
                IconPrefs.setNotifIconIndex(ctx, which)
            }
            refreshIconLabels()
            Toast.makeText(ctx, "Icon changed — may take a moment to update on home screen", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showNotifIconDialog() {
        val ctx = requireContext()
        val current = IconPrefs.getNotifIconIndex(ctx)
        showIconPickerDialog("Notification Icon", notifIconDrawables, current, iconNames) { which ->
            IconPrefs.setNotifIconIndex(ctx, which)
            refreshIconLabels()
        }
    }

    private fun switchAppIcon(ctx: android.content.Context, index: Int) {
        val pm = ctx.packageManager
        val pkg = ctx.packageName        // applicationId  = com.thvjq.nexlink
        val ns  = "com.nexlink.app"      // namespace / class prefix
        val allAliases = listOf(".MainActivityDefault") +
            (1..12).map { ".MainActivityIcon$it" }
        val target = if (index == 0) ".MainActivityDefault" else ".MainActivityIcon$index"
        allAliases.forEach { alias ->
            val comp = ComponentName(pkg, ns + alias)  // pkg=identity, class=namespace+name
            val state = if (alias == target)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            try { pm.setComponentEnabledSetting(comp, state, PackageManager.DONT_KILL_APP) }
            catch (_: Exception) {}
        }
    }

    override fun onDestroyView() { super.onDestroyView(); _b = null }
}
