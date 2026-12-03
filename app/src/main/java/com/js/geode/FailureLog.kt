package com.js.geode

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Beta failure log (v0.1.21): when a shared reel fails to summarise, one
 * entry is appended here with stage-by-stage timings, so the failure can
 * be reported with evidence instead of guessed at. Settings → Failure
 * log → Share log sends the whole file as plain text.
 *
 * Failures ONLY — a successful share writes nothing. Never logs the API
 * key, any credential, cookies, or page HTML: only the reel URL, stage
 * names, short statuses, timings, and the final error message.
 */
object FailureLog {
    private const val FILE_NAME = "failure-log.txt"
    private const val MAX_ENTRIES = 50

    /** Pipeline stages, in order. Stages never reached print "skipped".
     * v0.1.33: `facebook_fetch` is the Facebook resolve stage (the
     * cobalt page fetch + regex); the WebView is gone entirely, so
     * `raw_fetch`, `webview_detached` and `webview_hosted` are gone
     * too, and `download_okhttp` serves both platforms. */
    val STAGE_ORDER = listOf(
        "share_received", "googlebot_fetch", "facebook_fetch",
        "download_okhttp", "upload", "file_active", "generate"
    )

    /**
     * One failed share's stage notes, in pipeline order. The pipeline
     * adds a line per stage as it completes ("ok (123ms)",
     * "not_found (45ms)"); stages never reached are filled in as
     * "skipped" on write. Only mutated from the single pipeline thread.
     */
    class Report(val url: String, val source: Source) {
        private val stages = LinkedHashMap<String, String>()
        fun stage(name: String, detail: String) {
            stages[name] = detail
        }

        fun stages(): Map<String, String> = stages
    }

    /** Append one failure entry. Blocking file I/O — call from Dispatchers.IO. */
    fun write(context: Context, report: Report, error: String) {
        runCatching {
            val file = File(context.filesDir, FILE_NAME)
            val version = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull() ?: "?"
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val sb = StringBuilder()
            sb.append("[$time] Geode $version — ${report.url}\n")
            for (name in STAGE_ORDER) {
                sb.append("  $name: ${report.stages()[name] ?: "skipped"}\n")
            }
            // The error message comes from GeminiClient — it never
            // contains the key (the key only ever travels as a query
            // parameter, never inside an error body).
            sb.append("  result: FAILED — ${error.trim().replace("\n", " ")}\n")
            val existing = if (file.exists()) file.readText() else ""
            val blocks = existing.split("\n\n").filter { it.isNotBlank() }.toMutableList()
            blocks.add(sb.toString().trimEnd())
            while (blocks.size > MAX_ENTRIES) blocks.removeAt(0)
            file.writeText(blocks.joinToString("\n\n") + "\n")
        }
    }

    /** Whole log as plain text, "" when nothing is logged. Blocking I/O. */
    fun readAll(context: Context): String {
        val file = File(context.filesDir, FILE_NAME)
        return runCatching { if (file.exists()) file.readText().trimEnd() else "" }.getOrDefault("")
    }

    /** Number of logged failures. Blocking I/O. */
    fun count(context: Context): Int {
        val text = readAll(context)
        return if (text.isBlank()) 0 else text.split("\n\n").count { it.isNotBlank() }
    }

    /** Deletes the log file. */
    fun clear(context: Context) {
        runCatching { File(context.filesDir, FILE_NAME).delete() }
    }
}
