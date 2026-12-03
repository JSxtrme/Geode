package com.js.geode

import android.content.Context
import android.content.Intent
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** URL gate, in code (not the manifest) — the manifest accepts any shared
 * text, so unsupported shares get a clear message instead of vanishing.
 * Unlike Clera's shipped build (Instagram-only), Geode accepts
 * Instagram, Facebook, and YouTube Shorts from day one. */
object ShareGate {
    private val patterns = listOf(
        Regex("""https?://(?:www\.|m\.)?instagram\.com/(?:reel|reels|p|share/reel)/[A-Za-z0-9_\-]+"""),
        Regex("""https?://(?:www\.|m\.|web\.)?facebook\.com/(?:reel|share)/[A-Za-z0-9_\-/?=&.%]+"""),
        // v0.1.33: fb.watch short links — the cobalt resolver resolves
        // the redirect to the reel URL (FacebookResolver).
        Regex("""https?://fb\.watch/[A-Za-z0-9_\-]+"""),
        Regex("""https?://(?:www\.|m\.)?youtube\.com/shorts/[A-Za-z0-9_\-]+"""),
        Regex("""https?://youtu\.be/[A-Za-z0-9_\-]+""")
    )

    data class Match(val url: String, val source: Source)

    fun firstMatch(text: String): Match? {
        for ((index, regex) in patterns.withIndex()) {
            val found = regex.find(text)?.value ?: continue
            val source = when (index) {
                0 -> Source.INSTAGRAM
                1, 2 -> Source.FACEBOOK
                else -> Source.YOUTUBE
            }
            return Match(found, source)
        }
        return null
    }
}

/** Durable pending queue (a plain JSON file), shared by the receiver and
 * the processing service. The toast fires before any network call. */
object PendingQueue {
    private const val FILE_NAME = "pending_reel_shares.json"

    fun append(context: Context, url: String, source: Source) {
        val file = File(context.filesDir, FILE_NAME)
        val arr = readAll(context)
        arr.put(JSONObject().apply {
            put("url", url)
            put("source", source.name)
            put("ts", System.currentTimeMillis() / 1000)
        })
        file.writeText(arr.toString())
    }

    fun readAll(context: Context): JSONArray {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return JSONArray()
        return runCatching { JSONArray(file.readText()) }.getOrDefault(JSONArray())
    }

    fun remove(context: Context, url: String) {
        val file = File(context.filesDir, FILE_NAME)
        val kept = JSONArray()
        val arr = readAll(context)
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("url") != url) kept.put(item)
        }
        file.writeText(kept.toString())
    }
}

/**
 * Share target. Toast first, queue the URL, hand the share to the
 * processing service — the user is back in Instagram within a tap.
 *
 * v0.1.33: this activity runs NO extraction at all — no WebView, no
 * window, no blocked taps. The service resolves the reel natively
 * (Googlebot resolver for Instagram, cobalt resolver for Facebook)
 * and downloads it with plain OkHttp. The WebView is gone entirely
 * (v0.1.20–v0.1.32: first a hosted 1x1dp WebView, then a detached
 * service-side one with a hosted fallback — all deleted).
 *
 * The service is started exactly once per share (guarded by
 * [serviceStarted]). If this activity goes away mid-share (Back /
 * Home / Recents) before the service started, onPause / onDestroy
 * start it the old way so the share is never dropped.
 */
class ShareReceiverActivity : android.app.Activity() {
    private var pendingUrl: String? = null
    private var pendingSource: Source? = null
    private var serviceStarted = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handle(it) }
    }

    override fun onPause() {
        super.onPause()
        // Leaving the foreground before the service started: hand the
        // share to the service the old way so it still runs.
        if (!serviceStarted && pendingUrl != null) {
            startServicePlain()
            finish()
        }
    }

    override fun onDestroy() {
        // Safety net: the share is never dropped, even if the activity
        // is destroyed before the service started.
        if (!serviceStarted && pendingUrl != null) {
            startServicePlain()
        }
        super.onDestroy()
    }

    private fun startServicePlain() {
        val url = pendingUrl ?: return
        serviceStarted = true
        SummaryService.start(this, url, pendingSource ?: Source.INSTAGRAM)
    }

    private fun handle(intent: Intent) {
        val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val match = ShareGate.firstMatch(text)
        if (match == null) {
            Toast.makeText(
                this,
                "Geode can summarise Instagram Reels, Facebook Reels and YouTube Shorts.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        pendingUrl = match.url
        pendingSource = match.source
        PendingQueue.append(this, match.url, match.source)
        Toast.makeText(this, "Reel sent to Geode", Toast.LENGTH_SHORT).show()
        startServicePlain()
        finish()
    }
}
