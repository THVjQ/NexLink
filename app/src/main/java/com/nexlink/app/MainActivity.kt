package com.nexlink.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import com.nexlink.app.db.NotificationPrefs
import com.nexlink.app.db.NotificationStore
import com.nexlink.app.services.NexLinkNotificationListener
import com.nexlink.app.databinding.ActivityMainBinding
import com.nexlink.app.ui.SearchablePage
import com.nexlink.app.ui.calls.CallsFragment
import com.nexlink.app.ui.contacts.ContactsFragment
import com.nexlink.app.ui.inbox.InboxFragment
import com.nexlink.app.ui.settings.SettingsFragment
import com.nexlink.app.ui.sms.SmsFragment

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val smsFragment      = SmsFragment()
    private val inboxFragment    = InboxFragment()
    private val callsFragment    = CallsFragment()
    private val contactsFragment = ContactsFragment()
    private val settingsFragment = SettingsFragment()

    // Tab back-stack: Back pops one visited tab at a time (e.g. Signal→Inbox→SMS) instead of
    // jumping straight to SMS, and only exits the app once history is empty.
    private val navHistory = ArrayDeque<Int>()
    private var currentNavId = R.id.nav_sms
    private var navigatingBack = false

    // Play's SMS/Call Log policy: the default-handler prompt must come BEFORE any runtime
    // permission request, and SMS / call-log permissions may only be asked for while NexLink
    // holds that role. Firing them together put the permission dialog on top of the role
    // prompt, which is what got 2.6.0 rejected. So first launch runs as a chain:
    // SMS role → dialer role → remaining runtime permissions → notification access.
    private val smsRoleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // Becoming the default texting app is what allows the move into private storage.
        com.nexlink.app.vault.VaultMigration.startIfNeeded(this)
        promptDefaultDialerApp()
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { afterPermissions() }

    override fun onStart() {
        super.onStart()
        // The boot receiver can't start the bridge service on Android 15+, so opening the app is
        // what brings it back after a reboot. Starting from a visible activity is always allowed;
        // start() itself does nothing unless the bridge is switched on and linked.
        runCatching { com.nexlink.app.services.BridgePollingService.start(this) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        App.applyDarkMode(this)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backCallback)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.fragmentContainer.setPadding(0, sys.top, 0, 0)
            insets
        }

        if (intent.getBooleanExtra(com.nexlink.app.ui.SentCaptureDisclosure.EXTRA_SHOW, false))
            com.nexlink.app.ui.SentCaptureDisclosure.show(this)
        else if (savedInstanceState == null) promptDefaultSmsApp()

        binding.bottomNav.setOnItemSelectedListener { item ->
            val fragment = when (item.itemId) {
                R.id.nav_sms      -> smsFragment
                R.id.nav_inbox    -> inboxFragment
                R.id.nav_calls    -> callsFragment
                R.id.nav_contacts -> contactsFragment
                R.id.nav_settings -> settingsFragment
                else -> null
            }
            if (fragment != null) {
                // Record the tab we're leaving so Back can return to it. Skipped when the
                // selection is itself a Back-pop, so we never re-push what we just popped.
                if (!navigatingBack && item.itemId != currentNavId) {
                    navHistory.addLast(currentNavId)
                }
                currentNavId = item.itemId
                loadFragment(fragment)
                true
            } else false
        }

        handleSocialNotifTap(intent)
        refreshInboxTab()
        val startNav = intent.getIntExtra("navigate_to", R.id.nav_sms)
            .let { if (it == R.id.nav_inbox && !inboxOn()) R.id.nav_sms else it }
        // Load the initial fragment directly so there is never a double-load or Z-order race.
        loadFragment(when (startNav) {
            R.id.nav_inbox    -> inboxFragment
            R.id.nav_calls    -> callsFragment
            R.id.nav_contacts -> contactsFragment
            R.id.nav_settings -> settingsFragment
            else              -> smsFragment
        })
        currentNavId = startNav
        binding.bottomNav.selectedItemId = startNav
    }

    private fun inboxOn() = NotificationPrefs.isInboxEnabled(this)

    /** Shows the Inbox tab only while the Social Inbox is switched on in Settings. */
    fun refreshInboxTab() {
        val on = inboxOn()
        binding.bottomNav.menu.findItem(R.id.nav_inbox)?.isVisible = on
        if (!on) navHistory.removeAll { it == R.id.nav_inbox }
    }

    /**
     * Back: clear a search first, then step back one visited tab, and only then leave the app.
     *
     * A callback rather than onBackPressed(): from Android 16 the system no longer calls
     * onBackPressed() for apps targeting API 36, so every back swipe closed NexLink.
     */
    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val page = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
            if ((page as? SearchablePage)?.clearSearch() == true) return
            if (navHistory.isNotEmpty()) {
                val prev = navHistory.removeLast()
                navigatingBack = true
                binding.bottomNav.selectedItemId = prev
                navigatingBack = false
                return
            }
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
            isEnabled = true
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSocialNotifTap(intent)
        if (intent.getBooleanExtra(com.nexlink.app.ui.SentCaptureDisclosure.EXTRA_SHOW, false))
            com.nexlink.app.ui.SentCaptureDisclosure.show(this)
        val navTo = intent.getIntExtra("navigate_to", -1)
        if (navTo != -1 && !(navTo == R.id.nav_inbox && !inboxOn())) binding.bottomNav.selectedItemId = navTo
    }

    private fun handleSocialNotifTap(intent: Intent) {
        val platform = intent.getStringExtra("social_platform") ?: return
        val sender   = intent.getStringExtra("social_sender")   ?: ""
        val key      = intent.getStringExtra("social_key")      ?: ""
        NotificationStore.markRead(platform, sender)
        NexLinkNotificationListener.popContentIntent(key)
    }

    private fun loadFragment(f: Fragment) {
        // A fragment's file pickers (registerForActivityResult) are registered once, when the
        // object is constructed, and unregistered when replace() destroys it. Re-adding the SAME
        // object later left them unregistered, and the next "Make a locked backup" (or the old
        // XML export) crashed. Settings keeps no state worth reusing, so give it a fresh object.
        val target = if (f is SettingsFragment) SettingsFragment() else f
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, target)
            .commit()
    }

    private fun requestMissingPermissions() {
        val wanted = mutableListOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
        if (isDefaultSmsApp()) wanted += listOf(
            Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS)
        if (isDefaultDialer()) wanted += Manifest.permission.READ_CALL_LOG
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionsLauncher.launch(missing.toTypedArray())
        else afterPermissions()
    }

    /** Last steps of first launch: the sent-capture disclosure (once), then notification access. */
    private fun afterPermissions() {
        if (!inboxOn()) return   // both remaining steps are for the Social Inbox only
        if (com.nexlink.app.ui.SentCaptureDisclosure.takeLaunchOffer(this))
            com.nexlink.app.ui.SentCaptureDisclosure.show(this) { promptNotificationAccess() }
        else promptNotificationAccess()
    }

    private fun promptNotificationAccess() {
        if (!inboxOn()) return   // only the Social Inbox needs it, and that starts switched off
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        val comp = ComponentName(this, NexLinkNotificationListener::class.java).flattenToString()
        if (comp in enabled) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Allow Notification Access")
            .setMessage(
                "NexLink needs Notification Access to show messages from WhatsApp, " +
                "Signal, Telegram and Messenger in your Inbox.\n\n" +
                "Tap Grant, then enable NexLink in the list."
            )
            .setPositiveButton("Grant") { _, _ ->
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            .setNegativeButton("Not Now", null)
            .show()
    }

    private fun promptDefaultSmsApp() {
        val prefs = getSharedPreferences("nexlink_prefs", MODE_PRIVATE)
        if (isDefaultSmsApp() || prefs.getBoolean("sms_prompt_shown", false)) {
            promptDefaultDialerApp(); return
        }
        prefs.edit().putBoolean("sms_prompt_shown", true).apply()
        requestDefaultSmsRole()
    }

    /**
     * NexLink no longer asks to become the default phone app on its own — it's a messaging app
     * first, and a second "set as default" prompt straight after the texting one was unwanted.
     * Someone who wants it can still choose NexLink in Android's default-apps settings.
     */
    private fun promptDefaultDialerApp() = requestMissingPermissions()

    private fun isDefaultSmsApp() = com.nexlink.app.db.SmsHelper.isDefaultSmsApp(this)

    fun isDefaultDialer() =
        getSystemService(TelecomManager::class.java)?.defaultDialerPackage == packageName

    fun requestDefaultSmsRole() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val rm = getSystemService(android.app.role.RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_SMS) &&
                !rm.isRoleHeld(android.app.role.RoleManager.ROLE_SMS)) {
                smsRoleLauncher.launch(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_SMS))
                return
            }
        }
        try {
            smsRoleLauncher.launch(
                Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                    .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
            )
        } catch (_: Exception) {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.fromParts("package", packageName, null)
                }
            )
        }
    }
}
