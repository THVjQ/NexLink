package com.nexlink.app.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import com.nexlink.app.db.PrivacyPrefs

/**
 * Copies message content to the clipboard and, if "Clear copied messages" is on, wipes it again
 * after [CLEAR_AFTER_MS] — but only if the clipboard still holds what NexLink put there.
 *
 * Android 10+ won't let a backgrounded app read the clipboard, so "is it still ours?" can't
 * always be answered by looking. Instead a change listener notes when anything else is copied;
 * if it fired, the clipboard is left alone so we never wipe something copied in another app.
 */
object ClipboardGuard {

    private const val CLEAR_AFTER_MS = 60_000L
    private const val LABEL = "NexLink message"

    private val handler = Handler(Looper.getMainLooper())
    private var pendingClear: Runnable? = null
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var replacedByOther = false
    private var settingOurOwn = false

    fun copyText(ctx: Context, text: CharSequence) =
        copy(ctx, ClipData.newPlainText(LABEL, text))

    fun copy(ctx: Context, clip: ClipData) {
        val app = ctx.applicationContext
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        // Android 13+: mark it sensitive so the system clipboard preview doesn't show the text.
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        settingOurOwn = true
        cm.setPrimaryClip(clip)
        settingOurOwn = false
        if (!PrivacyPrefs.isClearClipboard(app)) return

        replacedByOther = false
        if (listener == null) {
            listener = ClipboardManager.OnPrimaryClipChangedListener {
                if (!settingOurOwn) replacedByOther = true
            }.also { cm.addPrimaryClipChangedListener(it) }
        }
        pendingClear?.let { handler.removeCallbacks(it) }
        pendingClear = Runnable {
            pendingClear = null
            listener?.let { cm.removePrimaryClipChangedListener(it) }
            listener = null
            if (replacedByOther) return@Runnable
            // If we can see the clipboard, double-check it is still our clip.
            val desc = runCatching { cm.primaryClipDescription }.getOrNull()
            if (desc != null && desc.label != clip.description.label) return@Runnable
            runCatching {
                if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip()
                else cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }.also { handler.postDelayed(it, CLEAR_AFTER_MS) }
    }
}
