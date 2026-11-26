package com.nexlink.app.db

import android.content.Context

/**
 * Settings for the on-device privacy features: app lock, lock-screen notification detail,
 * watch alerts, screenshot blocking, incognito keyboard and clipboard clearing.
 */
object PrivacyPrefs {
    private const val PREFS = "nx_privacy"

    private const val KEY_LOCK_ENABLED   = "app_lock_enabled"
    private const val KEY_LOCK_TIMEOUT   = "app_lock_timeout_s"
    private const val KEY_BLOCK_SHOTS    = "block_screenshots"
    private const val KEY_LOCKSCREEN     = "lockscreen_level"
    private const val KEY_WATCH_ALERTS   = "watch_alerts"
    private const val KEY_INCOGNITO_KB   = "incognito_keyboard"
    private const val KEY_CLEAR_CLIP     = "clear_clipboard"

    // Lock-screen notification levels, most to least revealing.
    const val LS_EVERYTHING = 0
    const val LS_SENDER     = 1
    const val LS_GENERIC    = 2
    const val LS_COUNT      = 3
    const val LS_NOTHING    = 4

    val LOCKSCREEN_LABELS = listOf(
        "Show everything",
        "Sender only",
        "\"New message\" only",
        "Number of messages only",
        "Nothing"
    )

    /** Lock timeouts offered in Settings, in seconds. 0 = as soon as you leave the app. */
    val TIMEOUTS = listOf(0, 30, 60, 300, 900)

    fun timeoutLabel(s: Int): String = when (s) {
        0    -> "Immediately"
        30   -> "After 30 seconds"
        60   -> "After 1 minute"
        300  -> "After 5 minutes"
        900  -> "After 15 minutes"
        else -> "After $s seconds"
    }

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isAppLockEnabled(ctx: Context) = p(ctx).getBoolean(KEY_LOCK_ENABLED, false)
    fun setAppLockEnabled(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean(KEY_LOCK_ENABLED, on).apply()

    fun lockTimeoutSeconds(ctx: Context) = p(ctx).getInt(KEY_LOCK_TIMEOUT, 60)
    fun setLockTimeoutSeconds(ctx: Context, s: Int) = p(ctx).edit().putInt(KEY_LOCK_TIMEOUT, s).apply()

    fun isBlockScreenshots(ctx: Context) = p(ctx).getBoolean(KEY_BLOCK_SHOTS, false)
    fun setBlockScreenshots(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean(KEY_BLOCK_SHOTS, on).apply()

    fun lockScreenLevel(ctx: Context) = p(ctx).getInt(KEY_LOCKSCREEN, LS_SENDER)
    fun setLockScreenLevel(ctx: Context, level: Int) = p(ctx).edit().putInt(KEY_LOCKSCREEN, level).apply()

    fun isWatchAlerts(ctx: Context) = p(ctx).getBoolean(KEY_WATCH_ALERTS, true)
    fun setWatchAlerts(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean(KEY_WATCH_ALERTS, on).apply()

    fun isIncognitoKeyboard(ctx: Context) = p(ctx).getBoolean(KEY_INCOGNITO_KB, true)
    fun setIncognitoKeyboard(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean(KEY_INCOGNITO_KB, on).apply()

    fun isClearClipboard(ctx: Context) = p(ctx).getBoolean(KEY_CLEAR_CLIP, true)
    fun setClearClipboard(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean(KEY_CLEAR_CLIP, on).apply()
}
