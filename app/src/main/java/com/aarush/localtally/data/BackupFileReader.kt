package com.aarush.localtally.data

import java.io.ByteArrayOutputStream
import java.io.InputStream

class BackupTooLargeException(message: String) : Exception(message)

/** Reads a user-picked backup file with a hard size cap, always closing the stream. */
object BackupFileReader {
    /** Real backups are a few MB at most; anything far larger is not a LocalTally backup. */
    const val MAX_BACKUP_BYTES: Long = 32L * 1024 * 1024

    fun readCapped(input: InputStream, maxBytes: Long = MAX_BACKUP_BYTES): String = input.use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw BackupTooLargeException("Backup file is too large (over ${maxBytes / (1024 * 1024)} MB).")
            }
            out.write(buf, 0, n)
        }
        out.toString(Charsets.UTF_8.name())
    }
}
