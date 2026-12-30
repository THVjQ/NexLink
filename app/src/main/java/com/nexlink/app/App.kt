package com.nexlink.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.appcompat.app.AppCompatDelegate
import com.nexlink.app.db.NotificationStore

class App : Application() {
    /**
     * Does the slow first-time work in the background while the first screen is still drawing:
     * unwraps the store key (a Keystore round-trip), opens the encrypted settings, reads every
     * contact name in one query, decrypts the chat list and pre-decrypts the three newest chats.
     * By the time the user taps a chat it is usually already in memory.
     */
    private fun warmUp() = Thread {
        val ctx = applicationContext
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            com.nexlink.app.db.NotificationPrefs.isEncryptionEnabled(ctx)   // opens encrypted prefs
            com.nexlink.app.db.SmsHelper.preloadContacts(ctx)
            if (com.nexlink.app.vault.Vault.isActive(ctx)) {
                com.nexlink.app.vault.VaultKey.key(ctx)
                val convs = com.nexlink.app.vault.Vault.conversations(ctx)
                convs.take(3).forEach { com.nexlink.app.vault.Vault.messages(ctx, it.threadId) }
            }
        }
    }.apply { name = "NexLink-warmup"; isDaemon = true }.start()

    companion object {
        /**
         * The user's light/dark choice. Every screen that can be opened from outside calls this
         * before super.onCreate(): a share or a notification tap can start NexLink without ever
         * creating MainActivity. Not done at process start, since it opens the encrypted settings.
         */
        fun applyDarkMode(ctx: android.content.Context) =
            AppCompatDelegate.setDefaultNightMode(when (com.nexlink.app.db.NotificationPrefs.getDarkMode(ctx.applicationContext)) {
                1    -> AppCompatDelegate.MODE_NIGHT_NO
                2    -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            })

        const val CH_SMS          = "nexlink_sms"
        const val CH_SMS_PRIORITY = "nexlink_sms_priority"
        const val CH_SOCIAL       = "nexlink_social"
        const val CH_BRIDGE       = "nexlink_bridge"
    }

    override fun onCreate() {
        super.onCreate()
        com.nexlink.app.ui.AppLock.install(this)
        // Moves existing messages into the private store the first time (no-op afterwards apart
        // from 7-day recycle-bin purging and the one-time key replacement).
        com.nexlink.app.vault.VaultMigration.startIfNeeded(this)
        warmUp()
        NotificationStore.load(applicationContext)
        com.nexlink.app.db.DebugLog.log(applicationContext,
            com.nexlink.app.db.DebugLog.CAT_SYSTEM, "app",
            "App process started · default SMS=${com.nexlink.app.db.SmsHelper.isDefaultSmsApp(applicationContext)}")
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SMS, "SMS Messages", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "Incoming SMS notifications" }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_SMS_PRIORITY, "Priority SMS", NotificationManager.IMPORTANCE_HIGH)
                .apply {
                    description = "SMS from priority contacts — bypasses Do Not Disturb"
                    setBypassDnd(true)
                }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_SOCIAL, "Social Messages", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "Social app notifications" }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_BRIDGE, "Computer Bridge", NotificationManager.IMPORTANCE_MIN)
                .apply { description = "Persistent notification while the optional Computer Bridge is active" }
        )
    }
}
