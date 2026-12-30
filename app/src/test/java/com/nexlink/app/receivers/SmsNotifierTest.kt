package com.nexlink.app.receivers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.nexlink.app.App
import com.nexlink.app.ui.contacts.ContactLoader
import com.nexlink.app.vault.SecurePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One notification per chat, however the sender's number is written. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SmsNotifierTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)

    /** Robolectric has no Android Keystore, so hand SecurePrefs ordinary settings files. */
    @Suppress("UNCHECKED_CAST")
    private fun plainSettings() {
        val cache = SecurePrefs::class.java.getDeclaredField("cache").apply { isAccessible = true }
            .get(SecurePrefs) as MutableMap<String, SharedPreferences>
        for (n in listOf("nexlink_notif_prefs", "nx_group_names", "nx_privacy", "nx_icon_prefs"))
            cache[n] = ctx.getSharedPreferences("test_$n", Context.MODE_PRIVATE)
    }

    @Before fun setUp() {
        plainSettings()
        for (id in listOf(App.CH_SMS, App.CH_SMS_PRIORITY))
            nm.createNotificationChannel(NotificationChannel(id, id, NotificationManager.IMPORTANCE_HIGH))
    }

    @Test fun photoAndTextFromOnePersonShareOneNotification() {
        SmsNotifier.notify(ctx, "+61412345678", "📷 Photo", 7L, listOf("+61412345678"))
        SmsNotifier.notify(ctx, "0412345678", "look at this", 7L)
        assertEquals(1, nm.activeNotifications.size)
        assertEquals(2, nm.activeNotifications[0].notification.number)
        // Opening the chat under either spelling removes it.
        SmsNotifier.clearPending(ctx, SmsNotifier.keyFor("0412 345 678", 7L, false))
        assertEquals(0, nm.activeNotifications.size)
    }

    @Test fun differentPeopleStaySeparate() {
        SmsNotifier.notify(ctx, "+61412345678", "hi", 7L)
        SmsNotifier.notify(ctx, "+61498765432", "hi", 8L)
        assertEquals(2, nm.activeNotifications.size)
        assertNotEquals(SmsNotifier.keyFor("AusPost", 0, false), SmsNotifier.keyFor("MyGov", 0, false))
    }

    @Test fun typedNumbersAreRecognised() {
        assertTrue(ContactLoader.looksLikeNumber("0412 345 678"))
        assertFalse(ContactLoader.looksLikeNumber("mum"))
        assertTrue(ContactLoader.numberMatches("+61412345678", "0412 345"))
        assertTrue(ContactLoader.numberMatches("0412345678", "+61 412"))
        assertFalse(ContactLoader.numberMatches("0412345678", "0499"))
    }
}
