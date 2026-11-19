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
 *
 * 2.6.3 was rejected a third time: the reviewer "could not locate" the disclosure. So it is also
 * shown once in the first-launch chain, and Agree is recorded as consent: without it the service
 * reads nothing, and if it is switched on from Android Settings directly it sends the user here
 * and turns itself off (NexLinkAccessibilityService.onServiceConnected).
 */
object SentCaptureDisclosure {

    private const val PREFS = "nexlink_prefs"
    private const val KEY_CARD_DISMISSED = "sent_capture_card_dismissed"
    private const val KEY_CONSENT = "sent_capture_consented"
    private const val KEY_SHOWN_AT_LAUNCH = "sent_capture_disclosure_shown_at_launch"

    /** MainActivity extra: open straight onto the disclosure (sent by the service). */
    const val EXTRA_SHOW = "show_sent_capture_disclosure"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasConsent(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_CONSENT, false)

    /** First launch shows the disclosure once, unless the feature is already on and agreed to. */
    fun takeLaunchOffer(ctx: Context): Boolean {
        if (prefs(ctx).getBoolean(KEY_SHOWN_AT_LAUNCH, false) || (isEnabled(ctx) && hasConsent(ctx))) return false
        prefs(ctx).edit().putBoolean(KEY_SHOWN_AT_LAUNCH, true).apply()
        return true
    }

    fun isEnabled(ctx: Context): Boolean {
        val enabled = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val comp = ComponentName(ctx, NexLinkAccessibilityService::class.java).flattenToString()
        return comp in enabled
    }

    /** Whether the Inbox should offer the feature: off, and the user has not said "Not now". */
    fun shouldOfferInInbox(ctx: Context): Boolean =
        !(isEnabled(ctx) && hasConsent(ctx)) && !prefs(ctx).getBoolean(KEY_CARD_DISMISSED, false)

    fun dismissInboxOffer(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_CARD_DISMISSED, true).apply()
    }

    /** [onDone] runs when the dialog closes, whichever button (or Back) closed it. */
    fun show(ctx: Context, onDone: (() -> Unit)? = null) {
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Show the messages you send?")
            .setMessage(
                "NexLink uses Android's Accessibility Service API to collect the text of the " +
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
                prefs(ctx).edit().putBoolean(KEY_CONSENT, true).apply()
                ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("No thanks", null)
            .setOnDismissListener { onDone?.invoke() }
            .show()
    }
}
