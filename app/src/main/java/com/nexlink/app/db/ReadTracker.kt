package com.nexlink.app.db

import android.content.Context

object ReadTracker {
    private const val PREFS = "nexlink_read"

    fun markRead(ctx: Context, address: String) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putLong(key(address), System.currentTimeMillis()).apply()
    }

    fun isLocallyRead(ctx: Context, address: String, lastMessageTimestamp: Long): Boolean {
        val readAt = com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getLong(key(address), 0L)
        return readAt >= lastMessageTimestamp
    }

    fun invalidate(ctx: Context, address: String) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().remove(key(address)).apply()
    }

    private fun key(address: String) = "read_$address"
}
