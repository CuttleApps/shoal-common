package io.github.shoalapps.common.player.cast

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException

/** A file on the phone, or one another app hands out (`file://` or `content://`). */
class PhoneFile(context: Context, private val uri: Uri) : CastFile {
    private val app = context.applicationContext

    override fun open(from: Long, to: Long?): CastBytes {
        val file = app.contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()
        val size = file.statSize.takeIf { it >= 0 }
        val stream = ParcelFileDescriptor.AutoCloseInputStream(file)
        try { if (from > 0) stream.channel.position(from) } catch (e: Exception) { stream.close(); throw e }
        val length = size?.let { (minOf(to ?: Long.MAX_VALUE, it - 1) - from + 1).coerceAtLeast(0) }
        return CastBytes(stream, size, length)
    }
}
