package com.nexlink.app.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nexlink.app.services.NexLinkAccessibilityService

/**
 * The one prominent disclosure for sent-message capture (NexLinkAccessibilityService).
 *
 * Play rejected 2.6.2 twice for "Accessibility API policy: Missing prominent disclosure" while
 * the only disclosure lived behind Settings → Enable Sent Message Capture. The policy wants it in
 * the normal flow of the app, not only in a menu, saying what is read, how it is used and whether
 * it is shared, and ending in an explicit consent before the user is sent to Accessibility
 * settings. The Inbox card and the Settings button both show exactly this dialog, so the two can
 * never drift apart. Kept short enough to read without scrolling.
 */
object SentCaptureDisclosure {

    private const val PREFS = "nexlink_prefs"
    private const val KEY_CARD_DISMISSED = "sent_capture_card_dismissed"

    fun isEnabled(ctx: Context): Boolean {
        val enabled = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val comp = ComponentName(ctx, NexLinkAccessibilityService::class.java).flattenToString()
        return comp in enabled
    }

    /** Whether the Inbox should offer the feature: off, and the user has not said "Not now". */
    fun shouldOfferInInbox(ctx: Context): Boolean =
        !isEnabled(ctx) &&
            !ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CARD_DISMISSED, false)

    fun dismissInboxOffer(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CARD_DISMISSED, true).apply()
    }

    fun show(ctx: Context) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Show the messages you send?")
            .setMessage(
                "NexLink uses Android's Accessibility Service API to read the text of the " +
                "messages you send, and the chat name, in Signal, WhatsApp, Telegram, " +
                "Messenger, Instagram, Discord and Steam, only while one of those apps is open " +
                "on your screen.\n\n" +
                "It is used only to show your own replies in the NexLink inbox. It is stored " +
                "on your phone, is never shared, and never leaves your device. Nothing is read " +
                "from any other app.\n\n" +
                "NexLink is not an accessibility tool. This is optional, and you can turn it " +
                "off at any time in Accessibility settings.\n\n" +
                "Tap Agree to open Accessibility settings and switch on NexLink."
            )
            .setPositiveButton("Agree") { _, _ ->
                ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("No thanks", null)
            .show()
    }
}
