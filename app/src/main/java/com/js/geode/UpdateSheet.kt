package com.js.geode

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

// ---- v0.1.42: in-app update sheet (Anipull's flow, Geode's design) --
// Half-height bottom sheet, home dimmed behind it, drag handle on
// top, header + buttons pinned, changelog scrollable INSIDE the
// sheet. Flow: sheet -> Download & Install -> button flips to
// "Downloading…" + progress card ("Connecting…" while the
// connection + GitHub redirect resolve, then "Downloaded X MB /
// Y MB — N%" once bytes arrive) -> 100% "Installing…" ->
// Android's own "Do you want to update this app?" dialog ->
// Update -> app closes, reopen = updated. NO silent auto-update.
// "Later" dismisses the sheet and it does not reappear until the
// next day's auto-check (the dismissal records the check time).
// Dismissing the sheet mid-download cancels the download and
// deletes the partial file — a partial APK never installs.
// The sheet MUST open fully extended (skipPartiallyExpanded =
// true) — the default partially-expanded anchor would cut the
// changelog card and the buttons off at the bottom.
// Geode design, NOT Anipull's look: black/white/neutral only
// (no accent colour), Plus Jakarta Sans, 14dp corners, the
// app's own PrimaryButton / SecondaryButton, neutral progress
// and error treatment (ErrorText, no red).

private enum class UpdatePhase { Idle, Downloading, Installing }

private fun fmtMB(bytes: Long): String =
    if (bytes < 0) "?" else String.format("%.1f MB", bytes / 1024.0 / 1024.0)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateSheet(info: UpdateInfo, currentVersionName: String, onLater: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val n = LocalNeutral.current
    var phase by remember { mutableStateOf(UpdatePhase.Idle) }
    var downloaded by remember { mutableStateOf(0L) }
    var total by remember { mutableStateOf(-1L) }
    // True once the first onProgress callback fires — i.e. the
    // first chunk arrived. Until then the progress card shows
    // "Connecting…" instead of 0%.
    var downloadStarted by remember { mutableStateOf(false) }
    // The live connection phase ("Contacting GitHub…" /
    // "Starting download…" / "Retrying…"), so a slow hop is named
    // instead of one flat "Connecting…". Null = none reported yet.
    var connectPhase by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    // The sheet opens fully extended — the default
    // partially-expanded state would cut the changelog card and
    // the buttons off at the bottom.
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Permission resume (Anipull's model): pendingInstallFile = an
    // APK already downloaded for THIS version, kept so the install
    // can fire the moment the user comes back from the allow
    // screen — never downloaded twice. awaitingPermissionForDownload
    // = the allow was off before any download started, so coming
    // back with it on auto-starts the download. Explicit
    // MutableState objects (not `by` delegates) so the launcher
    // callback below always reads the current value.
    val pendingInstallFile = remember { mutableStateOf<File?>(null) }
    val awaitingPermissionForDownload = remember { mutableStateOf(false) }
    var permissionReturnCount by remember { mutableStateOf(0) }

    // Cancels a running download and deletes the partial file.
    // Called on dismiss / Later while downloading — a partial APK
    // never installs. A completed download (Installing phase, or
    // a pending file kept for the permission return) is NOT
    // deleted: the install still needs it.
    fun cancelDownloadIfRunning() {
        if (phase == UpdatePhase.Downloading) {
            downloadJob?.cancel()
            downloadJob = null
            downloadedUpdateFile(context).delete()
        }
    }

    // Runs when the user comes back from the "install unknown
    // apps" screen, whichever path sent them there. AnymeX's
    // model: request the permission, then install the file you
    // already downloaded — never download again.
    val permissionSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            // Still off — keep the downloaded file (if any) and
            // the error, and do NOT re-open settings in a loop.
            awaitingPermissionForDownload.value = false
            errorMsg = "Allow Geode to install apps first — the download is saved, tap Download & Install again and it will install without downloading again."
            return@rememberLauncherForActivityResult
        }
        val pending = pendingInstallFile.value
        if (pending != null) {
            // Path A: APK already on disk — install it NOW.
            if (!pending.exists() || pending.length() <= 0 ||
                (info.sha256 != null && sha256Of(pending)?.equals(info.sha256, ignoreCase = true) != true)
            ) {
                pendingInstallFile.value = null
                errorMsg = "The downloaded file was changed or removed — tap Download & Install to download it again."
                return@rememberLauncherForActivityResult
            }
            phase = UpdatePhase.Installing
            errorMsg = null
            if (installUpdate(context, pending)) onDismiss()
            else {
                phase = UpdatePhase.Idle
                errorMsg = "Allow Geode to install apps first — the download is saved, it'll install when you're back."
            }
            return@rememberLauncherForActivityResult
        }
        if (awaitingPermissionForDownload.value) {
            // Path B: allow was off before downloading — the
            // download starts by itself now, no second tap (via
            // permissionReturnCount -> LaunchedEffect below,
            // because this callback cannot call the function
            // declared after it).
            awaitingPermissionForDownload.value = false
            permissionReturnCount++
        }
    }

    // One entry point for Download & Install, used by the button
    // AND by the permission-return callback above.
    fun startDownloadAndInstall() {
        // 0. An APK already downloaded for THIS version? Install
        // it — downloading it again would waste data for nothing.
        val already: File? = pendingInstallFile.value?.takeIf { it.exists() && it.length() > 0 &&
            (info.sha256 == null || sha256Of(it)?.equals(info.sha256, ignoreCase = true) == true)
        }
        if (already != null) {
            pendingInstallFile.value = already
            if (!context.packageManager.canRequestPackageInstalls()) {
                phase = UpdatePhase.Idle
                errorMsg = "Allow Geode to install apps first — the download is already saved, it'll install when you're back."
                permissionSettingsLauncher.launch(unknownSourcesIntent(context))
                return
            }
            phase = UpdatePhase.Installing
            errorMsg = null
            if (installUpdate(context, already)) onDismiss()
            else {
                phase = UpdatePhase.Idle
                errorMsg = "Allow Geode to install apps first — the download is already saved, it'll install when you're back."
                permissionSettingsLauncher.launch(unknownSourcesIntent(context))
            }
            return
        }
        // 1. Check the install permission BEFORE downloading, so a
        // missing allow never wastes a download. Coming back with
        // the allow on auto-starts the download (launcher
        // callback, Path B).
        if (!context.packageManager.canRequestPackageInstalls()) {
            awaitingPermissionForDownload.value = true
            errorMsg = "Allow Geode to install apps first — the download will start automatically when you're back."
            permissionSettingsLauncher.launch(unknownSourcesIntent(context))
            return
        }
        // 2. Fresh download, then install.
        phase = UpdatePhase.Downloading
        errorMsg = null
        downloaded = 0L
        total = -1L
        downloadStarted = false
        connectPhase = null
        downloadJob = scope.launch {
            val file = downloadUpdate(context, info, onPhase = { connectPhase = it }) { d, t ->
                downloaded = d; total = t; downloadStarted = true
            }
            downloadJob = null
            if (file == null) {
                // Null = HTTP error, SHA mismatch, or a cancelled
                // download (sheet dismissed — the job was already
                // cancelled, so the error must not flash).
                if (phase == UpdatePhase.Downloading) {
                    phase = UpdatePhase.Idle
                    errorMsg = "Download failed — check your connection and try again."
                }
                return@launch
            }
            // Keep the file: if the allow is off, the user is
            // sent to settings and the install fires from THIS
            // file on return — no re-download (Path A).
            pendingInstallFile.value = file
            phase = UpdatePhase.Installing
            if (!installUpdate(context, file)) {
                phase = UpdatePhase.Idle
                errorMsg = "Allow Geode to install apps first — the download is saved, it'll install when you're back."
                permissionSettingsLauncher.launch(unknownSourcesIntent(context))
            } else {
                // Android takes over from here: system dialog
                // -> Update -> app closes.
                onDismiss()
            }
        }
    }

    // Path B, continued: when the launcher callback above bumps
    // permissionReturnCount, the user has come back from the allow
    // screen with the allow on and a download was waiting to
    // start — start it now, no second tap.
    LaunchedEffect(permissionReturnCount) {
        if (permissionReturnCount == 0) return@LaunchedEffect
        startDownloadAndInstall()
    }

    val changelogLines = remember(info.changelog) {
        info.changelog.split("\n").map { it.trim() }.filter { it.isNotBlank() }
    }

    ModalBottomSheet(
        onDismissRequest = { cancelDownloadIfRunning(); onDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp)
        ) {
            // Header: download icon in a neutral circle, title,
            // old -> new version pills.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(n.card)
                        .border(1.dp, n.border, RoundedCornerShape(999.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.Download,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Update available",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .border(1.dp, n.border, RoundedCornerShape(999.dp))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                currentVersionName,
                                style = MaterialTheme.typography.labelMedium,
                                color = n.secondaryText
                            )
                        }
                        Text(
                            "  →  ",
                            style = MaterialTheme.typography.labelMedium,
                            color = n.secondaryText
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(n.primaryButton)
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                info.versionName,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = n.onPrimaryButton
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            // Changelog: scrollable INSIDE the sheet while header
            // and buttons stay pinned. Only renders when the JSON
            // has changelog text.
            if (changelogLines.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .clip(CardShape)
                        .background(n.card)
                        .border(1.dp, n.border, CardShape)
                        .padding(16.dp)
                ) {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        changelogLines.forEach { line ->
                            Text(
                                "•  $line",
                                style = MaterialTheme.typography.bodyMedium,
                                color = n.secondaryText
                            )
                        }
                    }
                }
            }
            // Progress card — appears above the buttons while
            // downloading / installing, buttons stay pinned below.
            if (phase == UpdatePhase.Downloading || phase == UpdatePhase.Installing) {
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CardShape)
                        .background(n.card)
                        .border(1.dp, n.border, CardShape)
                        .padding(16.dp)
                ) {
                    val pct = if (total > 0) (downloaded * 100 / total).toInt() else 0
                    // While the connection + redirect resolve, no
                    // byte has arrived yet — show "Connecting…"
                    // instead of "Downloaded 0.0 MB / ? — 0%". The
                    // Downloaded text only appears once the first
                    // chunk lands (downloadStarted).
                    Text(
                        if (phase == UpdatePhase.Installing) "Installing… 100%"
                        else if (!downloadStarted) connectPhase ?: "Connecting…"
                        else "Downloaded ${fmtMB(downloaded)} / ${fmtMB(total)} — $pct%",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(Modifier.height(10.dp))
                    if (phase == UpdatePhase.Downloading && !downloadStarted) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp)),
                            color = n.primaryButton,
                            trackColor = n.border
                        )
                    } else {
                        LinearProgressIndicator(
                            progress = {
                                if (phase == UpdatePhase.Installing) 1f
                                else if (total > 0) downloaded.toFloat() / total else 0f
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp)),
                            color = n.primaryButton,
                            trackColor = n.border
                        )
                    }
                }
            }
            if (errorMsg != null) {
                Spacer(Modifier.height(12.dp))
                ErrorText(errorMsg!!)
            }
            Spacer(Modifier.height(14.dp))
            // Buttons (pinned): Later (left) + Download & Install
            // (right). While downloading the primary greys out to
            // "Downloading…".
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(
                    "Later",
                    onClick = { cancelDownloadIfRunning(); onLater() },
                    modifier = Modifier.weight(1f),
                    enabled = phase == UpdatePhase.Idle
                )
                PrimaryButton(
                    if (phase == UpdatePhase.Downloading) "Downloading…" else "Download & Install",
                    onClick = { startDownloadAndInstall() },
                    modifier = Modifier.weight(1f),
                    enabled = phase == UpdatePhase.Idle
                )
            }
        }
    }
}

// ---- v0.1.42: up-to-date dialog (Anipull's AnimatedSuccessCheck,
// Geode's design) ------------------------------------------------------
// Ported from Anipull's Settings.kt AnimatedSuccessCheck
// (2.0-dev1.0), read in full first. One Canvas + two Animatables,
// no new dependency: circle draws 0→1 (~400ms), then the check
// path draws (~300ms), then a gentle pulse ring repeats. The
// check Path is precomputed once in remember — nothing is
// allocated per frame.
// Geode adaptation — do NOT copy Anipull's colours: Anipull draws
// the check in Pink; Geode is black/white/neutral only, so the
// circle, check and pulse ring are drawn in the theme's primary
// text colour (white in dark mode, near-black in light mode).
// Geode has no reduce-motion setting, so it always animates
// (Anipull's reduceMotion branch is dropped, not replaced with a
// setting). The dialog card uses Geode's card style (14dp
// corners, surface colour, Plus Jakarta Sans) — NOT Anipull's
// 20dp card or its fonts. No buttons; BACK / outside tap
// dismisses it. Manual check ONLY — the silent auto-check on
// startup never opens this.
@Composable
private fun AnimatedSuccessCheck() {
    val density = LocalDensity.current
    // Geode's check colour: the theme's primary text colour, not
    // a hardcoded colour and not Anipull's Pink.
    val checkColor = MaterialTheme.colorScheme.onBackground
    val radiusPx = with(density) { 28.dp.toPx() }
    val strokePx = with(density) { 3.dp.toPx() }
    val circleTrim = remember { Animatable(0f) }
    val checkTrim = remember { Animatable(0f) }
    val checkPath = remember(density) {
        Path().apply {
            with(density) {
                moveTo(22.dp.toPx(), 36.dp.toPx())
                lineTo(32.dp.toPx(), 46.dp.toPx())
                lineTo(50.dp.toPx(), 26.dp.toPx())
            }
        }
    }
    val pulse = rememberInfiniteTransition(label = "successPulse")
    val pulseScale by pulse.animateFloat(
        initialValue = 1f, targetValue = 1.6f,
        animationSpec = infiniteRepeatable(animation = tween(1600), repeatMode = RepeatMode.Restart),
        label = "successPulseScale"
    )
    LaunchedEffect(Unit) {
        circleTrim.animateTo(1f, animationSpec = tween(400))
        checkTrim.animateTo(1f, animationSpec = tween(300))
    }
    val measure = remember { PathMeasure() }
    val segment = remember { Path() }
    Canvas(modifier = Modifier.size(72.dp)) {
        val center = Offset(size.width / 2f, size.height / 2f)
        // Pulse ring, only once the check is fully drawn.
        if (checkTrim.value >= 1f) {
            val frac = (pulseScale - 1f) / 0.6f
            drawCircle(
                color = checkColor.copy(alpha = 0.35f * (1f - frac)),
                radius = radiusPx * pulseScale,
                center = center,
                style = Stroke(width = strokePx * 0.75f)
            )
        }
        drawArc(
            color = checkColor,
            startAngle = -90f,
            sweepAngle = 360f * circleTrim.value,
            useCenter = false,
            topLeft = center - Offset(radiusPx, radiusPx),
            size = Size(radiusPx * 2f, radiusPx * 2f),
            style = Stroke(width = strokePx, cap = StrokeCap.Round)
        )
        if (checkTrim.value > 0f) {
            measure.setPath(checkPath, false)
            segment.reset()
            measure.getSegment(0f, measure.length * checkTrim.value, segment)
            drawPath(
                segment,
                color = checkColor,
                style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }
    }
}

/** Manual-check-only up-to-date dialog: the animated check +
 * "You're on the latest version" (bold) + "Geode {version}"
 * (muted). No buttons — BACK / outside tap dismisses it. The
 * silent auto-check on startup never opens this. */
@Composable
fun UpToDateDialog(versionName: String, onDismiss: () -> Unit) {
    val n = LocalNeutral.current
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .clip(CardShape)
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, n.border, CardShape)
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedSuccessCheck()
            Spacer(Modifier.height(16.dp))
            Text(
                "You're on the latest version",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Geode $versionName",
                style = MaterialTheme.typography.bodySmall,
                color = n.mutedText,
                textAlign = TextAlign.Center
            )
        }
    }
}
