package com.js.geode

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ------------------------------------------------------------------ library
@Composable
fun LibraryScreen(
    summaries: List<Summary>,
    query: String,
    onQueryChange: (String) -> Unit,
    filter: String,
    onFilterChange: (String) -> Unit,
    onOpenDetail: (Summary, Rect, Rect, Rect) -> Unit,
    onOpenSettings: () -> Unit,
    onSummariseLink: (String) -> Unit,
    // v0.1.15: WhatsApp-style selection, hoisted in GeodeApp so the
    // BackHandler can exit selection first. Long-press enters selection;
    // taps toggle while selecting; the top bar switches to the count +
    // actions (Share, Copy on single, Delete) and the first back press
    // exits selection instead of navigating away.
    selectedIds: Set<Long>,
    onToggleSelect: (Long) -> Unit,
    onLongPressCard: (Long) -> Unit,
    onClearSelection: () -> Unit,
    onShareSelected: () -> Unit,
    onCopySelected: () -> Unit,
    onDeleteSelected: (Set<Long>) -> Unit,
    // Hoisted from GeodeApp (v0.1.4): the list state survives the Detail
    // round-trip so scroll position is kept, and `entered` survives too
    // so the staggered entrance plays once per session, never on return.
    listState: LazyListState,
    entered: Boolean,
    markEntered: () -> Unit,
    // v0.1.39 (FLIP): the FLIP overlay's inputs, hoisted in GeodeApp.
    // [rootCoords] is the root Box's coordinates — the card measures
    // its own / title's / chip row's rects into this space on tap.
    // [openSummary] is the Detail currently open (null on the Library).
    // [flipProgress] / [flipSurfaceE] are the flight's two Animatables
    // (linear progress + eased surface position); the card title hides
    // while either is non-zero (atomic swap). [dateFadeValue] drives
    // the last-opened card's date alpha (0 the moment a tap starts
    // the open, fading back to 1 only after the close completes);
    // [lastOpenedId] says which card it drives. [onCardRects] reports
    // every composed card's rects into GeodeApp's registry, so a
    // notification open can grow from the card even though no tap
    // measured it (the registry is a plain map, not state, so
    // scrolling never triggers recomposition).
    rootCoords: LayoutCoordinates?,
    openSummary: Summary?,
    flipProgress: Float,
    flipSurfaceE: Float,
    dateFadeValue: Float,
    lastOpenedId: Long?,
    onCardRects: (Long, Rect, Rect, Rect) -> Unit
) {
    val n = LocalNeutral.current
    var linkText by remember { mutableStateOf("") }
    var linkError by remember { mutableStateOf<String?>(null) }
    // v0.1.15: delete confirm — every selection delete goes through this
    // dialog first (same pattern as DetailScreen's delete dialog). No
    // trash bin: the confirm gate is the protection, and a deleted
    // summary is re-created in seconds by sharing the reel again.
    var showDeleteDialog by remember { mutableStateOf(false) }
    if (showDeleteDialog && selectedIds.isNotEmpty()) {
        val count = selectedIds.size
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = {
                Text(
                    if (count == 1) "Delete 1 summary?" else "Delete $count summaries?",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = { Text("This can't be undone.", style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(
                    onClick = { showDeleteDialog = false; onDeleteSelected(selectedIds) },
                    modifier = Modifier.pressScale()
                ) {
                    Text("Delete", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }, modifier = Modifier.pressScale()) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        )
    }
    // Tap-elsewhere unfocus (v0.1.11, bug #4): the shared helper covers
    // both fields on this screen — Search and Paste-a-link.
    val unfocus = rememberTapOutsideUnfocus()

    // Cached per (summaries, filter, query): typing in search or toggling
    // a filter used to re-filter the whole list on every recomposition.
    val filtered = remember(summaries, filter, query) {
        summaries.filter { s ->
            (filter == "All" || s.category.equals(filter, ignoreCase = true)) &&
                (query.isBlank() ||
                    s.title.contains(query, ignoreCase = true) ||
                    s.summary.contains(query, ignoreCase = true) ||
                    s.takeaways.any { it.contains(query, ignoreCase = true) })
        }
    }

    // First appearance only: flip `entered` once, after the first frame,
    // so the stagger runs. On return from Detail `entered` is already
    // true (it lives in GeodeApp), so the cards just appear — no replay.
    if (!entered) {
        LaunchedEffect(Unit) { markEntered() }
    }
    val enterOffsetPx = enterSlideOffsetPx()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .then(unfocus.containerModifier())
    ) {
        // Header — normal, or the selection top bar (v0.1.15).
        if (selectedIds.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClearSelection, modifier = Modifier.size(48.dp).pressScale()) {
                    Icon(Icons.Filled.Close, contentDescription = "Clear selection")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (selectedIds.size == 1) "1 selected" else "${selectedIds.size} selected",
                        style = MaterialTheme.typography.headlineMedium
                    )
                    Text(
                        "Tap cards to select more",
                        style = MaterialTheme.typography.bodySmall,
                        color = n.secondaryText
                    )
                }
                // Single: Share, Copy, Delete. Multi: Share, Delete —
                // Copy drops out (copying several summaries at once makes
                // no sense). No three-dots menu: not enough options.
                IconButton(onClick = onShareSelected, modifier = Modifier.size(48.dp).pressScale()) {
                    Icon(Icons.Filled.Share, contentDescription = "Share selected")
                }
                if (selectedIds.size == 1) {
                    IconButton(onClick = onCopySelected, modifier = Modifier.size(48.dp).pressScale()) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy selected")
                    }
                }
                IconButton(onClick = { showDeleteDialog = true }, modifier = Modifier.size(48.dp).pressScale()) {
                    Icon(Icons.Filled.Delete, contentDescription = "Delete selected")
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 8.dp, top = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Library", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        if (summaries.isEmpty()) "Your saved summaries live here"
                        else "${summaries.size} ${if (summaries.size == 1) "summary" else "summaries"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = n.secondaryText
                    )
                }
                IconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp).pressScale()) {
                    Icon(Icons.Filled.Settings, contentDescription = "Settings")
                }
            }
        }

        // Search.
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text("Search summaries…") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = if (query.isNotBlank()) {
                { IconButton(onClick = { onQueryChange("") }, modifier = Modifier.pressScale()) { Icon(Icons.Filled.Close, contentDescription = "Clear search") } }
            } else null,
            singleLine = true,
            shape = CardShape,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .then(unfocus.fieldModifier("search")),
            colors = geodeTextFieldColors()
        )
        Spacer(Modifier.height(12.dp))

        // Filter chips.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Category.ALL.forEach { label ->
                FilterChip(label, selected = filter == label, onClick = { onFilterChange(label) })
            }
        }
        Spacer(Modifier.height(16.dp))

        if (filtered.isEmpty() && query.isBlank() && filter == "All") {
            // Empty state + paste-a-link entry point.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(n.surface)
                        .border(1.dp, n.border, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(32.dp), tint = n.secondaryText)
                }
                Spacer(Modifier.height(16.dp))
                Text("No summaries yet", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Share a reel from Instagram, Facebook, or YouTube Shorts — " +
                        "or paste a link below — and its summary will appear here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = n.secondaryText,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.height(24.dp))
                PasteLinkRow(
                    value = linkText,
                    onValueChange = { linkText = it; linkError = null },
                    error = linkError,
                    onSubmit = {
                        val match = ShareGate.firstMatch(linkText)
                        if (match == null) {
                            linkError = "That doesn't look like a reel or Shorts link. " +
                                "Paste an Instagram, Facebook, or YouTube Shorts link."
                        } else {
                            onSummariseLink(linkText)
                            linkText = ""
                        }
                    },
                    unfocus = unfocus
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 24.dp, end = 24.dp, bottom = 24.dp
                )
            ) {
                // Paste-a-link row at the top when the library is not empty.
                item(key = "paste", contentType = "paste") {
                    PasteLinkRow(
                        value = linkText,
                        onValueChange = { linkText = it; linkError = null },
                        error = linkError,
                        onSubmit = {
                            val match = ShareGate.firstMatch(linkText)
                            if (match == null) {
                                linkError = "That doesn't look like a reel or Shorts link. " +
                                    "Paste an Instagram, Facebook, or YouTube Shorts link."
                            } else {
                                onSummariseLink(linkText)
                                linkText = ""
                            }
                        },
                        unfocus = unfocus
                    )
                }
                if (filtered.isEmpty()) {
                    item(key = "empty", contentType = "empty") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Nothing matches", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Try a different search or filter.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = n.secondaryText
                            )
                        }
                    }
                }
                // itemsIndexed (not indexOf per item — that was O(n^2) on
                // every list composition) with stable keys + contentType,
                // so scrolling/filtering only recomposes the cards that
                // actually changed instead of the whole visible list.
                itemsIndexed(filtered, key = { _, s -> s.id }, contentType = { _, _ -> "card" }) { idx, summary ->
                    AnimatedVisibility(
                        visible = entered,
                        enter = fadeIn(tween(300, delayMillis = (idx.coerceIn(0, 8)) * 60)) +
                            slideInVertically(tween(300, delayMillis = (idx.coerceIn(0, 8)) * 60)) { enterOffsetPx }
                    ) {
                        LibraryCard(
                            summary = summary,
                            rootCoords = rootCoords,
                            // Atomic swap, card side: the title hides the
                            // same frame the moving title appears (the
                            // flight has started), and comes back the
                            // frame the flight lands at progress 0 AND
                            // surfaceE 0. It stays hidden until BOTH are
                            // at 0 (rev3 fix 2 + rev5 fix 4: != 0, not
                            // > 0 — the close spring overshoots below 0,
                            // and a > 0 test would let the card title
                            // reappear mid-overshoot while the moving
                            // title is still settling, i.e. a snap).
                            hideTitle = openSummary?.id == summary.id &&
                                (flipProgress != 0f || flipSurfaceE != 0f),
                            // The card date (rev10 fix 2): only the
                            // LAST-OPENED card's date rides dateFade —
                            // snapped to 0 the moment a tap starts the
                            // open (instant removal), fading back in
                            // over ~120ms only after the close has fully
                            // completed. Every other card's date is
                            // always fully visible.
                            dateAlpha = if (summary.id == lastOpenedId) dateFadeValue else 1f,
                            onCardRects = { card, title, chip -> onCardRects(summary.id, card, title, chip) },
                            // v0.1.15: in selection mode a tap toggles the
                            // card; otherwise it opens Detail as before.
                            onCardTap = { card, title, chip -> onOpenDetail(summary, card, title, chip) },
                            onToggleSelect = { onToggleSelect(summary.id) },
                            selecting = selectedIds.isNotEmpty(),
                            onLongClick = { onLongPressCard(summary.id) },
                            selected = summary.id in selectedIds
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PasteLinkRow(
    value: String,
    onValueChange: (String) -> Unit,
    error: String?,
    onSubmit: () -> Unit,
    unfocus: TapOutsideUnfocus? = null
) {
    val n = LocalNeutral.current
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                placeholder = { Text("Paste a reel or Shorts link…") },
                singleLine = true,
                shape = CardShape,
                modifier = Modifier
                    .weight(1f)
                    .then(unfocus?.fieldModifier("paste") ?: Modifier),
                colors = geodeTextFieldColors()
            )
            Spacer(Modifier.size(8.dp))
            PrimaryButton("Summarise", onClick = onSubmit)
        }
        if (error != null) {
            Spacer(Modifier.height(8.dp))
            ErrorText(error)
        }
    }
}

// ------------------------------------------------------------------- detail
// ------------------------------------------------------------------- detail
/**
 * Detail top bar (v0.1.39, extracted from the old DetailScreen):
 * back / share / delete (48dp buttons). The caller supplies
 * [modifier] so the FLIP overlay can stage its entrance (top-bar
 * alpha on min(progress, e)). Share sends the summary as text;
 * delete opens the caller's confirm dialog via [onDeleteClick].
 */
@Composable
fun DetailTopBar(
    summary: Summary,
    onBack: () -> Unit,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // v0.1.43: share options popup (JS 2026-11-30, Clera screenshot).
    // The share button opens a CENTERED Dialog with "Share as text"
    // and "Share as image" — NOT a bottom sheet (JS: "maybe it shows
    // in the middle in a popup not below like clera, coz it may be
    // called a copy"). State lives here so all three call sites
    // (FLIP overlay, settled Detail, warm-up) get it; the warm-up
    // instance is hidden and never tappable, so its dialog never opens.
    var showShareDialog by remember { mutableStateOf(false) }
    var renderingImage by remember { mutableStateOf(false) }
    // Theme colours for the share-as-image render — read from the
    // ACTIVE theme (light / dark / AMOLED), so the image matches what
    // the user is looking at. No hardcoded colours: background is the
    // scheme background (#FFFFFF light, #121212 dark, #000000 AMOLED).
    val n = LocalNeutral.current
    val imageBg = MaterialTheme.colorScheme.background
    val imageText = MaterialTheme.colorScheme.onBackground
    val imageSecondary = n.secondaryText
    val imageMuted = n.mutedText
    val imageBorder = n.border
    // v0.1.45: the share-as-image render is the old plain style +
    // only the Summary card, so it needs the surface token too.
    val imageSurface = n.surface
    Row(
        modifier = modifier
            .fillMaxWidth()
            // v0.1.28: top padding 8dp -> 0dp. The outer column
            // already carries statusBarsPadding(), so the 8dp was dead
            // space above the back/share/delete row.
            .padding(start = 8.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp).pressScale()) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
        }
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = { showShareDialog = true },
            modifier = Modifier.size(48.dp).pressScale()
        ) {
            Icon(Icons.Filled.Share, contentDescription = "Share summary")
        }
        IconButton(onClick = onDeleteClick, modifier = Modifier.size(48.dp).pressScale()) {
            Icon(Icons.Filled.Delete, contentDescription = "Delete summary")
        }
    }
    if (showShareDialog) {
        ShareOptionsDialog(
            renderingImage = renderingImage,
            onDismiss = { showShareDialog = false },
            onShareText = {
                showShareDialog = false
                // EXACT current behaviour (was the share button's
                // onClick): the summary as plain text, same format,
                // same chooser title. Unchanged.
                val text = formatForShare(summary)
                context.startActivity(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }.let { Intent.createChooser(it, "Share summary") }
                )
            },
            onShareImage = {
                if (renderingImage) return@ShareOptionsDialog
                renderingImage = true
                scope.launch {
                    val file = renderSummaryImagePng(
                        context, summary, imageBg, imageText,
                        imageSecondary, imageMuted, imageBorder,
                        imageSurface
                    )
                    renderingImage = false
                    showShareDialog = false
                    if (file != null) {
                        shareImageFile(context, file)
                    } else {
                        Toast.makeText(context, "Couldn't render the image", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }
}

/**
 * Detail body (v0.1.39, extracted from the old DetailScreen): the
 * scrollable takeaways / summary / meta / actions column.
 * The caller supplies [modifier] so the FLIP overlay can give it
 * weight(1f) + the body alpha, and the warm-up can compose it hidden.
 * The v0.1.38 skipToLookaheadSize() and the delayed enter/exit fades
 * are GONE — the FLIP lays the body out at full-screen size from the
 * first frame (requiredSize in the overlay) and fades it on
 * bodyAlpha, so it never reflows during the flight.
 */
@Composable
fun DetailBodyContent(
    summary: Summary,
    onRetry: () -> Unit,
    onAddApiKey: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val n = LocalNeutral.current
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp)
    ) {
        // Section 1: takeaways (or the error block).
        if (summary.isError) {
            ErrorText(summary.summary)
            Spacer(Modifier.height(16.dp))
            PrimaryButton("Retry", onClick = onRetry, modifier = Modifier.fillMaxWidth())
            if (summary.errorMessage?.contains("API key", ignoreCase = true) == true) {
                Spacer(Modifier.height(8.dp))
                SecondaryButton("Add API key", onClick = onAddApiKey, modifier = Modifier.fillMaxWidth())
            }
        } else {
            Text("KEY TAKEAWAYS", style = sectionLabelStyle())
            Spacer(Modifier.height(12.dp))
            TakeawaysList(summary.takeaways)
        }

        if (!summary.isError) {
            Spacer(Modifier.height(20.dp))
            // Section 2: summary box.
            SummaryBox(summary.summary)
        }

        Spacer(Modifier.height(20.dp))
        // Section 3: meta + actions. The meta line
        // (source · date) is ordinary body text — it fades in with
        // the body on open and out with the body on close, on the
        // same bodyAlpha curve, so it can never pop in or out.
        Text(
            "${summary.source} · ${formatDate(summary.createdAt)}",
            style = MaterialTheme.typography.bodySmall,
            color = n.mutedText
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton(
                "Open original",
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(summary.sourceUrl))
                        )
                    }
                }
            )
            SecondaryButton(
                "Copy",
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(
                        ClipData.newPlainText("Geode summary", formatForShare(summary))
                    )
                    Toast.makeText(context, "Summary copied", Toast.LENGTH_SHORT).show()
                }
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Settled Detail (v0.1.39) — the SAME content as the FLIP overlay at
 * progress = 1, rendered plainly with no animation. Used ONLY as the
 * fallback for a notification open whose card has no measured rects
 * (card filtered out or scrolled off-screen when the notification
 * arrives): the FLIP overlay needs the card's rects to grow from, and
 * with none available there is nothing to morph from, so the Detail
 * renders settled instead of crashing or morphing to the wrong card.
 * Back from here closes INSTANTLY (no card to morph back to) — see
 * closeDetail() in MainActivity. The layout is pixel-identical to
 * the overlay's settled state (same paddings, same content), so the
 * user cannot tell which path rendered it.
 */
@Composable
fun DetailScreen(
    summary: Summary,
    onBack: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
    onAddApiKey: () -> Unit
) {
    var showDeleteDialog by remember { mutableStateOf(false) }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Delete this summary?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("This can't be undone.", style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = { showDeleteDialog = false; onDelete() }, modifier = Modifier.pressScale()) {
                    Text("Delete", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }, modifier = Modifier.pressScale()) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        DetailTopBar(
            summary = summary,
            onBack = onBack,
            onDeleteClick = { showDeleteDialog = true }
        )
        Column(
            // v0.1.28: top padding 8dp -> 0dp (bottom kept at 8dp
            // for the body spacing). Together with the top bar's
            // 8dp and the chip-to-title spacer below, the title
            // lands ~20dp higher — the Detail had ~70dp of dead
            // space above the title vs the card's tight stack.
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 0.dp, bottom = 8.dp)
        ) {
            CategoryRow(summary.category, summary.source, summary.isSample)
            // v0.1.28: 12dp -> 8dp. The last 4dp of the ~20dp
            // lift. Still close to the card's 12dp, so the chip
            // and title keep moving as one unit.
            Spacer(Modifier.height(8.dp))
            // v0.1.19 + v0.1.29: title glyph width matches the card
            // exactly (screen − 80dp), so the flight is a pure
            // translation with zero reflow. Asymmetric padding,
            // start 0dp, end 32dp: glyphs start at 24 + 0 = 24dp
            // (aligned with the chips, gap gone) and the width stays
            // (screen − 48) − 0 − 32 = screen − 80dp, identical to
            // the card — same wrap points, no reflow, no snap.
            Box(Modifier.padding(start = 0.dp, end = 32.dp)) {
                Text(
                    summary.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(16.dp))
        }
        DetailBodyContent(
            summary = summary,
            onRetry = onRetry,
            onAddApiKey = onAddApiKey,
            modifier = Modifier.weight(1f)
        )
    }
}

fun formatForShare(summary: Summary): String {
    val sb = StringBuilder()
    sb.append(summary.title).append("\n\n")
    if (summary.takeaways.isNotEmpty()) {
        sb.append("Key takeaways:\n")
        summary.takeaways.forEachIndexed { i, t -> sb.append("${i + 1}. $t\n") }
        sb.append("\n")
    }
    sb.append(summary.summary).append("\n\n")
    sb.append("— Saved with Geode")
    return sb.toString()
}

// ----------------------------------------------------------------- settings

/**
 * One grouped settings card (v0.1.34): a rounded surface card with a
 * 1dp border, holding one section's rows. Rows inside a card are
 * separated by a thin divider. Clera's organisation, Geode's identity
 * — the look stays monochrome, no accent colour.
 * v0.1.35: vertical padding 4dp -> 16dp — the content (key/Saved row,
 * buttons) was crowding the card's top and bottom borders; 16dp gives
 * it head room above and leg room below, on every card.
 */
@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    val n = LocalNeutral.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(n.surface)
            .border(1.dp, n.border, CardShape)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        content = content
    )
}

/** Thin divider between rows inside a settings card. */
@Composable
private fun SettingsDivider() {
    val n = LocalNeutral.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(n.border)
    )
}

/** The icon chip at the start of a settings row: a 40dp rounded box
 * with a 1dp border (monochrome — no accent colour, per the design
 * system). */
@Composable
private fun SettingsIcon(icon: ImageVector) {
    val n = LocalNeutral.current
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CardShape)
            .background(n.surface)
            .border(1.dp, n.border, CardShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(20.dp))
    }
}

/** One consistent settings row (v0.1.34): icon chip + title (+ subtitle)
 * + trailing control. Every row in every card follows this pattern.
 * v0.1.40: the text column and the trailing control are separated by a
 * fixed 16dp gap — before this the description ran right up against
 * the control (the "Delete all data" text touched the Delete button,
 * the "Summary ready alerts" text touched the toggle). The text column
 * takes the remaining width with weight(1f) and wraps instead of
 * reaching the control, on every row. */
@Composable
private fun SettingsRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    // v0.1.42: optional whole-row tap (the "Check for updates"
    // row) — null for every other row, so they are unchanged.
    // The row gets press feedback and a ripple; the trailing
    // control (if any) still consumes its own taps.
    onClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    val n = LocalNeutral.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier
                    .clip(CardShape)
                    .clickable(onClick = onClick)
                    .pressScale()
                else Modifier
            )
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SettingsIcon(icon)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = n.secondaryText)
            }
        }
        Spacer(Modifier.width(16.dp))
        trailing()
    }
}

@Composable
fun SettingsScreen(
    prefs: Prefs,
    gemini: GeminiClient,
    repository: Repository,
    onBack: () -> Unit,
    onOpenApiKey: Boolean,
    onApiKeyChanged: () -> Unit,
    onThemeChanged: (String) -> Unit,
    // v0.1.40: AMOLED toggle — applied immediately in MainActivity,
    // persisted to prefs here.
    onAmoledChanged: (Boolean) -> Unit,
    // v0.1.42: in-app updates — the manual check lives in
    // MainActivity (it owns the update state); Settings only
    // shows the row and its status.
    onCheckForUpdates: () -> Unit,
    checkingUpdate: Boolean,
    updateStatus: String?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val n = LocalNeutral.current
    // Tap-elsewhere unfocus (v0.1.11, bug #4): the shared helper —
    // same behaviour as the old hand-written handler here, unified so
    // every field in the app gets it.
    val unfocus = rememberTapOutsideUnfocus()
    var theme by remember { mutableStateOf(prefs.theme) }
    var amoled by remember { mutableStateOf(prefs.amoled) }
    var notificationsOn by remember { mutableStateOf(prefs.notificationsEnabled) }
    var showDeleteAll by remember { mutableStateOf(false) }
    var keySaved by remember { mutableStateOf(prefs.getApiKey() != null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var editingKey by remember { mutableStateOf(onOpenApiKey) }
    var keyText by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }

    if (showDeleteAll) {
        AlertDialog(
            onDismissRequest = { showDeleteAll = false },
            title = { Text("Delete all data?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("Every summary in your library will be deleted. This can't be undone.", style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteAll = false
                    scope.launch { repository.deleteAll() }
                    Toast.makeText(context, "All data deleted", Toast.LENGTH_SHORT).show()
                }) { Text("Delete all", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAll = false }, modifier = Modifier.pressScale()) { Text("Cancel", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
            }
        )
    }

    // v0.1.34: the real version name, read from the package (same
    // pattern as FailureLog.kt:54). The old hardcoded "Geode 0.1.4"
    // had been stale since v0.1.5.
    val versionName = remember(context) {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
    }

    // v0.1.21: beta failure log — count loads once when Settings opens.
    var logCount by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        logCount = withContext(Dispatchers.IO) { FailureLog.count(context) }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp).pressScale()) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text("Settings", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(start = 8.dp))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp)
                .then(unfocus.containerModifier())
        ) {
            // --- API key (one card)
            Text("GEMINI API KEY", style = sectionLabelStyle())
            Spacer(Modifier.height(12.dp))
            SettingsCard {
                if (keySaved) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            prefs.maskedApiKey().orEmpty(),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(Icons.Filled.Check, contentDescription = null, tint = n.secondaryText, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Saved", style = MaterialTheme.typography.bodyMedium, color = n.secondaryText)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (prefs.keyStoreEncrypted) "Stored encrypted on this phone. Only ever sent to Google."
                        else "Stored on this phone (encrypted storage was unavailable on this device). Only ever sent to Google.",
                        style = MaterialTheme.typography.bodySmall,
                        color = n.mutedText
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton("Test", onClick = {
                            val key = prefs.getApiKey() ?: return@SecondaryButton
                            testing = true
                            testResult = null
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { gemini.testKey(key) }
                                result.fold(
                                    onSuccess = { testResult = "OK" },
                                    onFailure = { testResult = it.message }
                                )
                                testing = false
                            }
                        })
                        SecondaryButton("Change", onClick = { editingKey = true; keyText = "" })
                        SecondaryButton("Remove", onClick = {
                            prefs.clearApiKey()
                            keySaved = false
                            testResult = null
                            onApiKeyChanged()
                        })
                    }
                    if (testing) {
                        Spacer(Modifier.height(12.dp))
                        LoadingRow("Checking your key with Google…")
                    } else if (testResult != null) {
                        Spacer(Modifier.height(12.dp))
                        if (testResult == "OK") {
                            Text("Key works.", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            ErrorText(testResult!!)
                        }
                    }
                }
                if (!keySaved || editingKey) {
                    if (keySaved) Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = keyText,
                        onValueChange = { keyText = it },
                        label = { Text("Paste your API key") },
                        singleLine = true,
                        shape = CardShape,
                        visualTransformation = if (showKey) androidx.compose.ui.text.input.VisualTransformation.None
                        else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showKey = !showKey }, modifier = Modifier.pressScale()) {
                                Icon(
                                    if (showKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (showKey) "Hide key" else "Show key"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(unfocus.fieldModifier("settings-key")),
                        colors = geodeTextFieldColors()
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryButton("Save and test", onClick = {
                            val key = keyText.trim()
                            if (key.length < 10) {
                                testResult = "That doesn't look like a key yet — paste the full key from AI Studio."
                                return@PrimaryButton
                            }
                            testing = true
                            testResult = null
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { gemini.testKey(key) }
                                result.fold(
                                    onSuccess = {
                                        prefs.setApiKey(key)
                                        keySaved = true
                                        editingKey = false
                                        testResult = "OK"
                                        onApiKeyChanged()
                                    },
                                    onFailure = { testResult = it.message }
                                )
                                testing = false
                            }
                        })
                        SecondaryButton("Open AI Studio", onClick = {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com"))
                            )
                        })
                    }
                    if (testing) {
                        Spacer(Modifier.height(12.dp))
                        LoadingRow("Checking your key with Google…")
                    } else if (testResult != null && testResult != "OK") {
                        Spacer(Modifier.height(12.dp))
                        ErrorText(testResult!!)
                    }
                }
            }

            Spacer(Modifier.height(32.dp))
            // --- Preferences (one card: notifications + appearance)
            Text("PREFERENCES", style = sectionLabelStyle())
            Spacer(Modifier.height(12.dp))
            SettingsCard {
                SettingsRow(
                    icon = Icons.Filled.Notifications,
                    title = "Summary ready alerts",
                    subtitle = "Get told when a summary is done. Off means you have to open the app to check."
                ) {
                    Switch(
                        checked = notificationsOn,
                        onCheckedChange = {
                            notificationsOn = it
                            prefs.notificationsEnabled = it
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = n.onPrimaryButton,
                            checkedTrackColor = n.primaryButton,
                            uncheckedThumbColor = n.mutedText,
                            uncheckedTrackColor = n.border
                        )
                    )
                }
                SettingsDivider()
                // Appearance: label row, chips below it — three chips
                // don't fit as a trailing control next to the label.
                SettingsRow(
                    icon = Icons.Filled.DarkMode,
                    title = "Appearance",
                    subtitle = "System follows your phone's theme."
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 12.dp)
                ) {
                    listOf("system" to "System", "light" to "Light", "dark" to "Dark").forEach { (value, label) ->
                        FilterChip(
                            label,
                            selected = theme == value,
                            onClick = {
                                theme = value
                                prefs.theme = value
                                onThemeChanged(value)
                            }
                        )
                    }
                }
                SettingsDivider()
                // v0.1.40: AMOLED pitch-black dark theme (default OFF —
                // the default dark is normal black #121212). Only
                // affects the dark theme; the Light theme is untouched,
                // and with Light active the toggle simply has nothing
                // to do until a dark theme is active. Persists in
                // "geode_prefs" like the other Settings prefs and
                // applies immediately (onAmoledChanged recomposes
                // GeodeTheme in MainActivity — no restart).
                SettingsRow(
                    icon = Icons.Filled.Contrast,
                    title = "AMOLED",
                    subtitle = "Pitch-black background for OLED screens."
                ) {
                    Switch(
                        checked = amoled,
                        onCheckedChange = {
                            amoled = it
                            prefs.amoled = it
                            onAmoledChanged(it)
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = n.onPrimaryButton,
                            checkedTrackColor = n.primaryButton,
                            uncheckedThumbColor = n.mutedText,
                            uncheckedTrackColor = n.border
                        )
                    )
                }
            }

            Spacer(Modifier.height(32.dp))
            // --- Updates (one card: check for updates)
            // v0.1.42: in-app updates (single track, stable only —
            // no channel). The row forces an immediate check; the
            // subtitle shows the result. Until version.json exists
            // on GitHub (1.0.0 time) the check 404s and reports
            // "up to date" — that is the expected state, and a
            // manual check shows the animated up-to-date dialog
            // instead of an error. Failures (no network) show as
            // subtitle text, never a popup.
            Text("UPDATES", style = sectionLabelStyle())
            Spacer(Modifier.height(12.dp))
            SettingsCard {
                SettingsRow(
                    icon = Icons.Filled.SystemUpdate,
                    title = "Check for updates",
                    subtitle = when {
                        checkingUpdate -> "Checking for updates…"
                        updateStatus != null -> updateStatus
                        else -> "Geode $versionName"
                    },
                    onClick = { if (!checkingUpdate) onCheckForUpdates() }
                ) {
                    if (checkingUpdate) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = n.secondaryText
                        )
                    } else {
                        SecondaryButton("Check", onClick = onCheckForUpdates)
                    }
                }
            }

            Spacer(Modifier.height(32.dp))
            // --- Data (one card: failure log + delete all)
            Text("DATA", style = sectionLabelStyle())
            Spacer(Modifier.height(12.dp))
            SettingsCard {
                SettingsRow(
                    icon = Icons.Filled.BugReport,
                    title = "Failure log",
                    subtitle = if (logCount == 0) "No failures logged yet"
                    else if (logCount == 1) "1 failure logged"
                    else "$logCount failures logged"
                )
                Text(
                    "When a reel fails to summarise, the attempt is logged here with " +
                        "timings for each step — send the log when reporting a failure. " +
                        "It never contains your API key or any account data.",
                    style = MaterialTheme.typography.bodySmall,
                    color = n.secondaryText
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(
                        "Share log",
                        enabled = logCount > 0,
                        onClick = {
                            scope.launch {
                                val text = withContext(Dispatchers.IO) { FailureLog.readAll(context) }
                                if (text.isBlank()) {
                                    Toast.makeText(context, "Nothing to share yet", Toast.LENGTH_SHORT).show()
                                    return@launch
                                }
                                context.startActivity(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, text)
                                    }.let { Intent.createChooser(it, "Share failure log") }
                                )
                            }
                        }
                    )
                    SecondaryButton(
                        "Clear log",
                        enabled = logCount > 0,
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { FailureLog.clear(context) }
                                logCount = 0
                                Toast.makeText(context, "Failure log cleared", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
                Spacer(Modifier.height(12.dp))
                SettingsDivider()
                SettingsRow(
                    icon = Icons.Filled.Delete,
                    title = "Delete all data",
                    subtitle = "Removes every summary from your library."
                ) {
                    // v0.1.40: a REAL button — the plain "Delete" text
                    // did not read as tappable. SecondaryButton (the
                    // app's bordered button: 1dp border, press feedback)
                    // in the monochrome palette, no red. Still opens
                    // the same delete-confirm dialog; the behaviour
                    // and the dialog are unchanged.
                    SecondaryButton(
                        "Delete",
                        onClick = { showDeleteAll = true }
                    )
                }
            }

            // --- Identity footer (Anipull-style, v0.1.34): our own logo
            // with the version name below it — NOT Clera's identity card.
            Spacer(Modifier.height(32.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Summaries are made on your phone with your own Gemini key. " +
                        "No server, no account, no tracking. Summaries are stored only on this device.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = n.secondaryText,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.height(24.dp))
                Image(
                    painter = painterResource(R.drawable.geode_logo),
                    contentDescription = "Geode logo",
                    modifier = Modifier.size(48.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text("Geode", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
                Text("Share a reel, keep the idea.", style = MaterialTheme.typography.bodySmall, color = n.secondaryText)
                Text("$versionName · com.js.geode", style = MaterialTheme.typography.bodySmall, color = n.mutedText)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
