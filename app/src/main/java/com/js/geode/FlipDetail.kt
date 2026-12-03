package com.js.geode

// ======================================================================
// FLIP overlay (v0.1.39) — the demo rev10 FLIP, ported exactly as JS
// locked it in (FLIP, 400ms, 1x, Dark): "FLIP — surface on spring
// 0.8/380, linear progress for body + scrub, 400ms body timing, one
// title gliding, surface grows with border, body fades in 2nd half".
//
//   ~/workspace/geode-anim-demo/.../FlipDemo.kt (rev10)
//
// TWO Animatables, driven in parallel for the same flight: a LINEAR
// progress (body alpha, title swap) and an EASED surface position
// (surface rect, moving title, moving chips, corners). OPEN: the
// surface runs the emphasized TWEEN (400ms); CLOSE: the surface runs
// the v0.1.38 spring (0.8/380) so the card overshoots slightly and
// settles with the small bounce. ONE moving title (width FROZEN at
// the card title's measured width — rev6 fix, never re-wraps), ONE
// moving chip row (rev4 fix — never dips below the title), body laid
// out at FULL-SCREEN size from the first frame via requiredSize
// (rev8 fix — never re-wraps as the surface grows), body + top bar
// fading on min(progress, e) (rev7 + rev10 fixes — on a spring close
// the body is gone ~100ms in, long before the title lands, so the
// real tap close is 1:1 with the scrub). Atomic swap: the card title
// and the moving title are never both visible. The Library never
// fades and stays visible underneath; the Detail lives in this
// overlay above it. The date is NOT in this surface at all — it
// lives only on the card, driven by dateFade in GeodeApp (snapped to
// 0 the moment a tap starts the open, fading back in ~120ms only
// AFTER the close completes).
//
// The Detail CONTENT (DetailTopBar / DetailBodyContent) is Geode's
// own — same layout, same callbacks, only the motion changed.
// ======================================================================

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * The FLIP overlay: the EASED surface position drives the surface
 * rect (lerped from the tapped card's rect to full screen), the corner
 * radius (14dp -> 0dp) and ONE moving title (lerped from the card
 * title's natural resting rect to the Detail title slot); the LINEAR
 * progress drives the body alpha (fading in over the second half of
 * the grow, out over the first half of the collapse) and the top-bar
 * fade on close. The Library never fades and stays fully visible
 * underneath; the Detail is an overlay above it. Taps outside the
 * surface are swallowed (no-op click, no ripple) so nothing
 * underneath can be tapped mid-flight.
 */
@Composable
fun FlipDetailOverlay(
    summary: Summary,
    cardRect: Rect,
    titleRect: Rect,
    chipRect: Rect,
    progress: Float,
    onBack: () -> Unit,
    // The EASED surface position: driven by an emphasized tween
    // (0→1 open) or the v0.1.38 spring (1→0 close) in GeodeApp.
    // The surface, title and corners lerp by this value directly.
    // (On CLOSE the spring overshoots below 0 — the != 0 tests below
    // keep the header visible through the overshoot instead of
    // snapping.)
    surfaceEased: Float,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
    onAddApiKey: () -> Unit
) {
    val n = LocalNeutral.current
    val density = LocalDensity.current
    // The eased surface position.
    val e = surfaceEased
    // The moving header (title + chips) renders whenever the flight
    // has started: one smooth function of the progress, no boolean.
    // The top bar rides on the body's exact alpha curve — so it fades
    // in on open and out on close and can never flicker. (rev5 fix 4:
    // != 0, not > 0 — the close spring overshoots below 0, and a
    // > 0 test would hide the header mid-overshoot while the surface
    // is still settling, i.e. a snap.)
    val movingHeaderVisible = progress != 0f || e != 0f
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

    // The Detail title slot, in the SURFACE's local coordinates.
    // Measured ONCE and then frozen. It is measured in the surface's
    // own space (surfaceCoords.localBoundingBoxOf) — NOT in the root
    // with a cardRect translate — so the value is the title's fixed
    // offset inside the surface and does NOT depend on where the
    // surface currently sits. The old root-based measurement was only
    // correct if it fired at progress 0 (surface on the card); if it
    // fired mid-flight the slot was offset by the surface's
    // displacement, which put the title on the chips or off-screen
    // (rev4 fix 3). If the measurement never fires, the computed
    // fallback (layout constants, real chip height) is used instead,
    // so the slot is never null.
    var surfaceCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var titleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var measuredSlot by remember { mutableStateOf<Rect?>(null) }
    LaunchedEffect(surfaceCoords, titleCoords) {
        if (measuredSlot != null) return@LaunchedEffect
        val surface = surfaceCoords
        val title = titleCoords
        if (surface != null && title != null) {
            // A failed measurement just falls back to the computed
            // slot — it must never crash the app.
            val slot = try {
                surface.localBoundingBoxOf(title)
            } catch (_: IllegalStateException) {
                null
            }
            // Only accept a sane measurement (a real laid-out title).
            if (slot != null && slot.width > 1f && slot.height > 1f &&
                slot.left >= 0f && slot.top >= 0f
            ) {
                measuredSlot = slot
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {}
            )
    ) {
        val fullW = constraints.maxWidth.toFloat() // px, root space
        val fullH = constraints.maxHeight.toFloat()
        val statusBarPx = WindowInsets.statusBars.getTop(density).toFloat()
        // The Detail chip-row slot (rev4 fix 2): fully determined by
        // layout constants — 24dp left, status bar + 48dp top bar on
        // top — with the chip row's real size from the tapped card
        // (identical content, identical size). No measurement, no
        // race. The chips' Detail position is above the title by
        // construction, and the moving chips lerp to it.
        val chipSlot = Rect(
            left = with(density) { 24.dp.toPx() },
            top = statusBarPx + with(density) { 48.dp.toPx() },
            right = with(density) { 24.dp.toPx() } + chipRect.width,
            bottom = statusBarPx + with(density) { 48.dp.toPx() } + chipRect.height
        )
        // Computed fallback title slot (layout constants): the Detail
        // title glyphs start at 24dp (aligned with the chips), and sit
        // below the status bar + 48dp top bar + the chip row's REAL
        // height + 8dp spacer. Width is screen − 80dp, identical to
        // the card title. (The old fallback hardcoded a ~26dp chip
        // row; the real height comes from the tapped card.)
        val computedSlot = Rect(
            left = with(density) { 24.dp.toPx() },
            top = chipSlot.bottom + with(density) { 8.dp.toPx() },
            right = with(density) { 24.dp.toPx() } +
                with(density) { (fullW.toDp() - 80.dp).toPx() },
            bottom = chipSlot.bottom + with(density) { 8.dp.toPx() } + titleRect.height
        )
        // Accept the measured slot only if it is sane AND below the
        // chip row (a slot on or above the chips is a corrupt
        // measurement — the title must never cover the tags). Anything
        // else falls back to the computed slot, so the title always
        // lands below the chips, fully on-screen. (Captured in a
        // local first: a delegated property cannot be smart-cast.)
        val measured = measuredSlot
        val slot = if (measured != null &&
            measured.width > 1f && measured.height > 1f &&
            measured.left >= 0f &&
            measured.top >= chipSlot.bottom - with(density) { 2.dp.toPx() } &&
            measured.left < fullW && measured.top < fullH
        ) measured else computedSlot
        val slotValid = slot.width > 1f && slot.height > 1f &&
            slot.left >= 0f && slot.top >= 0f &&
            slot.left < fullW && slot.top < fullH
        // The moving title renders whenever the flight has started and
        // the slot is valid. It stays visible until BOTH the linear
        // progress and the eased surface are at 0 (rev3 fix 2): the
        // two values end together, but the OR makes the swap airtight
        // even if one lands a frame before the other. The inner title
        // paints whenever the moving title is NOT rendering — so the
        // Detail always has a title, no matter what. (rev5 fix 4:
        // != 0, not > 0 — the close spring overshoots below 0.)
        val movingTitleVisible = movingHeaderVisible && slotValid
        // The moving chips render on the same condition (the chip slot
        // is computed, so it is always valid). The static chip row
        // paints whenever the moving chips are NOT rendering.
        val movingChipsVisible = movingHeaderVisible

        // Surface rect: card rect -> full screen, on the eased progress.
        val surfaceLeft = flipLerp(cardRect.left, 0f, e)
        val surfaceTop = flipLerp(cardRect.top, 0f, e)
        val surfaceW = flipLerp(cardRect.width, fullW, e)
        val surfaceH = flipLerp(cardRect.height, fullH, e)
        val cornerRadius = flipLerp(14.dp, 0.dp, e)
        // Body fades in over the SECOND half of the grow (HTML
        // jetsnack mode: (p - 0.4) / 0.6) and out over the first half
        // of the collapse. The top bar rides this exact curve too
        // (rev4 fix 1).
        //
        // REV10 FIX 1 — the body alpha is keyed to min(progress, e),
        // the SAME fix rev7 applied to the top-bar icons. The body
        // used to be keyed to the LINEAR progress alone, while the
        // surface rect and the moving title run on the v0.1.38 spring
        // on a real close — and the spring is far faster than the
        // linear fade: at t≈100ms into a real close, e≈0.34 (surface
        // nearly card-sized, title nearly landed) while progress≈0.74
        // (body still at ~57% alpha) — so the title landed on the
        // card while the body was still visible, and they collided.
        // Keying the body to min(progress, e) makes it follow the
        // SURFACE on a spring close (e < progress, so the body is
        // gone — alpha 0 by e≈0.4, ~100ms in — long before the title
        // lands), while changing NOTHING on open (there e >= progress
        // — emphasized is above linear — so min is progress and the
        // curve is identical to before). One smooth function of two
        // values, no boolean, so the rev4 flicker cannot return. This
        // covers the whole DetailBodyContent (takeaways, Summary,
        // meta line, buttons) — everything in it fades together with
        // the surface on a real close, exactly as on scrub in the
        // demo. Do NOT regress this to plain progress.
        val bodyAlpha = (((if (progress < e) progress else e) - 0.4f) / 0.6f).coerceIn(0f, 1f)
        // Top-bar alpha (rev7 fix 1): NOT bodyAlpha. The top bar sits
        // at the surface's top, so it is never clipped by the
        // shrinking surface the way the body text is — and on a REAL
        // close the spring drives the surface down far faster than
        // the linear progress fades the icons. Keying the icons to
        // min(progress, e) makes them follow the SURFACE on a spring
        // close (e < progress, so they are gone before the surface is
        // near the card) while changing NOTHING on open (there e >=
        // progress, so min is progress and the curve is identical to
        // bodyAlpha). One smooth function of the two values, no
        // boolean, so it can never flicker.
        val topBarAlpha = (((if (progress < e) progress else e) - 0.4f) / 0.6f).coerceIn(0f, 1f)

        Box(
            modifier = Modifier
                .offset { IntOffset(surfaceLeft.roundToInt(), surfaceTop.roundToInt()) }
                .size(
                    with(density) { surfaceW.toDp() },
                    with(density) { surfaceH.toDp() }
                )
                .onGloballyPositioned { surfaceCoords = it }
                .clip(RoundedCornerShape(cornerRadius))
                // The 1px border is what makes the growing surface
                // VISIBLE against the same-colour Library (in dark
                // mode especially) — the prototype's surface has the
                // card's border for exactly this reason. At full
                // screen it sits on the screen edge, effectively
                // invisible, so the settled Detail is unchanged.
                .border(1.dp, n.border, RoundedCornerShape(cornerRadius))
                // The surface IS the card: its background lerps from
                // the card colour (at card size) to the screen
                // background (at full screen) on the same eased
                // progress (rev4 fix 4). The old flat screen
                // background made the shrinking surface read as a
                // black rectangle covering the card — the body faded
                // out, the card's content was not inside it, and the
                // dark background was all that showed. Now the surface
                // reforms into the card as it shrinks.
                .background(lerp(n.card, MaterialTheme.colorScheme.background, e))
                // Visible until BOTH the linear progress and the eased
                // surface are at 0 (same OR as the moving header), so
                // the surface can never vanish while the title or
                // chips are still riding down — the handoff to the
                // card is clean. (rev5 fix 4: != 0, not > 0 — the
                // close spring overshoots BELOW 0, and a > 0 test
                // would hide the surface mid-overshoot while it is
                // still settling, i.e. a black flash + snap.)
                .graphicsLayer { alpha = if (progress != 0f || e != 0f) 1f else 0f }
        ) {
            // Inner content, laid out at FULL-SCREEN size and clipped
            // by the surface — the Detail layout never reflows as the
            // surface grows; the surface just reveals more of it.
            //
            // REV8 FIX (body snap): this MUST be requiredSize, not
            // size. Modifier.size() coerces the requested size into
            // the PARENT's constraints — and the parent here is the
            // surface Box, whose size is surfaceW × surfaceH,
            // GROWING from the card to full screen. So with .size()
            // the Column was actually surfaceW wide during the
            // flight, and the body text re-wrapped as the surface
            // grew — words jumping from one line to the line below,
            // the "move below one line" snap JS reported on a real
            // tap. requiredSize() ignores the parent's constraints
            // and lays the Column out at fullW × fullH from the first
            // frame, clipped by the surface's rounded corners — so
            // every body text element keeps ONE width and ONE layout
            // for the whole flight, open and close. The moving title
            // was immune (rev6 froze its width); the body had no such
            // freeze until now.
            Column(
                modifier = Modifier
                    .requiredSize(
                        with(density) { fullW.toDp() },
                        with(density) { fullH.toDp() }
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                // Top bar — one smooth function of the flight
                // progress, no boolean (rev4 fix 1): it rides the
                // top-bar alpha curve (rev7 fix 1 — min(progress, e),
                // so it fades with the surface on a spring close and
                // can never sit on the card at the end).
                DetailTopBar(
                    summary = summary,
                    onBack = onBack,
                    onDeleteClick = { showDeleteDialog = true },
                    modifier = Modifier.graphicsLayer { alpha = topBarAlpha }
                )
                Column(
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 0.dp, bottom = 8.dp)
                ) {
                    // The static chip row: the fallback. It paints
                    // whenever the moving chips are NOT rendering
                    // (same atomic swap as the title) — so the chips
                    // are visible at every point, exactly once.
                    CategoryRow(
                        summary.category,
                        summary.source,
                        summary.isSample,
                        modifier = Modifier.alpha(if (movingChipsVisible) 0f else 1f)
                    )
                    Spacer(Modifier.height(8.dp))
                    // The Detail's own title: the slot-measurement
                    // anchor AND the fallback. It paints whenever the
                    // moving title is NOT rendering (see
                    // movingTitleVisible above); at progress 0 it sits
                    // inside the alpha-0 surface so it stays hidden
                    // and the card title shows (no doubling); at
                    // progress 1 with a valid slot the moving title
                    // paints and this hides; at progress 1 with an
                    // invalid slot this paints, so the title is visible
                    // no matter what.
                    // v0.1.19 + v0.1.29: title glyph width matches the
                    // card exactly (screen − 80dp), so the flight is
                    // a pure translation with zero reflow. The card
                    // title sits at 40dp insets per side (list 24dp +
                    // card 16dp). Asymmetric padding here, start 0dp,
                    // end 32dp: glyphs start at 24 + 0 = 24dp
                    // (aligned with the chips, gap gone) and the width
                    // stays (screen − 48) − 0 − 32 = screen − 80dp,
                    // identical to the card — same wrap points, no
                    // reflow, no snap. The end padding lives on this
                    // wrapper Box, so the title's own glyph rect is
                    // identical to the card title's.
                    Box(Modifier.padding(start = 0.dp, end = 32.dp)) {
                        Text(
                            summary.title,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .alpha(if (movingTitleVisible) 0f else 1f)
                                .onGloballyPositioned { titleCoords = it }
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
                // Body — second half only. The meta line (source ·
                // date) is ordinary body text: it fades in with the
                // body on open and fades out with the body on close,
                // on the same bodyAlpha curve, so it can never pop in
                // or out. There is no flying date element, and no
                // stationary fading date in this surface (rev10: the
                // date lives only on the card, driven by dateFade).
                DetailBodyContent(
                    summary = summary,
                    onRetry = onRetry,
                    onAddApiKey = onAddApiKey,
                    modifier = Modifier
                        .weight(1f)
                        .graphicsLayer { alpha = bodyAlpha }
                )
            }

            // The ONE moving title — INSIDE the surface (positioned
            // relative to the surface origin: lerped root position
            // minus the surface offset), clipped by the surface's
            // rounded corners exactly like the rest of the Detail
            // content. It can never float at the Detail slot over the
            // Library while the surface is not covering it. Its rect
            // is a pure lerp from the card title's resting rect to the
            // Detail slot, on the same eased progress — expand and
            // collapse are the same path, forwards and backwards.
            //
            // REV6 FIX (text snap): the title's WIDTH is FIXED at the
            // card title's measured width for the whole flight — it is
            // NOT lerped to the slot width. The card title's measured
            // width is its longest line; the COMPUTED slot's width is
            // the full available width (screen − 80dp), so lerping the
            // width re-flowed the text mid-flight and words jumped
            // from one line to the next — the snap JS reported on a
            // real tap. The card and Detail titles are identical text
            // at identical style, so the measured slot's width equals
            // the card title's width anyway: a fixed width is a pure
            // translation. The slot is still used for POSITION (its
            // left/top/height match the measured slot), so the title
            // lands exactly at the Detail slot.
            if (movingTitleVisible) {
                Text(
                    summary.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                (flipLerp(titleRect.left, slot.left, e) - surfaceLeft).roundToInt(),
                                (flipLerp(titleRect.top, slot.top, e) - surfaceTop).roundToInt()
                            )
                        }
                        .width(with(density) { titleRect.width.toDp() })
                )
            }

            // The ONE moving chip row (rev4 fix 2) — INSIDE the
            // surface, next to the moving title, on the SAME eased
            // progress. Its rect is a pure lerp from the card chip
            // row's resting rect to the Detail chip slot. Both ends
            // have the chips ABOVE the title (card: chips, 12dp gap,
            // title; Detail: chips, 8dp gap, title), and both elements
            // lerp on the same e, so the chips stay above the title at
            // every point of the flight, both directions — they can
            // never dip below it or overlap it. The old static inner
            // chip row sat at its full-screen Detail position while
            // the title lerped from the card, so at small e it was
            // BELOW the title and they crossed mid-flight.
            if (movingChipsVisible) {
                CategoryRow(
                    summary.category,
                    summary.source,
                    summary.isSample,
                    modifier = Modifier.offset {
                        IntOffset(
                            (flipLerp(chipRect.left, chipSlot.left, e) - surfaceLeft).roundToInt(),
                            (flipLerp(chipRect.top, chipSlot.top, e) - surfaceTop).roundToInt()
                        )
                    }
                )
            }

            // (rev10 fix 2: the rev9 stationary fading date is
            // REMOVED — JS said it "just stupidly stays there and
            // fades on the spot". The date lives only on the card
            // now, driven by dateFade in GeodeApp: snapped to 0 the
            // moment a tap starts the open, fading back in over
            // ~120ms only after the close completes. There is no
            // date element in this surface any more.)
        }
    }
}
