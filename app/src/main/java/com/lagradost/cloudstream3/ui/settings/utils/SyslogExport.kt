package com.lagradost.cloudstream3.ui.settings.utils

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owner-requested diagnostics: dumps this app's logcat to a
 * timestamped .txt in the public Downloads folder so a playback
 * failure can be inspected off-device. Secrets are redacted
 * before anything is written.
 */
object SyslogExport {
    private const val MAX_LINES = 5000
    private const val MAX_BYTES = 2 * 1024 * 1024

    // key[:=]value, "key": "value", Bearer <token>, Cookie: a=b; c=d
    private val SECRET_PATTERNS = listOf(
        Regex(
            """(?i)\b(authorization|cookie|set-cookie)\s*[:=]\s*.+"""
        ),
        Regex(
            """(?i)\b(bearer)\s+[A-Za-z0-9._\-+/=]+"""
        ),
        Regex(
            """(?i)["']?\b(token|access_token|refresh_token|password|passwd|secret|api[_-]?key|x-user)\b["']?\s*[:=]\s*["']?[^\s"',;\]}]+"""
        ),
    )

    private fun redact(line: String): String {
        var out = line
        for (pattern in SECRET_PATTERNS) {
            out = pattern.replace(out) { match ->
                val head = match.value
                    .substringBefore('=')
                    .substringBefore(':')
                    .substringBefore(' ')
                "$head [REDACTED]"
            }
        }
        return out
    }

    private fun collectLog(): String {
        val process = ProcessBuilder(
            "logcat", "-d", "-v", "threadtime", "-t", MAX_LINES.toString()
        ).redirectErrorStream(true).start()
        val raw = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()

        val header = buildString {
            appendLine("Tasirin CloudStream syslog")
            appendLine("Exported: ${Date()}")
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("---")
        }
        val body = raw.lineSequence()
            .map { redact(it) }
            .joinToString("\n")
        val text = header + body
        // Keep the tail: the newest lines are the useful ones.
        return if (text.length > MAX_BYTES) {
            header + text.takeLast(MAX_BYTES - header.length)
        } else {
            text
        }
    }

    /** Returns a human-readable location, or null on failure. */
    private fun writeToDownloads(context: Context, fileName: String, text: String): String? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: return null
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return "Download/$fileName"
        }

        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        file.writeBytes(bytes)
        return file.absolutePath
    }

    fun export(activity: Activity) {
        // Pre-API-29 public Downloads needs the storage permission;
        // ask once and let the owner tap again after granting.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                activity, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                1338
            )
            showToast(R.string.syslog_export_permission, Toast.LENGTH_LONG)
            return
        }

        ioSafe {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val fileName = "cloudstream-syslog-$stamp.txt"
            val location = try {
                writeToDownloads(activity, fileName, collectLog())
            } catch (e: Exception) {
                null
            }
            if (location != null) {
                showToast(
                    activity.getString(R.string.syslog_export_done, location),
                    Toast.LENGTH_LONG
                )
            } else {
                showToast(R.string.syslog_export_failed, Toast.LENGTH_LONG)
            }
        }
    }
}
