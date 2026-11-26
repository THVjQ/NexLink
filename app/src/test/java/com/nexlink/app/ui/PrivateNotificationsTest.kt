package com.nexlink.app.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.nexlink.app.App
import com.nexlink.app.db.PrivacyPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What each "Lock-screen notifications" level actually hands to Android. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PrivateNotificationsTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)

    @Before fun setUp() {
        nm.createNotificationChannel(NotificationChannel(App.CH_SMS, "SMS Messages", NotificationManager.IMPORTANCE_HIGH))
        PrivacyPrefs.setWatchAlerts(ctx, true)
    }

    private fun build(level: Int): Pair<Notification, String> {
        PrivacyPrefs.setLockScreenLevel(ctx, level)
        val channel = PrivateNotifications.channelFor(ctx, App.CH_SMS)
        val b = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle("Mum").setContentText("The door code is 4821")
        PrivateNotifications.apply(ctx, b, channel, "Mum", 2, 5)
        return b.build() to channel
    }

    private fun publicText(n: Notification) =
        n.publicVersion?.extras?.let { "${it.getCharSequence(Notification.EXTRA_TITLE)}|${it.getCharSequence(Notification.EXTRA_TEXT)}" }

    @Test fun everythingShowsTheMessage() {
        val (n, ch) = build(PrivacyPrefs.LS_EVERYTHING)
        assertEquals(Notification.VISIBILITY_PUBLIC, n.visibility)
        assertEquals(App.CH_SMS, ch)
    }

    @Test fun senderOnlyHidesTheText() {
        val (n, ch) = build(PrivacyPrefs.LS_SENDER)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("Mum|2 new messages", publicText(n))
        // Forced redaction comes from the channel, regardless of the phone's own setting.
        assertEquals(Notification.VISIBILITY_PRIVATE, nm.getNotificationChannel(ch).lockscreenVisibility)
        assertFalse(publicText(n)!!.contains("4821"))
    }

    @Test fun genericHidesTheSenderToo() {
        val (n, _) = build(PrivacyPrefs.LS_GENERIC)
        assertEquals("NexLink|New message", publicText(n))
    }

    @Test fun countShowsOnlyTheTotal() {
        val (n, _) = build(PrivacyPrefs.LS_COUNT)
        assertEquals("NexLink|5 new messages", publicText(n))
    }

    @Test fun nothingIsSecret() {
        val (n, _) = build(PrivacyPrefs.LS_NOTHING)
        assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
        assertNull(n.publicVersion)
    }

    @Test fun privateChannelCopiesTheOriginalImportance() {
        val (_, ch) = build(PrivacyPrefs.LS_SENDER)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(ch).importance)
        assertTrue(ch.endsWith("_private"))
    }

    @Test fun watchAlertsOffKeepsItOnThePhone() {
        PrivacyPrefs.setWatchAlerts(ctx, false)
        val (n, _) = build(PrivacyPrefs.LS_SENDER)
        assertTrue(n.flags and Notification.FLAG_LOCAL_ONLY != 0)
    }
}
