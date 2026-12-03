package com.js.geode

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray

private const val DB_NAME = "geode.db"
private const val DB_VERSION = 1

/** Plain SQLite (no Room dependency — the VM build cache has no Room
 * artifacts, and a single table does not need an ORM). */
class DbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE summaries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                category TEXT NOT NULL,
                source TEXT NOT NULL,
                source_url TEXT NOT NULL,
                takeaways TEXT NOT NULL,
                summary TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                is_sample INTEGER NOT NULL DEFAULT 0,
                is_error INTEGER NOT NULL DEFAULT 0,
                error_message TEXT,
                helpful INTEGER
            )"""
        )
        db.execSQL("CREATE INDEX idx_summaries_created ON summaries(created_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v0.1 has a single version; no migrations yet.
    }
}

private fun Summary.toValues(): ContentValues = ContentValues().apply {
    put("title", title)
    put("category", category)
    put("source", source)
    put("source_url", sourceUrl)
    put("takeaways", JSONArray(takeaways).toString())
    put("summary", summary)
    put("created_at", createdAt)
    put("is_sample", if (isSample) 1 else 0)
    put("is_error", if (isError) 1 else 0)
    put("error_message", errorMessage)
}

/**
 * ONE shared Repository for the whole process (v0.1.11, bug #1).
 *
 * The app used to build two Repository instances — one in MainActivity
 * for the UI, one in SummaryService for background processing — each
 * with its own MutableStateFlow. The service's inserts updated the
 * service's flow, never the UI's, so new summaries only appeared after
 * a process restart (clear from recents). Both sides now go through
 * this provider, so a service insert updates the flow the Library is
 * already collecting. The service runs in the app's process (no
 * android:process in the manifest), so one in-process instance is
 * genuinely shared. DbHelper takes the application context, so the
 * provider never holds an Activity.
 */
object RepositoryProvider {
    @Volatile
    private var instance: Repository? = null

    fun get(context: Context): Repository =
        instance ?: synchronized(this) {
            instance ?: Repository(DbHelper(context.applicationContext)).also { instance = it }
        }
}

class Repository(private val dbHelper: DbHelper) {
    private val _summaries = MutableStateFlow<List<Summary>>(emptyList())
    val summaries: StateFlow<List<Summary>> = _summaries.asStateFlow()

    suspend fun refresh() = withContext(Dispatchers.IO) {
        val list = mutableListOf<Summary>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM summaries ORDER BY created_at DESC", null
        ).use { c ->
            while (c.moveToNext()) {
                val takeaways = JSONArray(c.getString(c.getColumnIndexOrThrow("takeaways")))
                    .let { arr -> List(arr.length()) { i -> arr.getString(i) } }
                list += Summary(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    title = c.getString(c.getColumnIndexOrThrow("title")),
                    category = c.getString(c.getColumnIndexOrThrow("category")),
                    source = c.getString(c.getColumnIndexOrThrow("source")),
                    sourceUrl = c.getString(c.getColumnIndexOrThrow("source_url")),
                    takeaways = takeaways,
                    summary = c.getString(c.getColumnIndexOrThrow("summary")),
                    createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                    isSample = c.getInt(c.getColumnIndexOrThrow("is_sample")) == 1,
                    isError = c.getInt(c.getColumnIndexOrThrow("is_error")) == 1,
                    errorMessage = c.getString(c.getColumnIndexOrThrow("error_message"))
                )
            }
        }
        _summaries.value = list
    }

    suspend fun insert(summary: Summary): Long = withContext(Dispatchers.IO) {
        val id = dbHelper.writableDatabase.insert("summaries", null, summary.toValues())
        refresh()
        id
    }

    suspend fun delete(id: Long) = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete("summaries", "id = ?", arrayOf(id.toString()))
        refresh()
    }

    suspend fun deleteSamples() = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete("summaries", "is_sample = 1", null)
        refresh()
    }

    /**
     * v0.1.14: failed reels/shorts are never saved to the Library — the
     * notification alone tells the user. This clears any error rows left
     * over from earlier versions (e.g. the two "Couldn't summarise this
     * reel" cards on JS's phone) when the app starts. Only is_error rows
     * are removed; samples and successful summaries are untouched.
     */
    suspend fun deleteErrors() = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete("summaries", "is_error = 1", null)
        refresh()
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.delete("summaries", null, null)
        refresh()
    }

    suspend fun updateStatus(id: Long, summary: Summary) = withContext(Dispatchers.IO) {
        dbHelper.writableDatabase.update(
            "summaries", summary.toValues(), "id = ?", arrayOf(id.toString())
        )
        refresh()
    }
}

/**
 * App preferences. The Gemini API key lives in EncryptedSharedPreferences
 * (AES256-GCM); if the encrypted store ever fails to initialise on a
 * device, we fall back to plain prefs rather than losing the key — the
 * key is the user's own, and the fallback is reported in Settings.
 */
class Prefs(context: Context) {
    private val plain: SharedPreferences =
        context.getSharedPreferences("geode_prefs", Context.MODE_PRIVATE)

    private val secure: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "geode_keys",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // Encrypted store unavailable on this device; fall back.
            keyStoreEncrypted = false
            context.getSharedPreferences("geode_keys_fallback", Context.MODE_PRIVATE)
        }
    }

    var keyStoreEncrypted: Boolean
        get() = plain.getBoolean("key_store_encrypted", true)
        private set(v) = plain.edit().putBoolean("key_store_encrypted", v).apply()

    var onboardingDone: Boolean
        get() = plain.getBoolean("onboarding_done", false)
        set(v) = plain.edit().putBoolean("onboarding_done", v).apply()

    var notificationsEnabled: Boolean
        get() = plain.getBoolean("notifications_enabled", true)
        set(v) = plain.edit().putBoolean("notifications_enabled", v).apply()

    /** "system" | "light" | "dark" */
    var theme: String
        get() = plain.getString("theme", "system") ?: "system"
        set(v) = plain.edit().putString("theme", v).apply()

    /** v0.1.40: AMOLED pitch-black dark theme. Default OFF — the
     * default dark theme is normal black (#121212). Only affects the
     * dark theme; the Light theme is unchanged. */
    var amoled: Boolean
        get() = plain.getBoolean("amoled", false)
        set(v) = plain.edit().putBoolean("amoled", v).apply()

    /** v0.1.42: last in-app update check (epoch ms). The auto-check
     * runs at most once a day; a manual "Check for updates"
     * ignores the gap. A dismissed update sheet also records the
     * check time, so it does not reappear until the next day's
     * check. */
    var lastUpdateCheckMs: Long
        get() = plain.getLong("last_update_check_ms", 0L)
        set(v) = plain.edit().putLong("last_update_check_ms", v).apply()

    fun getApiKey(): String? = secure.getString("gemini_api_key", null)?.takeIf { it.isNotBlank() }

    fun setApiKey(key: String) {
        secure.edit().putString("gemini_api_key", key.trim()).apply()
    }

    fun clearApiKey() {
        secure.edit().remove("gemini_api_key").apply()
    }

    /** Masked for display, e.g. "AQ.…x7Qa". Never log the full key. */
    fun maskedApiKey(): String? {
        val key = getApiKey() ?: return null
        if (key.length <= 8) return "••••••••"
        return key.take(3) + ".…" + key.takeLast(4)
    }
}

// v0.1.34: samples are gone entirely — the Samples object and the
// samplesSeeded pref were deleted with them. Any sample rows left
// in the DB from earlier versions are deleted on startup by
// Repository.deleteSamples() (see MainActivity). The is_sample
// column stays in the schema (dropping it would need a migration);
// it is simply never 1 any more, and the "Sample" chip in
// CategoryRow is unreachable.
//
// v0.1.42: the "Was this summary helpful?" feedback is gone too
// (JS: the votes went nowhere — nothing ever read them). The box,
// the wiring and setHelpful are deleted, and Summary no longer
// carries the field. The helpful column stays in the schema,
// DORMANT (dropping it would need a migration that risks the
// user's existing summaries); it is never read or written any
// more, and any values left in it are ignored.
