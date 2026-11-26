package com.nexlink.app.vault

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File

/**
 * Encrypted drop-in for getSharedPreferences().
 *
 * NexLink's small stores — pins, categories, group names, read times, blocked numbers, broadcast
 * lists, the encryption keys — are keyed by phone number or chat, so a plain preferences file is
 * itself a list of who you talk to. These now live in EncryptedSharedPreferences: both the names
 * and the values are encrypted with a Keystore-held key.
 *
 * The first open of each store copies the old plain file across and deletes it.
 */
object SecurePrefs {

    private val cache = HashMap<String, SharedPreferences>()

    fun get(ctx: Context, name: String): SharedPreferences {
        synchronized(cache) {
            cache[name]?.let { return it }
            val app = ctx.applicationContext
            val prefs = try { open(app, name) } catch (e: Exception) {
                // A corrupt encrypted file (e.g. Keystore reset by a factory restore) would otherwise
                // crash every screen that reads a setting. Start the store fresh instead.
                android.util.Log.e("NexLink_Secure", "Encrypted prefs $name unreadable, resetting: ${e.message}")
                File(app.applicationInfo.dataDir, "shared_prefs/${name}_enc.xml").delete()
                open(app, name)
            }
            migrate(app, name, prefs)
            cache[name] = prefs
            return prefs
        }
    }

    private fun open(ctx: Context, name: String): SharedPreferences {
        val master = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            ctx, "${name}_enc", master,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun migrate(ctx: Context, name: String, into: SharedPreferences) {
        val file = File(ctx.applicationInfo.dataDir, "shared_prefs/$name.xml")
        if (!file.exists()) return
        val old = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        val e = into.edit()
        for ((k, v) in old.all) {
            when (v) {
                is String  -> e.putString(k, v)
                is Int     -> e.putInt(k, v)
                is Long    -> e.putLong(k, v)
                is Float   -> e.putFloat(k, v)
                is Boolean -> e.putBoolean(k, v)
                is Set<*>  -> e.putStringSet(k, v as Set<String>)
            }
        }
        if (e.commit()) {
            old.edit().clear().commit()
            if (android.os.Build.VERSION.SDK_INT >= 24) ctx.deleteSharedPreferences(name) else file.delete()
        }
    }
}
