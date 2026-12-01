package com.nexlink.app.receivers

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.nexlink.app.db.BridgePrefs
import com.nexlink.app.services.BridgePollAlarm
import com.nexlink.app.services.BridgeWatchdogWorker

/**
 * Brings the bridge back after a reboot (§7d) — only when the feature is enabled, linked, and the
 * POST_NOTIFICATIONS permission is granted. Does nothing on a fresh install where the bridge is off.
 *
 * It deliberately does NOT start [BridgePollingService]. Android 15 forbids BOOT_COMPLETED receivers
 * from starting a `dataSync` foreground service (the service falls back to that type), and Play
 * flags it as a crash. Instead the Doze alarm and the WorkManager watchdog keep messages moving —
 * both run [BridgePollingService.pollOnce] without the service — and the service itself comes back
 * the next time NexLink is opened ([com.nexlink.app.MainActivity.onStart]).
 */
class BridgeBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON") return

        if (!BridgePrefs.isEnabled(ctx) || !BridgePrefs.isLinked(ctx)) return

        val notifOk = android.os.Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        if (!notifOk) return

        BridgeWatchdogWorker.schedule(ctx)
        BridgePollAlarm.arm(ctx)
    }
}
