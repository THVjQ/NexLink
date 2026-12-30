package com.nexlink.app.ui.contacts

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone

object ContactLoader {

    /** Everyone with a phone number, one entry per person. Empty without contacts access. */
    fun load(ctx: Context): List<Contact> {
        val grouped = linkedMapOf<String, Pair<String, MutableList<String>>>()
        try {
            ctx.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.LOOKUP_KEY),
                null, null, "${Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val num  = c.getString(1)?.replace("\\s".toRegex(), "") ?: continue
                    val key  = c.getString(2)?.takeIf { it.isNotBlank() } ?: num
                    val entry = grouped.getOrPut(key) { Pair(name, mutableListOf()) }
                    if (num !in entry.second) entry.second.add(num)
                }
            }
        } catch (_: Exception) {}
        return grouped.entries.map { (key, p) -> Contact(p.first, p.second.first(), p.second, key) }
    }

    /** True once [q] could be a phone number someone is typing in. */
    fun looksLikeNumber(q: String): Boolean =
        q.count { it.isDigit() } >= 4 && q.matches(Regex("[+\\d\\s()\\-.]+"))

    /** Matches a typed number however either side is written: "0412 345" finds +61412345678. */
    fun numberMatches(number: String, q: String): Boolean {
        if (q.any { it.isLetter() }) return false
        val typed = q.filter { it.isDigit() }.removePrefix("61").trimStart('0')
        return typed.length >= 2 && number.filter { it.isDigit() }.contains(typed)
    }
}
