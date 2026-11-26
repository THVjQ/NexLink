package com.nexlink.app.receivers

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony

class SmsDeliveredReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val msgId = intent.getLongExtra("message_id", -1L)
        if (msgId <= 0) return
        if (intent.getBooleanExtra("vault", false)) {
            val v = com.nexlink.app.vault.Vault
            v.setStatus(ctx, msgId, status = if (resultCode == Activity.RESULT_OK) v.STATUS_COMPLETE else v.STATUS_FAILED)
            return
        }
        val status = if (resultCode == Activity.RESULT_OK) Telephony.Sms.STATUS_COMPLETE
                     else Telephony.Sms.STATUS_FAILED
        val values = ContentValues().apply { put(Telephony.Sms.STATUS, status) }
        try {
            ctx.contentResolver.update(
                ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, msgId),
                values, null, null
            )
        } catch (_: Exception) {}
    }
}
