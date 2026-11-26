package com.nexlink.app.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.nexlink.app.App
import com.nexlink.app.db.PrivacyPrefs
import com.nexlink.app.receivers.SmsNotifier

/**
 * Applies the "Lock-screen notifications" setting to a message notification.
 *
 * Why separate channels: a notification marked VISIBILITY_PRIVATE is only redacted on the lock
 * screen if the user's *system* setting already hides sensitive content. If the phone is set to
 * "show all notification content", Android ignores the app's public version. A channel whose
 * lockscreenVisibility is PRIVATE forces redaction regardless — but an app can only set that
 * when it creates a channel. So each message channel gets a "private" twin, created once with
 * the same sound/vibration settings as the original, and redacted levels post to the twin.
 *
 * "Nothing" uses VISIBILITY_SECRET, which Android always hides on a secure lock screen.
 */
object PrivateNotifications {

    private const val SUFFIX = "_private"

    /** Returns the channel to post on for the current setting. */
    fun channelFor(ctx: Context, baseChannel: String): String {
        val level = PrivacyPrefs.lockScreenLevel(ctx)
        if (level == PrivacyPrefs.LS_EVERYTHING || level == PrivacyPrefs.LS_NOTHING) return baseChannel
        val id = baseChannel + SUFFIX
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(id) == null) {
            val base = nm.getNotificationChannel(baseChannel)
            val ch = NotificationChannel(id, (base?.name ?: "Messages").toString() + " (private)",
                base?.importance ?: NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Same as \"${base?.name ?: "Messages"}\", with details hidden on the lock screen"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                if (base != null) {
                    setSound(base.sound, base.audioAttributes)
                    enableVibration(base.shouldVibrate())
                    base.vibrationPattern?.let { vibrationPattern = it }
                    enableLights(base.shouldShowLights())
                    lightColor = base.lightColor
                    setBypassDnd(base.canBypassDnd())
                    setShowBadge(base.canShowBadge())
                }
            }
            nm.createNotificationChannel(ch)
        }
        return id
    }

    /**
     * Sets visibility, the lock-screen version and watch bridging on [builder].
     * [sender] is the display name, [fromSender] how many unread are from them,
     * [total] how many unread across all chats.
     */
    fun apply(
        ctx: Context,
        builder: NotificationCompat.Builder,
        channelId: String,
        sender: String,
        fromSender: Int,
        total: Int
    ) {
        fun plural(n: Int) = if (n == 1) "New message" else "$n new messages"
        when (PrivacyPrefs.lockScreenLevel(ctx)) {
            PrivacyPrefs.LS_EVERYTHING -> builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            PrivacyPrefs.LS_NOTHING    -> builder.setVisibility(NotificationCompat.VISIBILITY_SECRET)
            else -> {
                val (title, text) = when (PrivacyPrefs.lockScreenLevel(ctx)) {
                    PrivacyPrefs.LS_SENDER -> sender to plural(fromSender)
                    PrivacyPrefs.LS_COUNT  -> "NexLink" to plural(total)
                    else                   -> "NexLink" to "New message"
                }
                builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(
                        NotificationCompat.Builder(ctx, channelId)
                            .setSmallIcon(SmsNotifier.notifIconRes(ctx))
                            .setContentTitle(title)
                            .setContentText(text)
                            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                            .build()
                    )
            }
        }
        // A watch receives the full notification — Android can't show it differently there.
        // If watch alerts are off, keep it on the phone only.
        if (!PrivacyPrefs.isWatchAlerts(ctx)) builder.setLocalOnly(true)
    }

    /** Channel id used for SMS, kept here so callers don't each re-derive it. */
    fun smsChannel(ctx: Context, priority: Boolean) =
        channelFor(ctx, if (priority) App.CH_SMS_PRIORITY else App.CH_SMS)
}
