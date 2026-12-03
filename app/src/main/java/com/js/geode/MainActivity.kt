package com.js.geode

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_SUMMARY_ID = "open_summary_id"
        const val EXTRA_OPEN_API_KEY = "open_api_key"
    }

    private lateinit var prefs: Prefs
    private lateinit var repository: Repository
    private lateinit var gemini: GeminiClient

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* best-effort; the app works without it */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Edge-to-edge: content draws behind the system bars; every screen
        // then reserves its own space with statusBarsPadding() /
        // navigationBarsPadding() instead of stretching under them.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        repository = RepositoryProvider.get(this)
        gemini = GeminiClient()
        Notifications.ensureChannel(this)

        val openSummaryId = intent?.getLongExtra(EXTRA_OPEN_SUMMARY_ID, 0L) ?: 0L
        val openApiKey = intent?.getBooleanExtra(EXTRA_OPEN_API_KEY, false) ?: false

        setContent {
            GeodeApp(
                prefs = prefs,
                repository = repository,
                gemini = gemini,
                initialSummaryId = openSummaryId,
                initialOpenApiKey = openApiKey,
                requestNotificationPermission = ::requestNotificationPermission
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Notification taps carry a new summary id; recreate so the new
        // extras are picked up. Cheap and correct for v0.1.
        recreate()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

private sealed interface Screen {
    data object Library : Screen
    data object Settings : Screen
}

/** FLIP navigation state (v0.1.39): the Detail is an overlay above the
 * Library (see FlipDetail.kt), not a destination in an AnimatedContent.
 * [openSummary] is the Detail currently open (null on the Library);
 * [detailSettled] is true only when the Detail was opened from a
 * notification whose card had no measured rects — then the settled
 * DetailScreen renders instead of the overlay, and back closes
 * instantly (there is no card to morph back to). */
@Composable
private fun GeodeApp(
    prefs: Prefs,
    repository: Repository,
    gemini: GeminiClient,
    initialSummaryId: Long,
    initialOpenApiKey: Boolean,
    requestNotificationPermission: () -> Unit
) {
    val context = LocalContext.current
    // v0.1.43: the focus + keyboard handles for the card-tap open
    // (openDetail below) — read here so the open can dismiss the
    // keyboard and unfocus the search bar FIRST, before the FLIP
    // starts. Same pair rememberTapOutsideUnfocus uses (Ui.kt).
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var themePref by remember { mutableStateOf(prefs.theme) }
    // v0.1.40: AMOLED pitch-black dark theme (default off — normal
    // black is the default dark). State lives here so flipping the
    // Settings toggle recomposes GeodeTheme immediately, no restart.
    var amoled by remember { mutableStateOf(prefs.amoled) }
    // v0.1.42: in-app updater (single track, stable only — no
    // channel). pendingUpdate drives the update sheet;
    // showUpToDateDialog drives the animated up-to-date dialog
    // (manual check ONLY — the silent auto-check never opens it);
    // updateStatus is the Settings row's subtitle text for a
    // failed manual check (null = no message).
    var pendingUpdate by remember { mutableStateOf<UpdateInfo?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var showUpToDateDialog by remember { mutableStateOf(false) }
    var screen by remember { mutableStateOf<Screen>(Screen.Library) }
    var showOnboarding by remember { mutableStateOf(!prefs.onboardingDone) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All") }
    var openApiKey by remember { mutableStateOf(initialOpenApiKey) }
    var loading by remember { mutableStateOf(true) }

    // v0.1.39 (FLIP, demo rev10): the Detail is an overlay above the
    // Library — the Library never fades and stays composed underneath.
    // TWO Animatables, driven in parallel for the same flight: a
    // LINEAR progress (body alpha, title swap) and an EASED surface
    // position (surface rect, moving title, moving chips, corners).
    // OPEN: the surface runs an emphasized TWEEN (400ms). CLOSE: the
    // surface runs the v0.1.38 spring (0.8/380) so the card overshoots
    // slightly and settles with the small bounce JS liked. The close
    // completes when BOTH the linear progress and the spring have
    // landed. Back reverses mid-flight (the close cancels the open's
    // job and re-drives both values from their current positions).
    // Forward taps while a flight is in flight are ignored (flipBusy),
    // never queued, so a second tap can never strand a card.
    val progress = remember { Animatable(0f) }
    val surfaceE = remember { Animatable(0f) }
    var cardRect by remember { mutableStateOf<Rect?>(null) }
    var titleRect by remember { mutableStateOf<Rect?>(null) }
    var chipRect by remember { mutableStateOf<Rect?>(null) }
    // The card-date fade (rev10 fix 2): JS rejected the rev9
    // stationary fading date ("it just stupidly stays there and fades
    // on the spot"). The date is NOT a moving element and NOT a
    // stationary element in the surface — it lives only on the card.
    // This Animatable drives the OPEN card's date alpha: snapped to 0
    // the moment a tap starts the open (instant removal), and animated
    // back to 1 over ~120ms AFTER the close has fully completed (a
    // quick fade-in, almost instant, never a pop). Initial 1, so a
    // fresh launch shows every date.
    val dateFade = remember { Animatable(1f) }
    // The last card that was opened (rev10 fix 2): the dateFade above
    // is a single value, so it must keep driving the card's date
    // AFTER the close sets openSummary to null — otherwise the date
    // would pop to full opacity the moment the close ends.
    // lastOpenedId persists across the close, so the card's date stays
    // on dateFade until the fade completes.
    var lastOpenedId by remember { mutableStateOf<Long?>(null) }
    var rootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var flipBusy by remember { mutableStateOf(false) }
    var closeJob by remember { mutableStateOf<Job?>(null) }
    var openSummary by remember { mutableStateOf<Summary?>(null) }
    var detailSettled by remember { mutableStateOf(false) }

    // v0.1.39: card rect registry — every composed card reports its
    // rects here on every layout pass (plain map, NOT state, so
    // reporting never triggers recomposition — scrolling stays cheap).
    // A notification open reads it to grow from the card even though
    // no tap measured it. Entries for deleted summaries go stale but
    // are harmless (keyed by id, tiny, never read for a missing id).
    val cardRects = remember { mutableMapOf<Long, Triple<Rect, Rect, Rect>>() }

    fun openDetail(summary: Summary, card: Rect, title: Rect, chip: Rect) {
        if (flipBusy || openSummary != null) return
        // v0.1.43 (JS 2026-11-30, after 11 days of daily use): tapping
        // a card while the search (or paste-a-link) field is focused
        // left the keyboard UP over the Detail, and on return the
        // field was STILL in focus. The tap never reached
        // TapOutsideUnfocus: the card's combinedClickable consumes
        // the gesture, so the container's detectTapGestures onTap
        // never fires and its dismiss (hide + clearFocus) never runs.
        // Dismiss FIRST, then open: clearFocus() drops whichever
        // field is focused — search or paste, both are covered by
        // construction, no per-field code — and hide() starts the
        // IME sliding down immediately, so the keyboard is going
        // down as the 400ms FLIP opens and the field is unfocused
        // when the user comes back. Both calls are synchronous
        // no-ops when nothing is focused, so a tap with no keyboard
        // behaves exactly as before — no delay, no flicker. Placed
        // after the flipBusy/openSummary guard so an ignored tap
        // (a flight already in progress) has no side effect. No
        // re-focus risk on return: there is no FocusRequester and
        // no requestFocus anywhere in the app, so nothing can
        // re-grab focus when the Detail closes.
        focusManager.clearFocus()
        keyboardController?.hide()
        closeJob?.cancel()
        flipBusy = true
        cardRect = card
        titleRect = title
        chipRect = chip
        lastOpenedId = summary.id
        detailSettled = false
        closeJob = scope.launch {
            // Snap first, THEN show the overlay — so its first frame
            // is progress 0 (surface on the card, invisible), never a
            // stale progress value flashing the Detail.
            // REV10 fix 2: the card date is INSTANTLY removed the
            // moment the tap starts the open — snapped to 0 here,
            // before the overlay even shows. No fade, no morph.
            dateFade.snapTo(0f)
            progress.snapTo(0f)
            surfaceE.snapTo(0f)
            openSummary = summary
            // TWO values, one flight, same duration: the LINEAR
            // progress (body alpha, title swap) and the EASED surface
            // position (surface/title/corner). The surface runs on
            // the emphasized tween, so the open is E(t/T).
            coroutineScope {
                launch { progress.animateTo(1f, tween(durationMillis = FLIP_DURATION_MS, easing = LinearEasing)) }
                launch { surfaceE.animateTo(1f, tween(durationMillis = FLIP_DURATION_MS, easing = emphasizedEasing)) }
            }
            flipBusy = false
        }
    }

    fun closeDetail() {
        if (openSummary == null) return
        if (detailSettled) {
            // Settled fallback Detail (notification open with no card
            // rects): there is no card to morph back to, so close
            // instantly — no flight, no snap to a wrong card.
            closeJob?.cancel()
            flipBusy = false
            scope.launch {
                progress.snapTo(0f)
                surfaceE.snapTo(0f)
                openSummary = null
                detailSettled = false
                dateFade.snapTo(1f)
            }
            return
        }
        closeJob?.cancel()
        flipBusy = true
        closeJob = scope.launch {
            // The close is the EXACT mirror of the open for the LINEAR
            // progress (body alpha, title swap) — same duration,
            // scaled by the remaining progress, same profile. The
            // EASED surface position, though, now runs on Geode
            // v0.1.38's spring (dampingRatio 0.8, stiffness 380),
            // slightly underdamped, so the card overshoots a touch
            // past its resting size and settles back with the small
            // bounce JS liked "when it comes back down". The OPEN keeps
            // the emphasized tween; only the CLOSE gets the spring,
            // where the bounce lives. The spring has no fixed duration
            // — it settles in ~380ms at 1x — and the close completes
            // when BOTH the linear progress and the spring have landed.
            val dur = (FLIP_DURATION_MS * progress.value).toInt().coerceAtLeast(16)
            coroutineScope {
                launch { progress.animateTo(0f, tween(durationMillis = dur, easing = LinearEasing)) }
                launch { surfaceE.animateTo(0f, spatialExpressiveSpring()) }
            }
            openSummary = null
            flipBusy = false
            // REV10 fix 2: the card date fades in AFTER the close
            // is fully done — not during it. Quick (~120ms), almost
            // instant, but a fade, never a pop. flipBusy is already
            // false, so a tap during the fade cancels this (openDetail
            // cancels closeJob) and snaps the date to 0.
            dateFade.animateTo(1f, tween(120))
        }
    }

    fun closeDetailInstant() {
        // Used when leaving for Settings from a Detail (Add API key):
        // the Detail closes instantly, no flight, and Settings opens.
        // (v0.1.38 did the same via an instant AnimatedContent
        // transition; the FLIP equivalent is a snap.)
        closeJob?.cancel()
        flipBusy = false
        scope.launch {
            progress.snapTo(0f)
            surfaceE.snapTo(0f)
            openSummary = null
            detailSettled = false
            dateFade.snapTo(1f)
        }
    }

    fun openDetailInstant(summary: Summary, card: Rect, title: Rect, chip: Rect) {
        // Notification open, overlay path: no flight — settled
        // immediately, progress = 1, surfaceE = 1, bodyAlpha = 1.
        // Back from it morphs back normally with the FLIP close
        // (the rects captured here are the close's target).
        if (openSummary != null) return
        closeJob?.cancel()
        flipBusy = false
        cardRect = card
        titleRect = title
        chipRect = chip
        lastOpenedId = summary.id
        detailSettled = false
        scope.launch {
            dateFade.snapTo(0f)
            progress.snapTo(1f)
            surfaceE.snapTo(1f)
            openSummary = summary
        }
    }

    fun openDetailSettled(summary: Summary) {
        // Notification open, settled fallback: the card has no
        // measured rects (filtered out or scrolled off-screen), so
        // there is nothing to grow from — render the settled Detail
        // instead of morphing from nothing. Back closes instantly.
        if (openSummary != null) return
        closeJob?.cancel()
        flipBusy = false
        lastOpenedId = summary.id
        detailSettled = true
        scope.launch {
            dateFade.snapTo(0f)
            progress.snapTo(1f)
            surfaceE.snapTo(1f)
            openSummary = summary
        }
    }

    // v0.1.34: predictive back for Settings -> Library (item 7). The
    // gesture's progress lives in an Animatable so the Settings overlay
    // can follow the finger (translation) and settle — slide off on
    // commit, spring back on cancel. `settingsExitInstant` makes the
    // overlay's AnimatedVisibility exit instant when the removal follows
    // a gesture commit: the overlay is already off-screen by then, so
    // the exit must not replay the slide + fade from rest.
    // v0.1.35: direction — Settings ALWAYS exits to the RIGHT on back
    // (it entered from the right), so the Library is always revealed
    // from the LEFT, whichever edge the swipe started from. The
    // v0.1.34 code followed the finger (right-edge swipes moved
    // Settings left, revealing the Library from the right) — JS
    // reported the preview growing from the wrong side. The swipe edge
    // no longer steers the direction.
    // v0.1.35: flash fix — the gesture state is reset when Settings is
    // ENTERED, not when leaving it. The v0.1.34 reset ran on returning
    // to the Library, snapping the translation back to 0 while the
    // overlay was still exiting (1ms fade) — one frame of Settings at
    // full opacity in its normal position, i.e. the flash JS saw.
    // Resetting on entry means the overlay is at opacity ~0 (fading
    // in) when the snap happens, so the jump is invisible, and the
    // exiting overlay is never touched.
    val settingsBackAnim = remember { Animatable(0f) }
    var settingsExitInstant by remember { mutableStateOf(false) }
    LaunchedEffect(screen) {
        if (screen is Screen.Settings) {
            settingsBackAnim.snapTo(0f)
            settingsExitInstant = false
        }
    }

    // v0.1.15: WhatsApp-style selection, hoisted here so the BackHandler
    // can exit selection first (first back press clears the selection;
    // only a second back press navigates away).
    var selectedIds by remember { mutableStateOf(setOf<Long>()) }

    // Hoisted library state (v0.1.4): both live in GeodeApp so they survive
    // the Detail round-trip. The LazyListState keeps the scroll position
    // when coming back from a card; `libraryEntered` makes the staggered
    // entrance play once per session instead of replaying on every return.
    val libraryListState = rememberLazyListState()
    var libraryEntered by remember { mutableStateOf(false) }

    val summaries by repository.summaries.collectAsState()

    // Startup: one-time migrations + cleanup, then load.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            // v0.1.34: samples are gone entirely — delete any sample
            // rows left over from earlier versions, so the next update
            // is fully sample-free, not just clean for new installs.
            // Idempotent: a no-op once no sample rows remain.
            repository.deleteSamples()
            // v0.1.14: failed shares are never saved to the Library, so
            // clear any error rows left over from earlier versions.
            repository.deleteErrors()
            // v0.1.34: sweep dead leftovers (the WebView profile dir
            // from v0.1.20–v0.1.30 is the prime suspect for the ~40 MB
            // of user data); the freed bytes go to logcat.
            StartupCleanup.run(context)
            repository.refresh()
        }
        loading = false
    }

    // v0.1.42: silent auto update check — at most once a day
    // (prefs.lastUpdateCheckMs), only once the Library is loaded
    // and onboarding is done, so the sheet never appears over
    // onboarding. A 404 (version.json does not exist yet — no
    // stable published) is "up to date", not an error, and any
    // failure (no network, bad JSON) fails SILENTLY: no popup,
    // no toast, and the check time is NOT recorded, so the next
    // launch retries. A dismissed sheet is not re-shown until
    // the next day's check (the dismissal records the check
    // time — see the sheet's onLater / onDismiss below).
    LaunchedEffect(loading, showOnboarding) {
        if (loading || showOnboarding) return@LaunchedEffect
        if (System.currentTimeMillis() - prefs.lastUpdateCheckMs < 24L * 60 * 60 * 1000) return@LaunchedEffect
        when (val result = checkForUpdate(context)) {
            is UpdateCheckResult.Available -> {
                prefs.lastUpdateCheckMs = System.currentTimeMillis()
                pendingUpdate = result.info
            }
            is UpdateCheckResult.UpToDate -> prefs.lastUpdateCheckMs = System.currentTimeMillis()
            else -> { /* silent — retry next launch */ }
        }
    }

    // v0.1.42: manual "Check for updates" (Settings → UPDATES).
    // Ignores the once-a-day gap and any dismissal. An available
    // update opens the sheet; up to date opens the animated
    // dialog; a failure shows as subtitle text in Settings.
    fun manualUpdateCheck() {
        if (checkingUpdate) return
        checkingUpdate = true
        updateStatus = null
        scope.launch {
            when (val result = checkForUpdate(context)) {
                is UpdateCheckResult.Available -> {
                    prefs.lastUpdateCheckMs = System.currentTimeMillis()
                    pendingUpdate = result.info
                }
                is UpdateCheckResult.UpToDate -> {
                    prefs.lastUpdateCheckMs = System.currentTimeMillis()
                    showUpToDateDialog = true
                }
                is UpdateCheckResult.NoNetwork -> updateStatus = "Couldn't check — no connection"
                is UpdateCheckResult.Failed -> updateStatus = "Couldn't check — try again later"
            }
            checkingUpdate = false
        }
    }

    // v0.1.39: background Detail warm-up — the first Detail open was
    // laggy on the latest demo because the Detail content had never
    // been composed (first composition + JIT + shader compile on tap).
    // This composes the full Detail content once, hidden, after the
    // Library settles, so the cost is paid while the user is idle on
    // the Library — not on tap. 0-size + alpha 0: nothing is drawn,
    // nothing is tappable, no window, no visual change. No-op
    // callbacks (share / copy / delete are never reachable while
    // hidden). It warms the first-composition + JIT + layout cost of
    // DetailTopBar, the header (CategoryRow + title) and
    // DetailBodyContent; it does NOT warm the first-draw shader
    // compile (alpha 0 skips the draw), so the very first open may
    // still pay a small draw cost — the composition cost, the dominant
    // part of the lag, is paid here.
    var detailWarmedUp by remember { mutableStateOf(false) }
    LaunchedEffect(loading, summaries.isNotEmpty()) {
        if (!loading && summaries.isNotEmpty() && !detailWarmedUp) {
            delay(400)
            detailWarmedUp = true
        }
    }

    // v0.1.39: notification opens. The Detail opens INSTANTLY —
    // settled full-screen, no flight. The card's rects come from the
    // registry (reported by the Library on layout); a new summary is
    // newest-first, so its card is at the top of the list. Give the
    // first frames a chance to land the rects (up to ~200ms), and
    // require the card to be at least partially on-screen — a stale
    // rect for a scrolled-off card would grow from the wrong place.
    // With no usable rects, the settled Detail renders instead (back
    // closes instantly). Back from an instant open morphs back
    // normally with the FLIP close.
    var pendingNotificationId by remember { mutableStateOf(initialSummaryId) }
    LaunchedEffect(loading, summaries) {
        val id = pendingNotificationId
        if (!loading && id != 0L) {
            val found = summaries.firstOrNull { it.id == id }
            if (found != null && openSummary == null) {
                var rects: Triple<Rect, Rect, Rect>? = null
                for (i in 0 until 12) {
                    rects = cardRects[id]
                    if (rects != null) break
                    delay(16)
                }
                val rootH = rootCoords?.size?.height
                val onScreen = rects != null &&
                    (rootH == null || (rects.first.top < rootH && rects.first.bottom > 0))
                if (rects != null && onScreen) {
                    openDetailInstant(found, rects.first, rects.second, rects.third)
                } else {
                    openDetailSettled(found)
                }
            }
            pendingNotificationId = 0L
        }
    }

    // The Detail target was deleted elsewhere (selection delete, or the
    // notification target gone): close instantly — there is no card to
    // morph back to. If a flight is in progress (flipBusy), do NOT
    // interfere: the close already running morphs to the card's
    // captured rects and lands cleanly, and the overlay uncomposes
    // onto a Library without that card.
    LaunchedEffect(summaries, openSummary) {
        val open = openSummary ?: return@LaunchedEffect
        if (summaries.none { it.id == open.id } && !flipBusy) {
            closeJob?.cancel()
            flipBusy = false
            scope.launch {
                progress.snapTo(0f)
                surfaceE.snapTo(0f)
                openSummary = null
                detailSettled = false
                dateFade.snapTo(1f)
            }
        }
    }

    // Status/navigation-bar icons must stay legible: dark icons on light
    // theme, light icons on dark theme. Updated whenever the theme changes.
    val view = androidx.compose.ui.platform.LocalView.current
    val darkTheme = when (themePref) {
        "light" -> false
        "dark" -> true
        else -> androidx.compose.foundation.isSystemInDarkTheme()
    }
    androidx.compose.runtime.SideEffect {
        val window = (context as? android.app.Activity)?.window ?: return@SideEffect
        androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !darkTheme
            isAppearanceLightNavigationBars = !darkTheme
        }
    }

    GeodeTheme(themePref = themePref, amoled = amoled) {
        if (showOnboarding) {
            OnboardingScreen(
                prefs = prefs,
                gemini = gemini,
                requestNotificationPermission = requestNotificationPermission,
                onFinish = {
                    showOnboarding = false
                    screen = Screen.Library
                }
            )
            return@GeodeTheme
        }
        if (loading) {
            Box(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.onBackground)
            }
            return@GeodeTheme
        }

        // v0.1.15: back exits selection first (clears it, stays on the
        // Library); only with nothing selected does it navigate. The
        // Detail back path bypasses flipBusy, so a back press mid-grow
        // reverses the flight immediately.
        // v0.1.34: Settings back is NOT handled here any more — the
        // PredictiveBackHandler below owns it (gesture progress +
        // commit/cancel). The selection-exit only makes sense on the
        // Library, so the enabled condition says so explicitly.
        BackHandler(enabled = (selectedIds.isNotEmpty() && screen is Screen.Library) || openSummary != null) {
            when {
                selectedIds.isNotEmpty() -> selectedIds = emptySet()
                openSummary != null -> closeDetail()
            }
        }

        // v0.1.34: predictive back, Settings -> Library only (item 7).
        // The gesture's progress drives the Settings overlay's
        // translation — it slides with the finger while the Library,
        // already composed underneath, is revealed. On commit the
        // overlay slides the rest of the way off and the navigation
        // happens; on cancel it springs back. A plain back-button press
        // completes the flow with no progress events, so it still
        // navigates (with a short slide-off). The Detail back path is
        // untouched — it keeps its own cancellable-flight behaviour.
        // v0.1.35: the overlay ALWAYS slides to the RIGHT on back
        // (it entered from the right), so the Library is revealed from
        // the LEFT — whichever edge the swipe started from. The
        // v0.1.34 code followed the finger, so a right-edge swipe
        // moved Settings left and the Library preview grew from the
        // right (JS's report).
        PredictiveBackHandler(enabled = screen is Screen.Settings) { progress ->
            try {
                progress.collect { event ->
                    settingsBackAnim.snapTo(event.progress)
                }
                // Committed: slide the overlay the rest of the way off,
                // then navigate. The overlay exits instantly — it is
                // already off-screen — and the Library underneath is
                // simply revealed; no AnimatedContent transition runs.
                settingsBackAnim.animateTo(1f, tween(150))
                settingsExitInstant = true
                screen = Screen.Library
            } catch (e: CancellationException) {
                // Cancelled: spring the overlay back into place. The
                // handler's coroutine is cancelled here, so the settle
                // runs in NonCancellable or it would never animate.
                withContext(NonCancellable) {
                    settingsBackAnim.animateTo(0f, spring())
                }
            }
        }

        // v0.1.39 (FLIP): the Library stays composed underneath at all
        // times — it never fades. The Detail lives in the FLIP overlay
        // above it (or, for a notification open with no card rects, in
        // the settled DetailScreen). The Settings overlay sits above
        // both. The warm-up composes hidden at the end.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .onGloballyPositioned { rootCoords = it }
        ) {
            LibraryScreen(
                summaries = summaries,
                query = query,
                onQueryChange = { query = it },
                filter = filter,
                onFilterChange = { filter = it },
                onOpenDetail = { summary, card, title, chip -> openDetail(summary, card, title, chip) },
                onOpenSettings = { screen = Screen.Settings },
                onSummariseLink = { link ->
                    val match = ShareGate.firstMatch(link) ?: return@LibraryScreen
                    PendingQueue.append(context, match.url, match.source)
                    SummaryService.start(context, match.url, match.source)
                    Toast.makeText(context, "Reel sent to Geode", Toast.LENGTH_SHORT).show()
                },
                // v0.1.15: selection actions. Share sends the selected
                // summaries as text (same formatForShare text as Detail);
                // Copy is single-card only; Delete runs after the confirm
                // dialog in LibraryScreen and clears the selection.
                selectedIds = selectedIds,
                onToggleSelect = { id ->
                    selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
                },
                onLongPressCard = { id -> selectedIds = selectedIds + id },
                onClearSelection = { selectedIds = emptySet() },
                onShareSelected = {
                    val selected = summaries.filter { it.id in selectedIds }
                    if (selected.isNotEmpty()) {
                        val text = selected.joinToString("\n\n— — —\n\n") { formatForShare(it) }
                        context.startActivity(
                            Intent.createChooser(
                                Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, text)
                                },
                                "Share summaries"
                            )
                        )
                    }
                },
                onCopySelected = {
                    val selected = summaries.firstOrNull { it.id in selectedIds }
                    if (selected != null) {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText("Geode summary", formatForShare(selected))
                        )
                        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                    }
                },
                onDeleteSelected = { ids ->
                    scope.launch {
                        ids.forEach { repository.delete(it) }
                    }
                    selectedIds = emptySet()
                    Toast.makeText(
                        context,
                        if (ids.size == 1) "Summary deleted" else "${ids.size} summaries deleted",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                listState = libraryListState,
                entered = libraryEntered,
                markEntered = { libraryEntered = true },
                rootCoords = rootCoords,
                openSummary = openSummary,
                flipProgress = progress.value,
                flipSurfaceE = surfaceE.value,
                dateFadeValue = dateFade.value,
                lastOpenedId = lastOpenedId,
                onCardRects = { id, card, title, chip -> cardRects[id] = Triple(card, title, chip) }
            )

            // The FLIP overlay: composed ONLY while the flight has
            // actually started (rev5 fix 3) — at progress 0 AND
            // surfaceE 0 the overlay is not composed at all, so nothing
            // can cover the card. The overlay appears on the first
            // animation frame (progress > 0) and the slot measurements
            // + computed fallbacks cover it from there.
            val detailSummary = openSummary
            val detailCard = cardRect
            val detailTitle = titleRect
            val detailChip = chipRect
            if (detailSummary != null && detailSettled) {
                DetailScreen(
                    summary = detailSummary,
                    onBack = { closeDetail() },
                    onDelete = {
                        scope.launch { repository.delete(detailSummary.id) }
                        closeDetail()
                    },
                    onRetry = {
                        SummaryService.start(
                            context = context,
                            url = detailSummary.sourceUrl,
                            source = runCatching {
                                Source.valueOf(detailSummary.source.uppercase())
                            }.getOrDefault(Source.INSTAGRAM),
                            deleteErrorId = detailSummary.id
                        )
                        closeDetail()
                    },
                    onAddApiKey = {
                        openApiKey = true
                        closeDetailInstant()
                        screen = Screen.Settings
                    }
                )
            } else if (detailSummary != null && detailCard != null && detailTitle != null && detailChip != null &&
                (progress.value != 0f || surfaceE.value != 0f)
            ) {
                FlipDetailOverlay(
                    summary = detailSummary,
                    cardRect = detailCard,
                    titleRect = detailTitle,
                    chipRect = detailChip,
                    progress = progress.value,
                    onBack = { closeDetail() },
                    surfaceEased = surfaceE.value,
                    onDelete = {
                        scope.launch { repository.delete(detailSummary.id) }
                        closeDetail()
                    },
                    onRetry = {
                        SummaryService.start(
                            context = context,
                            url = detailSummary.sourceUrl,
                            source = runCatching {
                                Source.valueOf(detailSummary.source.uppercase())
                            }.getOrDefault(Source.INSTAGRAM),
                            deleteErrorId = detailSummary.id
                        )
                        closeDetail()
                    },
                    onAddApiKey = {
                        openApiKey = true
                        closeDetailInstant()
                        screen = Screen.Settings
                    }
                )
            }

            // v0.1.34: Settings as an overlay above the Library (item 7).
            // The Library stays composed underneath, so the predictive-back
            // gesture can slide Settings aside and reveal it. The settled
            // (non-gesture) enter/exit is the same slide + fade the
            // AnimatedContent used to give Settings <-> Library.
            AnimatedVisibility(
                visible = screen is Screen.Settings,
                enter = slideInHorizontally(tween(300)) { 32 } + fadeIn(tween(300)),
                exit = if (settingsExitInstant) fadeOut(tween(1))
                // v0.1.35: the settled exit slides RIGHT (+32), mirroring
                // the enter (Settings entered from the right). The v0.1.34
                // exit slid LEFT (-32), so tapping the back arrow sent
                // Settings the wrong way and the Library preview grew from
                // the right.
                else (slideOutHorizontally(tween(300)) { 32 } + fadeOut(tween(250))),
                label = "settingsOverlay"
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            // The gesture drives this: the overlay always
                            // slides to the RIGHT as the back progresses,
                            // revealing the Library from the LEFT — it is
                            // heading back where it came from (the right).
                            translationX = settingsBackAnim.value * size.width
                        }
                ) {
                    SettingsScreen(
                        prefs = prefs,
                        gemini = gemini,
                        repository = repository,
                        onBack = { screen = Screen.Library },
                        onOpenApiKey = openApiKey,
                        onApiKeyChanged = { openApiKey = false },
                        onThemeChanged = { themePref = it },
                        onAmoledChanged = { amoled = it },
                        onCheckForUpdates = { manualUpdateCheck() },
                        checkingUpdate = checkingUpdate,
                        updateStatus = updateStatus
                    )
                }
            }

            // v0.1.42: in-app update sheet (single track, stable
            // only) + up-to-date dialog. The sheet is non-blocking:
            // dismissing it ("Later" or scrim/back) records the
            // check time, so it does not reappear until the next
            // day's auto-check. The dialog opens ONLY from a manual
            // check — the silent auto-check never opens it.
            val update = pendingUpdate
            if (update != null) {
                UpdateSheet(
                    info = update,
                    currentVersionName = installedVersionName(context),
                    onLater = {
                        prefs.lastUpdateCheckMs = System.currentTimeMillis()
                        pendingUpdate = null
                    },
                    onDismiss = {
                        prefs.lastUpdateCheckMs = System.currentTimeMillis()
                        pendingUpdate = null
                    }
                )
            }
            if (showUpToDateDialog) {
                UpToDateDialog(
                    versionName = installedVersionName(context),
                    onDismiss = { showUpToDateDialog = false }
                )
            }

            // v0.1.39: background Detail warm-up (see the LaunchedEffect
            // above). Composes the full Detail content once, hidden,
            // after the Library settles — 0-size + alpha 0, so nothing
            // is drawn and nothing is tappable. Same content the FLIP
            // overlay shows (top bar + header + body), so the first
            // real open reuses the warmed composition + JIT instead of
            // paying the first-composition cost on tap.
            if (detailWarmedUp) {
                val warmSummary = summaries.firstOrNull()
                if (warmSummary != null) {
                    Column(
                        modifier = Modifier
                            .size(0.dp)
                            .alpha(0f)
                    ) {
                        DetailTopBar(
                            summary = warmSummary,
                            onBack = {},
                            onDeleteClick = {}
                        )
                        Column(
                            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 0.dp, bottom = 8.dp)
                        ) {
                            CategoryRow(warmSummary.category, warmSummary.source, warmSummary.isSample)
                            Spacer(Modifier.height(8.dp))
                            Box(Modifier.padding(start = 0.dp, end = 32.dp)) {
                                Text(
                                    warmSummary.title,
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                        }
                        DetailBodyContent(
                            summary = warmSummary,
                            onRetry = {},
                            onAddApiKey = {},
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}
