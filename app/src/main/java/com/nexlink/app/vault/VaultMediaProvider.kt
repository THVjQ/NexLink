package com.nexlink.app.vault

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.security.SecureRandom

/**
 * Serves the private store's attachments.
 *
 * Attachments are kept encrypted on disk (filesDir/vault_media, random file names). This provider
 * decrypts one on demand and streams it through a pipe, so the plain bytes only ever exist in
 * memory while an image or voice note is being shown. Not exported: other apps can open a file
 * only when NexLink explicitly grants them that one URI (e.g. "Open with…").
 *
 * URI: content://<pkg>.vaultmedia/m/<file>/<mime-escaped>
 */
class VaultMediaProvider : ContentProvider() {

    companion object {
        private const val DIR = "vault_media"
        private val rng = SecureRandom()

        private fun dir(ctx: Context) = File(ctx.filesDir, DIR).apply { mkdirs() }

        fun uriFor(ctx: Context, file: String, mime: String): Uri = Uri.Builder()
            .scheme("content").authority("${ctx.packageName}.vaultmedia")
            .appendPath("m").appendPath(file).appendPath(mime).build()

        /** Encrypts [bytes] into a new attachment file and returns its name. */
        fun save(ctx: Context, bytes: ByteArray): String {
            val name = ByteArray(16).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            File(dir(ctx), name).writeBytes(VaultKey.seal(ctx, bytes, name.toByteArray()))
            return name
        }

        fun read(ctx: Context, file: String): ByteArray {
            require(file.matches(Regex("[0-9a-f]{32}"))) { "bad attachment name" }
            return VaultKey.open(ctx, File(dir(ctx), file).readBytes(), file.toByteArray())
        }

        fun deleteFile(ctx: Context, file: String) {
            if (file.matches(Regex("[0-9a-f]{32}"))) File(dir(ctx), file).delete()
        }

        fun deleteAll(ctx: Context) { dir(ctx).listFiles()?.forEach { it.delete() } }
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String? =
        uri.pathSegments.takeIf { it.size >= 3 && it[0] == "m" }?.let { it.drop(2).joinToString("/") }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read-only")
        val seg = uri.pathSegments
        if (seg.size < 2 || seg[0] != "m") throw FileNotFoundException(uri.toString())
        val ctx = context ?: throw FileNotFoundException("no context")
        val bytes = try { read(ctx, seg[1]) } catch (e: Exception) {
            throw FileNotFoundException("cannot open attachment: ${e.message}")
        }
        val (readEnd, writeEnd) = ParcelFileDescriptor.createReliablePipe()
        Thread {
            ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                runCatching { out.write(bytes) }
            }
        }.start()
        return readEnd
    }

    override fun query(uri: Uri, projection: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? {
        val seg = uri.pathSegments
        if (seg.size < 2 || seg[0] != "m") return null
        val ctx = context ?: return null
        val size = runCatching { read(ctx, seg[1]).size.toLong() }.getOrDefault(0L)
        val ext = getType(uri)?.substringAfter('/')?.substringBefore(';') ?: "bin"
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any>("attachment.$ext", size))
        }
    }

    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
