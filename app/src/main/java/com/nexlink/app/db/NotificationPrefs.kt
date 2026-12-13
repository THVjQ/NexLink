package com.nexlink.app.db

import android.content.Context

object NotificationPrefs {
    private const val PREFS = "nexlink_notif_prefs"
    private const val KEY_SUPPRESS_SOURCE = "suppress_source_notifications"

    fun isMuted(ctx: Context, platform: String): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("mute_$platform", false)

    fun setMuted(ctx: Context, platform: String, muted: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("mute_$platform", muted).apply()
    }

    /** Social Inbox: the Inbox tab and capturing other apps' notifications. Off until turned on. */
    fun isInboxEnabled(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("inbox_enabled", false)

    fun setInboxEnabled(ctx: Context, enabled: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("inbox_enabled", enabled).apply()
    }

    fun isSuppressSourceEnabled(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean(KEY_SUPPRESS_SOURCE, true)

    fun setSuppressSource(ctx: Context, enabled: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean(KEY_SUPPRESS_SOURCE, enabled).apply()
    }

    // ── Per-platform enabled state ──
    fun isPlatformEnabled(ctx: Context, platform: String): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("platform_$platform",
                // "NexLink Social" is on by default: it is the companion app
                // (docs/social/16-nexlink-integration.md §16.2), and a user who
                // installs it has already opted in. This is the SECOND gate a
                // new package has to pass — PLATFORM_MAP is the first — and
                // together they are why §1.4.4's "no integration code at all"
                // was wrong.
                platform in setOf("Signal", "Telegram", "WhatsApp", "Messenger", "NexLink Social"))

    fun setPlatformEnabled(ctx: Context, platform: String, enabled: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("platform_$platform", enabled).apply()
    }

    // ── Suppress call notifications from social apps ──
    fun isSuppressCallNotifs(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("suppress_call_notifs", false)

    fun setSuppressCallNotifs(ctx: Context, v: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("suppress_call_notifs", v).apply()
    }

    // ── Pass-through media (voice messages) ──
    fun isPassThroughMedia(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("pass_through_media", true)

    fun setPassThroughMedia(ctx: Context, v: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("pass_through_media", v).apply()
    }

    // ── RCS Chats ──
    fun isRcsEnabled(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("rcs_enabled", false)

    fun setRcsEnabled(ctx: Context, v: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("rcs_enabled", v).apply()
    }

    // ── Encryption master toggle ──
    fun isEncryptionEnabled(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("encryption_enabled", false)

    fun hasSeenEncryptionPrompt(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("encryption_prompt_shown", false)

    fun markEncryptionPromptSeen(ctx: Context) =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("encryption_prompt_shown", true).apply()

    fun setEncryptionEnabled(ctx: Context, enabled: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("encryption_enabled", enabled).apply()
    }

    // ── Key exchange promo: include NexLink intro when sending encryption keys ──
    fun isKeyExchangePromoEnabled(ctx: Context): Boolean =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("key_exchange_promo", false)

    fun setKeyExchangePromoEnabled(ctx: Context, v: Boolean) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("key_exchange_promo", v).apply()
    }

    // ── Dark mode: 0=system, 1=light, 2=dark ──
    fun getDarkMode(ctx: Context): Int =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS).getInt("dark_mode", 0)

    fun setDarkMode(ctx: Context, mode: Int) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putInt("dark_mode", mode).apply()
    }

    // ── Priority contacts (bypass DND) ──
    // Keyed on last 9 digits so +61412345678 and 0412345678 resolve to the same flag.
    fun isPriorityContact(ctx: Context, address: String): Boolean {
        val key = address.replace("[^\\d]".toRegex(), "").takeLast(9).ifEmpty { address }
        return com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getBoolean("priority_$key", false)
    }

    fun setPriorityContact(ctx: Context, address: String, priority: Boolean) {
        val key = address.replace("[^\\d]".toRegex(), "").takeLast(9).ifEmpty { address }
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putBoolean("priority_$key", priority).apply()
    }
}
