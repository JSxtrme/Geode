package com.js.geode

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Share as image (v0.1.43, JS 2026-11-30, Clera screenshot): render the
 * summary into a PNG and share it. The image is drawn with plain
 * Android Canvas + StaticLayout — no new dependency, no screenshot
 * library, no offscreen Compose host (an unattached ComposeView does
 * not compose reliably). It contains the summary's REAL content and
 * imitates the CURRENT theme: the colours are passed in from the
 * active theme (light / dark / AMOLED — the caller reads
 * MaterialTheme.colorScheme.background / onBackground and LocalNeutral,
 * so AMOLED's pitch black comes through with no hardcoded light/dark
 * values here). Fixed 1080px wide, dynamic height, Plus Jakarta Sans
 * from the app's own font files.
 *
 * v0.1.45 (JS 2026-11-30): REVERTED to the v0.1.43 plain style —
 * JS's verdict on the v0.1.44 mirror was "Nope the new one looks
 * worse": its ratio was bad (~9:21, far taller than the old one)
 * and the letter-spaced "KEY TAKEAWAYS" label wrapped to two
 * lines. So the render is the old one again (a plain muted
 * "Category · Source" line, ExtraBold title, inline "1." numbers,
 * a plain "KEY TAKEAWAYS" label with no letter-spacing, no meta
 * line) with ONLY one addition: the summary sits inside the
 * rounded card (the v0.1.44 SummaryBox card). Every size is the
 * Detail's own dp/sp value at 3px per dp/sp (1080px = a 360dp
 * screen).
 *
 * The options UI is a CENTERED Dialog (JS 2026-11-30: "maybe it shows
 * in the middle in a popup not below like clera, coz it may be called
 * a copy") — NOT a bottom sheet. Styled like the v0.1.42 up-to-date
 * dialog (CardShape, surface colour, 1dp border, Plus Jakarta Sans).
 * Dismiss via outside tap / back; blocked while the image is
 * rendering (the render is a local bitmap draw, typically <1s).
 */

private const val IMAGE_WIDTH_PX = 1080
/** Safety cap for pathological multi-thousand-word summaries — the
 * summary body is truncated (with "…") only if the height would
 * exceed this. Real summaries land at ~2000–4000px. */
private const val IMAGE_MAX_HEIGHT_PX = 12000

/** One measured block in the image: its height, the gap above it, and
 * how to draw it at the given top-left (x, y). */
private data class ImageBlock(
    val heightPx: Int,
    val gapBeforePx: Int,
    val draw: (Canvas, Float, Float) -> Unit
)

/** Centered share-options popup: "Share as text" / "Share as image". */
@Composable
fun ShareOptionsDialog(
    renderingImage: Boolean,
    onDismiss: () -> Unit,
    onShareText: () -> Unit,
    onShareImage: () -> Unit
) {
    val n = LocalNeutral.current
    Dialog(onDismissRequest = { if (!renderingImage) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CardShape)
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, n.border, CardShape)
                .padding(vertical = 8.dp)
        ) {
            Text(
                "Share summary",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
            )
            ShareOptionRow(
                icon = Icons.Filled.Description,
                label = "Share as text",
                enabled = !renderingImage,
                showSpinner = false,
                onClick = onShareText
            )
            Box(
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(n.border)
            )
            ShareOptionRow(
                icon = Icons.Filled.Image,
                label = if (renderingImage) "Rendering image…" else "Share as image",
                enabled = !renderingImage,
                showSpinner = renderingImage,
                onClick = onShareImage
            )
        }
    }
}

@Composable
private fun ShareOptionRow(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    showSpinner: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f)
        )
        if (showSpinner) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp
            )
        }
    }
}

/**
 * Render [summary] to a PNG in cacheDir/shared/ and return the file,
 * or null on any failure (the caller shows a toast). Runs on
 * Dispatchers.Default — bitmap work, never the main thread. The
 * colours are the ACTIVE theme's resolved tokens (see the file doc);
 * nothing here hardcodes light/dark/AMOLED.
 */
suspend fun renderSummaryImagePng(
    context: Context,
    summary: Summary,
    background: Color,
    text: Color,
    secondary: Color,
    muted: Color,
    border: Color,
    surface: Color
): File? = withContext(Dispatchers.Default) {
    try {
        val bgInt = background.toArgb()
        val textInt = text.toArgb()
        val secondaryInt = secondary.toArgb()
        val mutedInt = muted.toArgb()
        val borderInt = border.toArgb()
        val surfaceInt = surface.toArgb()

        // Title is ExtraBold again (v0.1.45 reverts the v0.1.44
        // Bold change — JS asked for the OLD render back, only the
        // Summary card added).
        val titleFont = ResourcesCompat.getFont(context, R.font.plus_jakarta_sans_extrabold)
            ?: Typeface.DEFAULT_BOLD
        val labelFont = ResourcesCompat.getFont(context, R.font.plus_jakarta_sans_semibold)
            ?: Typeface.DEFAULT_BOLD
        val bodyFont = ResourcesCompat.getFont(context, R.font.plus_jakarta_sans_regular)
            ?: Typeface.DEFAULT

        // 3px per dp/sp: the image is 1080px wide = a 360dp screen.
        // Every size below is the Detail's own dp/sp value x 3.
        val padX = 72
        val padTop = 72
        val padBottom = 64
        val contentW = IMAGE_WIDTH_PX - padX * 2
        val dividerH = 2
        val footerSize = 32f

        fun textLayout(
            value: String,
            font: Typeface,
            sizePx: Float,
            colorInt: Int,
            spacingMult: Float,
            width: Int = contentW,
            maxLines: Int = Int.MAX_VALUE
        ): StaticLayout {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = font
                textSize = sizePx
                color = colorInt
            }
            val builder = StaticLayout.Builder.obtain(value, 0, value.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, spacingMult)
                .setIncludePad(false)
            if (maxLines != Int.MAX_VALUE) {
                builder.setMaxLines(maxLines)
                    .setEllipsize(TextUtils.TruncateAt.END)
            }
            return builder.build()
        }

        fun textBlock(layout: StaticLayout, gapBeforePx: Int): ImageBlock =
            ImageBlock(layout.height, gapBeforePx) { canvas, x, y ->
                canvas.save()
                canvas.translate(x, y)
                layout.draw(canvas)
                canvas.restore()
            }

        // Build every block for a given summary body (so the height
        // cap below can retry with a truncated body). Returns the
        // blocks plus the summary-body layout height, which the cap
        // uses to estimate how much body text to cut.
        fun buildBlocks(summaryText: String): Pair<List<ImageBlock>, Int> {
            val blocks = mutableListOf<ImageBlock>()
            // 1. Category · Source — a plain muted line, as in
            // v0.1.43 (the v0.1.44 pill is gone).
            val metaParts = listOf(summary.category, summary.source)
                .filter { it.isNotBlank() }
            if (metaParts.isNotEmpty()) {
                blocks += textBlock(
                    textLayout(
                        metaParts.joinToString(" · "),
                        bodyFont, 39f, mutedInt, 18f / 13f
                    ),
                    0
                )
            }
            // 2. Title — titleLarge (ExtraBold 20sp, lineHeight 26sp),
            // end-padded 32dp like the Detail, max 3 lines with
            // ellipsis. Gap from the "Category · Source" line is 8dp.
            blocks += textBlock(
                textLayout(
                    summary.title, titleFont, 60f, textInt, 26f / 20f,
                    width = contentW - 96, maxLines = 3
                ),
                if (blocks.isEmpty()) 0 else 24
            )
            // 3. Takeaways — "KEY TAKEAWAYS" (plain SemiBold 12sp
            // label, NO letter-spacing — the v0.1.44 letter-spacing
            // is what broke it into two lines), then each takeaway
            // as a plain paragraph with its number inline ("1. …"),
            // bodyMedium 15sp, rows spaced 12dp. As in v0.1.43.
            if (summary.takeaways.isNotEmpty()) {
                blocks += textBlock(
                    textLayout(
                        "KEY TAKEAWAYS", labelFont, 36f, secondaryInt, 16f / 12f
                    ),
                    48
                )
                summary.takeaways.forEachIndexed { i, t ->
                    blocks += textBlock(
                        textLayout(
                            "${i + 1}. $t", bodyFont, 45f, textInt, 22f / 15f
                        ),
                        36
                    )
                }
            }
            // 4. Summary card — the ONLY v0.1.44 element that
            // survives: the Detail's SummaryBox (CardShape 14dp,
            // surface bg, 1dp border, 16dp padding; "Summary"
            // in titleSmall SemiBold 15sp + 8dp + body in bodyMedium
            // 15sp / secondary).
            var bodyH = 0
            if (summaryText.isNotBlank()) {
                val cardPad = 48
                val innerW = contentW - cardPad * 2
                val headLayout = textLayout("Summary", labelFont, 45f, textInt, 20f / 15f, width = innerW)
                val bodyLayout = textLayout(summaryText, bodyFont, 45f, secondaryInt, 22f / 15f, width = innerW)
                bodyH = bodyLayout.height
                val cardH = cardPad + headLayout.height + 24 + bodyLayout.height + cardPad
                blocks += ImageBlock(cardH, 60) { canvas, x, y ->
                    val rect = RectF(x, y, x + contentW, y + cardH)
                    canvas.drawRoundRect(
                        rect, 42f, 42f,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = surfaceInt }
                    )
                    canvas.drawRoundRect(
                        rect, 42f, 42f,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = borderInt
                            style = Paint.Style.STROKE
                            strokeWidth = 3f
                        }
                    )
                    canvas.save()
                    canvas.translate(x + cardPad, y + cardPad)
                    headLayout.draw(canvas)
                    canvas.restore()
                    canvas.save()
                    canvas.translate(x + cardPad, y + cardPad + headLayout.height + 24)
                    bodyLayout.draw(canvas)
                    canvas.restore()
                }
            }
            return blocks to bodyH
        }

        val footerLayout = textLayout("— Saved with Geode", bodyFont, footerSize, mutedInt, 1.2f)
        fun totalHeight(blocks: List<ImageBlock>): Int =
            padTop + blocks.sumOf { it.heightPx + it.gapBeforePx } +
                48 + dividerH + 24 + footerLayout.height + padBottom

        var summaryText = summary.summary
        var (blocks, bodyH) = buildBlocks(summaryText)
        var totalH = totalHeight(blocks)
        if (totalH > IMAGE_MAX_HEIGHT_PX && summaryText.isNotBlank() && bodyH > 0) {
            // Pathological summary only: shrink the body to fit. The
            // body is inside the card block; estimate chars-per-px
            // from its layout height.
            val charsPerPx = summaryText.length.toFloat() / bodyH
            val keep = (summaryText.length - ((totalH - IMAGE_MAX_HEIGHT_PX) * charsPerPx).toInt() - 50)
                .coerceAtLeast(100)
            summaryText = summaryText.take(keep).trimEnd() + "…"
            blocks = buildBlocks(summaryText).first
            totalH = totalHeight(blocks).coerceAtMost(IMAGE_MAX_HEIGHT_PX)
        }

        val bitmap = Bitmap.createBitmap(IMAGE_WIDTH_PX, totalH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(bgInt)
            var y = padTop
            for (block in blocks) {
                y += block.gapBeforePx
                block.draw(canvas, padX.toFloat(), y.toFloat())
                y += block.heightPx
            }
            y += 48
            canvas.drawRect(
                padX.toFloat(), y.toFloat(),
                (IMAGE_WIDTH_PX - padX).toFloat(), (y + dividerH).toFloat(),
                Paint().apply { color = borderInt }
            )
            y += dividerH + 24
            canvas.save()
            canvas.translate(padX.toFloat(), y.toFloat())
            footerLayout.draw(canvas)
            canvas.restore()

            val dir = File(context.cacheDir, "shared").apply { mkdirs() }
            val file = File(dir, "geode-summary-${summary.id}.png")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            file
        } finally {
            bitmap.recycle()
        }
    } catch (_: Exception) {
        null
    }
}

/** Share a rendered PNG via the system share sheet (FileProvider URI). */
fun shareImageFile(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(
        context, "${context.packageName}.fileprovider", file
    )
    context.startActivity(
        Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.let { Intent.createChooser(it, "Share summary") }
    )
}
