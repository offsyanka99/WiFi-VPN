package com.wifivpn.app.log

import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Keeps the recent half of a diagnostic log once it reaches [maxBytes].
 * Bytes up to the midpoint are dropped, then the rest of that partial line is
 * dropped so the kept file starts on a line boundary. [headerLine] is written
 * in front of what remains.
 */
internal object DiagnosticLogRotation {
    fun rotateIfNeeded(logFile: File, maxBytes: Long, headerLine: String) {
        if (!logFile.exists() || logFile.length() < maxBytes) return
        val temp = File(logFile.parentFile, "${logFile.name}.tmp")
        try {
            val skipTarget = logFile.length() / 2
            BufferedInputStream(FileInputStream(logFile), STREAM_BUF).use { input ->
                var skipped = 0L
                while (skipped < skipTarget) {
                    val n = input.skip(skipTarget - skipped)
                    if (n <= 0L) {
                        if (input.read() < 0) break
                        skipped++
                    } else {
                        skipped += n
                    }
                }
                while (true) {
                    val b = input.read()
                    if (b < 0 || b == '\n'.code) break
                }
                FileOutputStream(temp).buffered(STREAM_BUF).use { out ->
                    out.write(headerLine.toByteArray(Charsets.UTF_8))
                    input.copyTo(out, STREAM_BUF)
                }
            }
            if (!temp.renameTo(logFile)) {
                temp.copyTo(logFile, overwrite = true)
                temp.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Log rotation failed", e)
            runCatching { if (temp.exists()) temp.delete() }
        }
    }

    private const val STREAM_BUF = 64 * 1024
    private const val TAG = "DiagnosticLog"
}
