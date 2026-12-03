package com.js.geode

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Instagram video resolver + downloader (v0.1.32) — the InstaDownload
 * (Googlebot) method, adapted from Orang-Studio/InstaDownload
 * (GPLv3, native Kotlin, no login, no WebView, plain OkHttp).
 *
 * How it works (verified end-to-end before this build): Instagram
 * serves Googlebot the FULL server-rendered reel page (the video data
 * embedded in <script data-sjs> blocks), unlike a normal browser UA
 * which gets the empty JS shell. So a plain OkHttp GET with the
 * Googlebot User-Agent returns the page with `video_versions` in it.
 * The video URL is then downloaded with plain OkHttp using an iPhone
 * Safari User-Agent + Referer — the CDN accepts it (verified: HTTP
 * 200, 1.68 MB, valid MP4 on reel Dft9UDKgQWw).
 *
 * This replaces BOTH the WebView extraction (v0.1.20–v0.1.31) and the
 * Cronet download (v0.1.31) for Instagram. v0.1.33 deleted the
 * WebView entirely (Facebook now resolves natively too, cobalt
 * method) — Geode is fully native OkHttp for both platforms.
 *
 * Constants and logic are copied EXACTLY from InstaDownload's
 * InstagramDownloader.kt (read in full before this build), except for
 * the deviations noted below. If Instagram changes its page, this is
 * the file to update.
 *
 * Deviations from InstaDownload (deliberate):
 * - Pick the LARGEST video rendition, not the one closest to a target
 *   width: Geode feeds the video to Gemini for transcription, so the
 *   best quality helps. The `stp=c\d` filter and the non-blank-URL
 *   filter are kept exactly.
 * - Read the whole page body as a string and apply the data-sjs regex
 *   with findAll, instead of InstaDownload's okio-source streaming
 *   split on `</script>`. Same regex, same product lookup, same
 *   result — the page is ~818 KB, so holding it in memory is fine.
 * - InstaDownload's DESKTOP_UA is a Firefox UA, used only for its
 *   profile GraphQL calls — Geode has no profile feature, so it is
 *   not copied here.
 * - The download enforces Geode's limits (80 MB cap, 10 KB minimum,
 *   30s timeouts) and deletes the temp file on failure, like the
 *   downloaders it replaces.
 *
 * No login, no credentials, no session is ever created — this only
 * ever reads a PUBLIC page and downloads a PUBLIC video. Cookie
 * values are never logged anywhere.
 */
object InstagramResolver {
    /** Exact Googlebot User-Agent from InstaDownload (tryPostPage). */
    const val GOOGLEBOT_UA = "Googlebot/2.1 (+http://www.google.com/bot.html)"

    /** Exact iPhone Safari User-Agent from InstaDownload (mediaRequest). */
    const val MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    private const val INSTAGRAM_BASE = "https://www.instagram.com/"
    private const val REFERER = "https://www.instagram.com/"

    /** Same regex as InstaDownload's SHORTCODE_REGEX. */
    private val SHORTCODE_REGEX = Pattern.compile(
        "(?:instagram\\.com|instagr\\.am)/(reel|reels|p|tv)/([A-Za-z0-9_-]+)"
    )

    /** Same regex as InstaDownload's SJS_SCRIPT (DOT_MATCHES_ALL). */
    private val SJS_SCRIPT =
        Regex("""<script\b[^>]*\bdata-sjs[^>]*>(\{.+?\})</script>""", RegexOption.DOT_MATCHES_ALL)

    /** Same alphabet as InstaDownload's shortcodeToMediaId. */
    private const val SHORTCODE_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** Same size token as InstaDownload's SIZE_TOKEN. */
    private val SIZE_TOKEN = Regex("""_[ps](\d+)x(\d+)""")

    /** Same `stp=c\d` filter as InstaDownload's pick(). */
    private val STP_FILTER = Regex("stp=c\\d")

    private const val MAX_BYTES = 80L * 1024 * 1024
    private const val MIN_BYTES = 10_000L
    private const val BUFFER_SIZE = 64 * 1024

    /** Per-host cookie store, exactly like InstaDownload's cookieJar. */
    private val cookieStore = mutableMapOf<String, MutableList<Cookie>>()
    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            cookieStore.getOrPut(url.host) { mutableListOf() }.apply {
                removeAll { c -> cookies.any { it.name == c.name } }
                addAll(cookies)
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            cookieStore[url.host] ?: emptyList()
    }

    /** Shared client for the page fetch and the video download. */
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .cookieJar(cookieJar)
        .build()

    sealed interface ResolveOutcome {
        /** A video URL was found. `pageBytes` = the fetched page size. */
        data class Found(val videoUrl: String, val pageBytes: Long) : ResolveOutcome

        /** The post is gated / private / deleted (no public product). */
        data class Private(val pageBytes: Long) : ResolveOutcome

        /** A public product was found but it has no video (a photo). */
        data class NotFound(val pageBytes: Long) : ResolveOutcome

        /** Transport failure (network, timeout, rate limit, 5xx). */
        data class Error(val message: String, val pageBytes: Long = 0L) : ResolveOutcome
    }

    sealed interface DownloadOutcome {
        data class Ok(val file: File, val bytes: Long) : DownloadOutcome
        data class Failed(val error: String, val bytes: Long = 0L) : DownloadOutcome
    }

    /** (route, shortcode) — shortcode is the first 11 chars. Null = not an IG post URL. */
    fun extractPostRef(url: String): Pair<String, String>? {
        val m = SHORTCODE_REGEX.matcher(url)
        return if (m.find()) {
            Pair(m.group(1)!!, m.group(2)!!.take(11))
        } else null
    }

    /**
     * Shortcode → media ID, exactly InstaDownload's shortcodeToMediaId
     * (base-N decode, id = id*64 + digit). Verified: "Dft9UDKgQWw" →
     * "4030146900190627248".
     */
    fun shortcodeToMediaId(shortcode: String): String {
        var id = 0L
        for (character in shortcode) {
            val digit = SHORTCODE_ALPHABET.indexOf(character)
            require(digit >= 0) { "Invalid Instagram shortcode" }
            id = Math.addExact(Math.multiplyExact(id, 64L), digit.toLong())
        }
        return id.toString()
    }

    /**
     * Fetch the reel page with the Googlebot UA and resolve it to a
     * direct video URL. Blocking — call from Dispatchers.IO (the
     * GeminiClient pipeline already runs there). Never throws for an
     * expected outcome; only a truly unexpected error escapes, and the
     * caller maps it to a generic failure.
     */
    fun resolveVideoUrl(pageUrl: String): ResolveOutcome {
        val (route, shortcode) = extractPostRef(pageUrl)
            ?: return ResolveOutcome.Error("That doesn't look like an Instagram reel link.")
        val expectedMediaId = try {
            shortcodeToMediaId(shortcode)
        } catch (e: Exception) {
            return ResolveOutcome.Error("That doesn't look like an Instagram reel link.")
        }
        val html: String
        val pageBytes: Long
        try {
            val req = okhttp3.Request.Builder()
                .url("$INSTAGRAM_BASE$route/$shortcode/")
                .header("User-Agent", GOOGLEBOT_UA)
                .get()
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return when (res.code) {
                        403, 404 -> ResolveOutcome.Private(0L)
                        429 -> ResolveOutcome.Error(
                            "Instagram is limiting requests right now. Wait a few minutes, then try again."
                        )
                        in 500..599 -> ResolveOutcome.Error(
                            "Instagram had a problem. Please try again in a moment."
                        )
                        else -> ResolveOutcome.Private(0L)
                    }
                }
                html = res.body?.string()
                    ?: return ResolveOutcome.Error("Instagram returned an empty page. Please try again.")
                pageBytes = html.length.toLong()
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            return ResolveOutcome.Error(
                if (msg.contains("timeout", ignoreCase = true) ||
                    msg.contains("Unable to resolve host", ignoreCase = true) ||
                    msg.contains("Failed to connect", ignoreCase = true)
                ) {
                    "Couldn't reach Instagram. Check your connection and try again."
                } else {
                    "Couldn't fetch this reel. Please try again."
                }
            )
        }
        // Find the data-sjs block holding this media, parse it, and
        // walk it to the public product — same as InstaDownload's
        // tryPostPage + findPublicProduct.
        val product = findProductInPage(html, expectedMediaId)
            ?: return ResolveOutcome.Private(pageBytes)
        val videoUrl = extractVideoUrl(product)
            ?: return ResolveOutcome.NotFound(pageBytes)
        return ResolveOutcome.Found(videoUrl, pageBytes)
    }

    /**
     * Download the video at [videoUrl] into a temp file with plain
     * OkHttp (iPhone UA + Referer, shared client + CookieJar) —
     * exactly InstaDownload's mediaRequest + downloadToStream, plus
     * Geode's size limits. Blocking — call from Dispatchers.IO. On
     * failure the temp file is deleted here.
     */
    fun downloadVideo(videoUrl: String): DownloadOutcome {
        val file = File.createTempFile("geode-video", ".mp4")
        val outcome = downloadInto(videoUrl, file)
        if (outcome is DownloadOutcome.Failed) file.delete()
        return outcome
    }

    /** The actual download; the temp file is deleted by downloadVideo() on failure. */
    private fun downloadInto(videoUrl: String, file: File): DownloadOutcome {
        var bytesWritten = 0L
        try {
            val req = okhttp3.Request.Builder()
                .url(videoUrl)
                .header("User-Agent", MOBILE_UA)
                .header("Referer", REFERER)
                .get()
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return DownloadOutcome.Failed("HTTP ${res.code}", 0L)
                }
                val stream = res.body?.byteStream()
                    ?: return DownloadOutcome.Failed("Empty download body", 0L)
                FileOutputStream(file).use { out ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = stream.read(buf)
                        if (read == -1) break
                        if (bytesWritten + read > MAX_BYTES) {
                            return DownloadOutcome.Failed("Video too large (over 80 MB)", bytesWritten)
                        }
                        out.write(buf, 0, read)
                        bytesWritten += read
                    }
                }
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty().replace("\n", " ").replace("\r", " ").trim()
                .take(300).ifBlank { "Download failed" }
            return DownloadOutcome.Failed(msg, bytesWritten)
        }
        if (bytesWritten < MIN_BYTES) {
            return DownloadOutcome.Failed("Video too small ($bytesWritten bytes)", bytesWritten)
        }
        return DownloadOutcome.Ok(file, bytesWritten)
    }

    // ------------------------------------------------------------ internals

    /** Same walk as InstaDownload's findPublicProduct. */
    private fun findProductInPage(html: String, expectedMediaId: String): JSONObject? {
        for (match in SJS_SCRIPT.findAll(html)) {
            val jsonText = match.groupValues.getOrNull(1) ?: continue
            if (!jsonText.contains(expectedMediaId)) continue
            val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: continue
            findPublicProduct(json, expectedMediaId)?.let { return it }
        }
        return null
    }

    /** Same recursive walk as InstaDownload's findPublicProduct. */
    private fun findPublicProduct(value: Any?, expectedMediaId: String): JSONObject? {
        when (value) {
            is JSONObject -> {
                value.optJSONObject("if_not_gated_logged_out")?.let {
                    if (it.optString("pk") == expectedMediaId || it.optString("id") == expectedMediaId)
                        return it
                }
                if ((value.optString("pk") == expectedMediaId || value.optString("id") == expectedMediaId) &&
                    (value.has("video_versions") || value.has("carousel_media") || value.has("image_versions2"))
                ) {
                    return value
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    findPublicProduct(value.opt(keys.next()), expectedMediaId)?.let { return it }
                }
            }
            is JSONArray -> for (i in 0 until value.length()) {
                findPublicProduct(value.opt(i), expectedMediaId)?.let { return it }
            }
        }
        return null
    }

    /**
     * Video URL from a product. Carousel → the FIRST video item (same
     * as InstaDownload's extractProductMedia, Geode only needs one).
     * Single post → its video_versions. Returns null when the product
     * has no video (a photo).
     */
    private fun extractVideoUrl(product: JSONObject): String? {
        product.optJSONArray("carousel_media")?.let { carousel ->
            for (i in 0 until carousel.length()) {
                val item = carousel.optJSONObject(i) ?: continue
                pickLargestVideo(item.optJSONArray("video_versions"))?.let { return it }
            }
            return null
        }
        return pickLargestVideo(product.optJSONArray("video_versions"))
    }

    /**
     * Largest video rendition — Geode's deviation from InstaDownload's
     * pick(targetWidth) (closest to a target width). The filters are
     * identical: non-blank URL, and NOT containing `stp=c\d`.
     */
    private fun pickLargestVideo(videos: JSONArray?): String? {
        if (videos == null) return null
        var bestUrl: String? = null
        var bestWidth = -1
        for (i in 0 until videos.length()) {
            val entry = videos.optJSONObject(i) ?: continue
            val url = entry.optString("url")
            if (url.isBlank() || STP_FILTER.containsMatchIn(url)) continue
            val width = renditionWidth(entry)
            if (width > bestWidth) {
                bestWidth = width
                bestUrl = url
            }
        }
        return bestUrl
    }

    /** Same as InstaDownload's JSONObject.renditionWidth(). */
    private fun renditionWidth(entry: JSONObject): Int =
        entry.optInt("width").takeIf { it > 0 }
            ?: SIZE_TOKEN.find(entry.optString("url"))?.groupValues?.get(1)?.toInt()
            ?: Int.MAX_VALUE
}
