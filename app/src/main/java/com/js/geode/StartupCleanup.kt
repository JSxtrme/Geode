package com.js.geode

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Startup cleanup (v0.1.34): user data was piling up to ~40 MB.
 *
 * The v0.1.34 theory was leftover WebView profile data (`app_webview/`)
 * — that is deleted at every startup and is gone, but the ~40 MB stayed.
 * The real cause (found 2026-11-19 by decompiling the youtubedl-android
 * library): the library (used v0.1.24–v0.1.27, removed v0.1.32)
 * extracted a full Python 3.12 environment into `getNoBackupFilesDir()`
 * (`no_backup/`), which counts as User data, not cache. The stdlib zip
 * extracts to ~27.9 MB and the yt-dlp package to ~13 MB — ~41 MB total,
 * matching the reported 40.41 MB. The video temp files are NOT the cause:
 * they live in cacheDir (Cache, not User data) and are deleted in a
 * finally block on every path; the DB is text-only (KBs per summary); the
 * failure log is capped at 50 entries; the queue file is transient.
 *
 * Runs on app start from GeodeApp's startup effect. Idempotent (after
 * the first run there is nothing left to delete) and crash-safe — it
 * never blocks startup and never touches the database, the failure
 * log, the queue file, or the encrypted prefs. The freed bytes are
 * logged to logcat so the effect is visible in a bug report.
 */
object StartupCleanup {
    private const val TAG = "GeodeCleanup"

    /** Deletes the dead leftovers; returns the bytes freed. */
    fun run(context: Context): Long {
        var freed = 0L
        runCatching {
            // (a) WebView profile dir — WebView is fully gone from the
            // app, nothing uses it. Kept as a safety net; the ~40 MB
            // was not this (see (c) below).
            val webViewDir = File(context.applicationInfo.dataDir, "app_webview")
            freed += deleteRecursively(webViewDir)
            // (b) yt-dlp leftovers in cacheDir (its temp dirs) and any
            // stale video temp files the normal paths missed. Safety
            // net only — the pipeline already deletes these.
            val cacheDir = context.cacheDir
            cacheDir?.listFiles()?.forEach { file ->
                if (file.isDirectory && file.name.startsWith("ytdlp-")) {
                    freed += deleteRecursively(file)
                } else if (!file.isDirectory &&
                    file.name.startsWith("geode-video") && file.name.endsWith(".mp4")
                ) {
                    freed += deleteFile(file)
                }
            }
            // (c) yt-dlp Python environment in no_backup/ — THE ~40 MB.
            // youtubedl-android (v0.1.24–v0.1.27, removed v0.1.32)
            // extracted a full Python 3.12 environment here
            // (stdlib ~27.9 MB + yt-dlp package ~13 MB). Nothing in the
            // app reads or writes no_backup/ anymore (no YoutubeDL
            // references remain in the source), and Android recreates
            // the directory on demand if anything ever needs it.
            freed += deleteRecursively(context.noBackupFilesDir)
        }
        Log.d(TAG, "Startup cleanup freed $freed bytes")
        return freed
    }

    /** Bytes freed by deleting one file (0 when it is missing or the
     * delete fails — only freed bytes are counted). */
    private fun deleteFile(file: File): Long {
        if (!file.exists()) return 0L
        val size = file.length()
        return if (runCatching { file.delete() }.getOrDefault(false)) size else 0L
    }

    /** Bytes freed by deleting a directory tree (files only — the
     * directory entries themselves are negligible). */
    private fun deleteRecursively(file: File): Long {
        if (!file.exists()) return 0L
        var freed = 0L
        if (file.isDirectory) {
            file.listFiles()?.forEach { freed += deleteRecursively(it) }
            runCatching { file.delete() }
        } else {
            freed += deleteFile(file)
        }
        return freed
    }
}
