package io.nekohasekai.sagernet.ktx

import android.net.Uri
import android.provider.OpenableColumns
import okio.buffer
import okio.source
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset

/** "t" truncates a file picked to be overwritten; not every provider takes it. */
fun Uri.openForWrite(): OutputStream {
    val truncating = try {
        app.contentResolver.openOutputStream(this, "wt")
    } catch (_: Exception) {
        null
    }
    return truncating ?: app.contentResolver.openOutputStream(this) ?: throw FileNotFoundException(toString())
}

/** The name the provider shows for a picked file. */
fun Uri.displayName(): String? = runCatching {
    app.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()

/** Everything, or null past [max] bytes; bounded, since a pipe reports no size and may never end. */
fun InputStream.readCapped(max: Long): ByteArray? {
    val source = source().buffer()
    return if (source.request(max + 1)) null else source.readByteArray()
}

/** The encoding a byte order mark names, and the mark's length. */
fun byteOrderMark(bytes: ByteArray): Pair<Charset, Int>? {
    fun startsWith(vararg prefix: Int) = bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }
    return when {
        startsWith(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8 to 3
        startsWith(0xFF, 0xFE, 0x00, 0x00) -> Charset.forName("UTF-32LE") to 4
        startsWith(0x00, 0x00, 0xFE, 0xFF) -> Charset.forName("UTF-32BE") to 4
        startsWith(0xFF, 0xFE) -> Charsets.UTF_16LE to 2
        startsWith(0xFE, 0xFF) -> Charsets.UTF_16BE to 2
        else -> null
    }
}

/** The text in the encoding its byte order mark names, UTF-8 without one. */
fun decodeText(bytes: ByteArray): String {
    val (charset, mark) = byteOrderMark(bytes) ?: (Charsets.UTF_8 to 0)
    return String(bytes, mark, bytes.size - mark, charset)
}
