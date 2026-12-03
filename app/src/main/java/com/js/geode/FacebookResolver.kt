package com.js.geode

import okhttp3.OkHttpClient
import org.json.JSONTokener
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Facebook video resolver (v0.1.33) — the cobalt method, adapted from
 * imputnet/cobalt's api/src/processing/services/facebook.js (read in
 * full before this build).
 *
 * How it works (verified end-to-end before this build on public reel
 * facebook.com/reel/1016464114801712): a plain OkHttp GET of the reel
 * page with cobalt's exact header set returns the full page (2.56 MB);
 * the direct video URL is read out of the HTML with a regex for
 * `"browser_native_hd_url"` (first match, HD) or
 * `"browser_native_sd_url"` (first match, SD). The URL is a direct
 * fbcdn MP4, downloaded with the SAME plain-OkHttp downloader the
 * Instagram path uses (InstagramResolver.downloadVideo — verified:
 * the fbcdn URL downloads with any Referer, including instagram.com
 * and none, so the shared downloader needs no change).
 *
 * The full header set matters: a bare desktop Chrome UA alone (no
 * Accept / Sec-Fetch headers) gets HTTP 400 from Facebook; with
 * cobalt's exact headers the same reel returns HTTP 200. The
 * Googlebot page's lookaside URL (browser_native_* under a Googlebot
 * UA) is a DEAD END — it just JS-redirects back to the reel page —
 * so Facebook uses cobalt's desktop headers, not the Googlebot UA.
 *
 * This replaces the WebView extraction (v0.1.20–v0.1.32) for
 * Facebook. The WebView is now gone entirely — Geode is fully native
 * OkHttp for both Instagram and Facebook.
 *
 * Constants and logic are copied EXACTLY from cobalt's facebook.js
 * and config.js (genericUserAgent), except for the deviations noted
 * below. If Facebook changes its page, this is the file to update.
 *
 * Deviations from cobalt (deliberate):
 * - The redirect `location` header for fb.watch links is used as-is,
 *   NOT URL-decoded: OkHttp accepts the percent-encoded form, and
 *   Java's URLDecoder.decode would corrupt `+` in it (it decodes `+`
 *   to a space, which decodeURIComponent does not).
 * - No filename / audioFilename: Geode uploads the video to Gemini
 *   for transcription, it never saves the file.
 * - The download is InstagramResolver.downloadVideo (shared, verified
 *   to work for the fbcdn URL), not a second downloader.
 *
 * No login, no credentials, no session is ever created — this only
 * ever reads a PUBLIC page and downloads a PUBLIC video. Cookie
 * values are never logged anywhere.
 */
object FacebookResolver {
    /** Exact genericUserAgent from cobalt's config.js. */
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

    /** Exact header set from cobalt's facebook.js. */
    private const val ACCEPT =
        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
    private const val ACCEPT_LANGUAGE = "en-US,en;q=0.5"
    private const val SEC_FETCH_MODE = "navigate"
    private const val SEC_FETCH_SITE = "none"

    private const val FACEBOOK_BASE = "https://www.facebook.com/"

    /** Reel / share / short-link URL forms, from cobalt's facebook.js. */
    private val REEL_REGEX = Pattern.compile(
        "(?:facebook\\.com|fb\\.com)/reel/(\\d+)"
    )
    private val SHARE_REGEX = Pattern.compile(
        "(?:facebook\\.com|fb\\.com)/share/([^/]+)/(\\d+)"
    )
    private val SHORT_LINK_REGEX = Pattern.compile(
        "fb\\.watch/([A-Za-z0-9_-]+)"
    )

    /**
     * Same regexes as cobalt's facebook.js — first match wins.
     * The page holds MULTIPLE matches (the reel plus related /
     * suggested videos); the first one is the reel (verified: the
     * first HD URL is the 720p / 10s clip matching the reel).
     */
    private val HD_URL_REGEX = Regex(""""browser_native_hd_url":(".*?")""")
    private val SD_URL_REGEX = Regex(""""browser_native_sd_url":(".*?")""")

    /** Same client shape as the Instagram resolver (30s timeouts). */
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** No-redirect client, only for resolving fb.watch short links. */
    private val noRedirectClient = client.newBuilder()
        .followRedirects(false)
        .build()

    sealed interface ResolveOutcome {
        /** A video URL was found. `pageBytes` = the fetched page size. */
        data class Found(val videoUrl: String, val pageBytes: Long) : ResolveOutcome

        /** The post is gated / private / deleted (no video URL in the page). */
        data class Private(val pageBytes: Long) : ResolveOutcome

        /** The page fetched but the URL forms were unparseable. */
        data class NotFound(val pageBytes: Long) : ResolveOutcome

        /** Transport failure (network, timeout, rate limit, 5xx). */
        data class Error(val message: String, val pageBytes: Long = 0L) : ResolveOutcome
    }

    /**
     * Fetch the reel page with cobalt's headers and resolve it to a
     * direct video URL. Blocking — call from Dispatchers.IO (the
     * GeminiClient pipeline already runs there). Never throws for an
     * expected outcome; only a truly unexpected error escapes, and the
     * caller maps it to a generic failure.
     */
    fun resolveVideoUrl(pageUrl: String): ResolveOutcome {
        val fetchUrl = resolveFetchUrl(pageUrl)
            ?: return ResolveOutcome.Error("That doesn't look like a Facebook reel link.")
        val html: String
        val pageBytes: Long
        try {
            val req = okhttp3.Request.Builder()
                .url(fetchUrl)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", ACCEPT)
                .header("Accept-Language", ACCEPT_LANGUAGE)
                .header("Sec-Fetch-Mode", SEC_FETCH_MODE)
                .header("Sec-Fetch-Site", SEC_FETCH_SITE)
                .get()
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return when (res.code) {
                        403, 404 -> ResolveOutcome.Private(0L)
                        429 -> ResolveOutcome.Error(
                            "Facebook is limiting requests right now. Wait a few minutes, then try again."
                        )
                        in 500..599 -> ResolveOutcome.Error(
                            "Facebook had a problem. Please try again in a moment."
                        )
                        else -> ResolveOutcome.Private(0L)
                    }
                }
                html = res.body?.string()
                    ?: return ResolveOutcome.Error("Facebook returned an empty page. Please try again.")
                pageBytes = html.length.toLong()
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            return ResolveOutcome.Error(
                if (msg.contains("timeout", ignoreCase = true) ||
                    msg.contains("Unable to resolve host", ignoreCase = true) ||
                    msg.contains("Failed to connect", ignoreCase = true)
                ) {
                    "Couldn't reach Facebook. Check your connection and try again."
                } else {
                    "Couldn't fetch this reel. Please try again."
                }
            )
        }
        // HD first (cobalt returns urls[0], HD when present), SD as
        // the fallback. Neither found = the reel is gated / private /
        // deleted (the page fetched fine but carries no video URL).
        val videoUrl = extractVideoUrl(html)
            ?: return ResolveOutcome.Private(pageBytes)
        return ResolveOutcome.Found(videoUrl, pageBytes)
    }

    /**
     * Work out what to fetch for a shared Facebook URL, exactly
     * cobalt's facebook.js: a reel URL is fetched as-is, a share URL
     * is fetched as-is, and an fb.watch short link is resolved first
     * (resolveUrl). Returns null when the URL matches none of the
     * three forms.
     */
    private fun resolveFetchUrl(pageUrl: String): String? {
        // fb.watch short link — resolve the redirect first.
        SHORT_LINK_REGEX.matcher(pageUrl).let { m ->
            if (m.find()) {
                return resolveShortLink(m.group(1)!!)
            }
        }
        // Share URL — cobalt fetches it directly.
        SHARE_REGEX.matcher(pageUrl).let { m ->
            if (m.find()) {
                return "$FACEBOOK_BASE" + "share/${m.group(1)!!}/${m.group(2)!!}"
            }
        }
        // Plain reel URL.
        REEL_REGEX.matcher(pageUrl).let { m ->
            if (m.find()) {
                return "${FACEBOOK_BASE}reel/${m.group(1)!!}"
            }
        }
        return null
    }

    /**
     * cobalt's resolveUrl: fetch the fb.watch URL WITHOUT following
     * redirects and read the `location` response header, or the `link`
     * header's `<.../>` URL. The location is used as-is (see the
     * KDoc deviation note — no URL-decoding). Returns null when the
     * short link cannot be resolved.
     */
    private fun resolveShortLink(shortLink: String): String? {
        return try {
            val req = okhttp3.Request.Builder()
                .url("https://fb.watch/$shortLink")
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", ACCEPT)
                .header("Accept-Language", ACCEPT_LANGUAGE)
                .header("Sec-Fetch-Mode", SEC_FETCH_MODE)
                .header("Sec-Fetch-Site", SEC_FETCH_SITE)
                .get()
                .build()
            noRedirectClient.newCall(req).execute().use { res ->
                res.header("location")?.takeIf { it.isNotBlank() }
                    ?: res.header("link")?.let { link ->
                        Regex("<(.*?)\\/>").find(link)?.groupValues?.getOrNull(1)
                    }
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * First `browser_native_hd_url`, else first
     * `browser_native_sd_url` — cobalt's `urls[0]` (HD pushed first).
     * The matched value is a JSON string literal (`\/` escapes,
     * `\u00253D` sequences), so it is decoded with a real JSON
     * string parse, not a naive unescape.
     */
    private fun extractVideoUrl(html: String): String? {
        HD_URL_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { quoted ->
            decodeJsonString(quoted)?.takeIf { it.startsWith("http") && it.contains(".mp4") }
                ?.let { return it }
        }
        SD_URL_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { quoted ->
            decodeJsonString(quoted)?.takeIf { it.startsWith("http") && it.contains(".mp4") }
                ?.let { return it }
        }
        return null
    }

    /** Decode one JSON string literal (including its quotes). */
    private fun decodeJsonString(quoted: String): String? {
        return runCatching { JSONTokener(quoted).nextValue() as? String }.getOrNull()
    }
}
