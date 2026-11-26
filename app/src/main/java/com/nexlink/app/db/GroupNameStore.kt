package com.nexlink.app.db

import android.content.Context

object GroupNameStore {
    private const val PREFS = "nx_group_names"

    private fun key(participants: List<String>) =
        participants.map { it.replace("\\s".toRegex(), "") }.sorted().joinToString(",")

    fun setName(ctx: Context, participants: List<String>, name: String) {
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .edit().putString(key(participants), name).apply()
    }

    fun getName(ctx: Context, participants: List<String>): String? =
        com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
            .getString(key(participants), null)
}
