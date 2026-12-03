package com.js.geode

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

// ---- v0.1.42: in-app updater (single track, STABLE only) ------------
// Sideloaded app, so Play's in-app update API can't update it —
// this is a self-built mini-updater (Anipull's pattern, Geode's
// design), with no new server, account or dependency: one public
// version JSON in the Geode repo, checked with the OkHttp client
// the app already has, parsed with org.json (already used by the
// store), downloaded to cacheDir and installed through Android's
// own installer dialog. NO update channel: there is only one
// track (betas are tested in chat and never go on GitHub; only
// STABLE releases are published there), so there is nothing to
// choose between. A channel can be added when 1.0.0 ships and
// there are two tracks.
//   version.json (repo root, main branch):
//   { "versionCode": 44, "versionName": "1.0.0",
//     "apkUrl": "https://github.com/JSxtrme/Geode/releases/download/v1.0.0/geode-1.0.0-release.apk",
//     "changelog": "...", "sha256": "<hex, optional>" }
// Only versionCode > installed counts (no downgrade, no
// same-version prompt). Until version.json exists (1.0.0 time)
// the fetch 404s and the check honestly reports "up to date" —
// nothing is faked. NO silent auto-update: the final step is
// always Android's own "Do you want to update this app?" dialog.
// If the fetch fails (no network, bad JSON), the auto-check fails
// SILENTLY — no error popup, no toast, the app just works.

/** The single version source: the repo's version.json on main. */
const val UPDATE_JSON_URL = "https://raw.githubusercontent.com/JSxtrme/Geode/main/version.json"

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val changelog: String,
    val sha256: String? = null
)

sealed class UpdateCheckResult {
    object UpToDate : UpdateCheckResult()
    class Available(val info: UpdateInfo) : UpdateCheckResult()
    object NoNetwork : UpdateCheckResult()
    class Failed(val message: String) : UpdateCheckResult()
}

fun installedVersionCode(context: Context): Int = try {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt()
    else @Suppress("DEPRECATION") info.versionCode
} catch (_: Exception) {
    0
}

fun installedVersionName(context: Context): String = try {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
} catch (_: Exception) {
    ""
}

/** Fetches version.json. Ok(text) on HTTP 200, NotFound on 404
 * (the file does not exist yet — no stable published — which is
 * "up to date", not an error), NetworkError when the request
 * itself fails. */
private sealed interface FetchResult {
    class Ok(val text: String) : FetchResult
    object NotFound : FetchResult
    object NetworkError : FetchResult
}

private fun fetchUpdateJson(client: OkHttpClient, url: String): FetchResult {
    val call = client.newCall(Request.Builder().url(url).build())
    return try {
        call.execute().use { response ->
            when (response.code) {
                200 -> FetchResult.Ok(response.body?.string() ?: "")
                404 -> FetchResult.NotFound
                else -> FetchResult.NetworkError
            }
        }
    } catch (_: IOException) {
        FetchResult.NetworkError
    } catch (_: Exception) {
        FetchResult.NetworkError
    }
}

/** Parses a fetched version JSON. A missing/blank apkUrl, a
 * versionCode <= installed, or a versionCode <= 0 all mean "up
 * to date" — nothing is offered that cannot install. */
private fun parseUpdateJson(text: String, context: Context): UpdateCheckResult {
    return try {
        val root = JSONObject(text)
        val versionCode = root.optInt("versionCode", 0)
        if (versionCode <= 0 || versionCode <= installedVersionCode(context)) {
            return UpdateCheckResult.UpToDate
        }
        val apkUrl = root.optString("apkUrl", "")
        if (apkUrl.isBlank()) return UpdateCheckResult.UpToDate
        UpdateCheckResult.Available(
            UpdateInfo(
                versionCode = versionCode,
                versionName = root.optString("versionName", ""),
                apkUrl = apkUrl,
                changelog = root.optString("changelog", ""),
                sha256 = root.optString("sha256", null)?.takeIf { it.isNotBlank() }
            )
        )
    } catch (_: Exception) {
        UpdateCheckResult.Failed("Bad version data")
    }
}

suspend fun checkForUpdate(context: Context): UpdateCheckResult = withContext(Dispatchers.IO) {
    val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()
    when (val fetched = fetchUpdateJson(client, UPDATE_JSON_URL)) {
        is FetchResult.Ok -> parseUpdateJson(fetched.text, context)
        // 404 = version.json does not exist yet (no stable
        // published) — that is "up to date", not an error.
        is FetchResult.NotFound -> UpdateCheckResult.UpToDate
        is FetchResult.NetworkError -> UpdateCheckResult.NoNetwork
    }
}

/** The single file a downloaded update APK lives in
 * (cacheDir/updates/geode-update.apk). One file, one version at
 * a time — a new download overwrites it. */
fun downloadedUpdateFile(context: Context): File =
    File(File(context.cacheDir, "updates"), "geode-update.apk")

/** SHA-256 hex of a file, or null if it can't be read. */
fun sha256Of(file: File): String? = try {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            digest.update(buf, 0, n)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
} catch (_: Exception) {
    null
}

/** Downloads the update APK, reporting progress. Verifies the
 * SHA-256 while downloading when the JSON provides one — a
 * mismatch deletes the file and returns null. Returns the file
 * on success, null on any failure. A failed attempt is retried
 * ONCE — a transient stall used to be a dead end that needed a
 * second tap. onProgress is called from the IO thread; Compose
 * state writes from there are safe (snapshot state is
 * thread-safe). Cancelling the caller's Job cancels the OkHttp
 * call and deletes the partial file, so dismissing the sheet
 * mid-download never leaves a partial APK behind. */
suspend fun downloadUpdate(
    context: Context,
    info: UpdateInfo,
    onPhase: (String) -> Unit = {},
    onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
): File? = withContext(Dispatchers.IO) {
    val out = downloadedUpdateFile(context)
    repeat(2) { attempt ->
        try {
            downloadUpdateOnce(context, info, out, onPhase, onProgress)?.let { return@withContext it }
            // Null = HTTP error or SHA mismatch: retrying the
            // same URL would fail the same way, so stop here.
            return@withContext null
        } catch (e: Exception) {
            // Connect/read failure mid-flight (or a cancelled
            // download): delete the partial file and try once
            // more from scratch — unless this was a cancellation,
            // which must not retry.
            out.delete()
            if (currentCoroutineContext()[Job]?.isCancelled == true) return@withContext null
            if (attempt == 0) onPhase("Retrying…")
        }
    }
    null
}

/** One download attempt. Throws on any IO failure (the caller
 * retries once); returns null on an HTTP error or a SHA
 * mismatch. Redirects are followed by OkHttp (the github.com
 * release link 302s to release-assets.githubusercontent.com). */
private suspend fun downloadUpdateOnce(
    context: Context,
    info: UpdateInfo,
    out: File,
    onPhase: (String) -> Unit,
    onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
): File? {
    val digest = MessageDigest.getInstance("SHA-256")
    File(context.cacheDir, "updates").apply { mkdirs() }
    val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    onPhase("Contacting GitHub…")
    val call = client.newCall(Request.Builder().url(info.apkUrl).build())
    // Dismissing the sheet cancels this Job — cancel the call
    // with it, so the download stops instead of running on.
    // (Job has no invokeOnCancellation in coroutines 1.10 —
    // invokeOnCompletion fires on cancel too, and cancelling an
    // already-finished call is a no-op.)
    currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
    call.execute().use { response ->
        if (!response.isSuccessful) return null
        val total = response.body?.contentLength() ?: -1L
        onPhase("Starting download…")
        var downloaded = 0L
        val body = response.body ?: return null
        body.byteStream().use { input ->
            FileOutputStream(out).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                    output.write(buf, 0, n)
                    downloaded += n
                    onProgress(downloaded, total)
                }
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (info.sha256 != null && !hex.equals(info.sha256, ignoreCase = true)) {
            out.delete()
            return null
        }
        return out
    }
}

/** Fires Android's system install dialog for the downloaded APK
 * (FileProvider + ACTION_VIEW). Returns true if the dialog was
 * fired. Returns false if Geode isn't allowed to install
 * unknown apps yet — the caller should open the settings
 * screen (unknownSourcesIntent) and tell the user to allow it,
 * then retry. REQUEST_INSTALL_PACKAGES is declared in the
 * manifest for this (the system only offers the "install
 * unknown apps" toggle to apps that declare it). */
fun installUpdate(context: Context, apk: File): Boolean {
    if (!context.packageManager.canRequestPackageInstalls()) return false
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
    return true
}

/** Intent for the per-app "install unknown apps" screen.
 * Deliberately NO FLAG_ACTIVITY_NEW_TASK here — the sheet
 * launches it through an ActivityResultLauncher, and a NEW_TASK
 * flag would break result delivery (the return callback would
 * never fire). */
fun unknownSourcesIntent(context: Context): Intent =
    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
        data = Uri.parse("package:${context.packageName}")
    }
