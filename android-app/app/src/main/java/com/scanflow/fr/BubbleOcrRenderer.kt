package com.scanflow.fr

import android.graphics.*
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcrLineBox(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val text: String
)

data class BubbleGroup(
    val pageIdx: Int,
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val lines: List<OcrLineBox>,
    val sourceText: String,
    var translatedText: String = ""
)

object BubbleOcrRenderer {
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private fun iou(a: OcrLineBox, b: OcrLineBox): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        if (ix2 <= ix1 || iy2 <= iy1) return 0f
        val inter = (ix2 - ix1) * (iy2 - iy1).toFloat()
        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1).toFloat()
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1).toFloat()
        return inter / max(1f, areaA + areaB - inter)
    }

    suspend fun detectAndGroupBubbles(pageIdx: Int, imgBytes: ByteArray): List<BubbleGroup> {
        val bitmap = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size) ?: return emptyList()
        val h = bitmap.height
        val w = bitmap.width
        val allLines = mutableListOf<OcrLineBox>()

        if (h <= 2400) {
            val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val txt = line.text.trim()
                    if (txt.isEmpty() || (txt.length == 1 && !txt[0].isLetterOrDigit())) continue
                    allLines.add(OcrLineBox(box.left.coerceAtLeast(0), box.top.coerceAtLeast(0), box.right.coerceAtMost(w), box.bottom.coerceAtMost(h), txt))
                }
            }
        } else {
            val sliceH = 1600
            val overlap = 220
            var y = 0
            while (y < h) {
                val yEnd = min(h, y + sliceH)
                val strip = Bitmap.createBitmap(bitmap, 0, y, w, yEnd - y)
                val result = recognizer.process(InputImage.fromBitmap(strip, 0)).await()
                strip.recycle()
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val box = line.boundingBox ?: continue
                        val txt = line.text.trim()
                        if (txt.isEmpty() || (txt.length == 1 && !txt[0].isLetterOrDigit())) continue
                        val nb = OcrLineBox(
                            box.left.coerceAtLeast(0),
                            (box.top + y).coerceAtLeast(0),
                            box.right.coerceAtMost(w),
                            (box.bottom + y).coerceAtMost(h),
                            txt
                        )
                        if (allLines.none { iou(nb, it) > 0.35f }) {
                            allLines.add(nb)
                        }
                    }
                }
                if (yEnd >= h) break
                y += sliceH - overlap
            }
        }
        bitmap.recycle()
        return groupLines(pageIdx, allLines)
    }

    private fun shouldMerge(a: OcrLineBox, b: OcrLineBox): Boolean {
        val hA = max(12, a.y2 - a.y1)
        val hB = max(12, b.y2 - b.y1)
        val avgH = (hA + hB) / 2f
        val vGap = max(0, max(a.y1, b.y1) - min(a.y2, b.y2))
        val hOverlap = min(a.x2, b.x2) - max(a.x1, b.x1)
        val hGap = max(0, -hOverlap)
        val cxA = (a.x1 + a.x2) / 2f
        val cxB = (b.x1 + b.x2) / 2f
        val maxW = max(a.x2 - a.x1, b.x2 - b.x1)
        if (vGap <= avgH * 0.75f && (hOverlap > 0 || abs(cxA - cxB) < max(maxW * 0.5f, avgH * 1.6f))) return true
        if (vGap == 0 && hGap <= avgH * 0.9f) return true
        return false
    }

    private fun groupLines(pageIdx: Int, boxes: List<OcrLineBox>): List<BubbleGroup> {
        if (boxes.isEmpty()) return emptyList()
        val n = boxes.size
        val parent = IntArray(n) { it }
        fun find(i: Int): Int {
            var x = i
            while (parent[x] != x) {
                parent[x] = parent[parent[x]]
                x = parent[x]
            }
            return x
        }
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (shouldMerge(boxes[i], boxes[j])) {
                    val ri = find(i)
                    val rj = find(j)
                    if (ri != rj) parent[rj] = ri
                }
            }
        }
        val clusters = mutableMapOf<Int, MutableList<OcrLineBox>>()
        boxes.forEachIndexed { idx, b -> clusters.getOrPut(find(idx)) { mutableListOf() }.add(b) }

        return clusters.values.map { cl ->
            cl.sortWith(compareBy({ it.y1 / 12 }, { it.x1 }))
            BubbleGroup(
                pageIdx = pageIdx,
                x1 = cl.minOf { it.x1 },
                y1 = cl.minOf { it.y1 },
                x2 = cl.maxOf { it.x2 },
                y2 = cl.maxOf { it.y2 },
                lines = cl,
                sourceText = cl.joinToString(" ") { it.text }
            )
        }.sortedWith(compareBy({ it.y1 / 40 }, { it.x1 }))
    }

    private fun sampleBgColor(bmp: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int): Int {
        val pad = 2
        val ox1 = (x1 - pad).coerceAtLeast(0)
        val oy1 = (y1 - pad).coerceAtLeast(0)
        val ox2 = (x2 + pad).coerceAtMost(bmp.width - 1)
        val oy2 = (y2 + pad).coerceAtMost(bmp.height - 1)
        val rs = mutableListOf<Int>()
        val gs = mutableListOf<Int>()
        val bs = mutableListOf<Int>()
        var whiteCount = 0
        var blackCount = 0
        val stepX = max(1, (ox2 - ox1) / 10)
        val stepY = max(1, (oy2 - oy1) / 10)
        fun addPx(p: Int) {
            val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
            rs.add(r); gs.add(g); bs.add(b)
            if (r > 230 && g > 230 && b > 230) whiteCount++
            else if (r < 30 && g < 30 && b < 30) blackCount++
        }
        for (x in ox1..ox2 step stepX) {
            addPx(bmp.getPixel(x, oy1))
            addPx(bmp.getPixel(x, oy2))
        }
        for (y in oy1..oy2 step stepY) {
            addPx(bmp.getPixel(ox1, y))
            addPx(bmp.getPixel(ox2, y))
        }
        if (rs.isEmpty()) return Color.WHITE
        if (whiteCount >= rs.size * 0.4f) return Color.WHITE
        if (blackCount >= rs.size * 0.55f) return Color.rgb(16, 16, 20)
        rs.sort(); gs.sort(); bs.sort()
        val mid = rs.size / 2
        return Color.rgb(rs[mid], gs[mid], bs[mid])
    }

    fun renderTranslatedPage(origBytes: ByteArray, bubbles: List<BubbleGroup>, fontScale: Float = 1.0f): ByteArray {
        val decoded = BitmapFactory.decodeByteArray(origBytes, 0, origBytes.size) ?: return origBytes
        val bmp = decoded.copy(Bitmap.Config.ARGB_8888, true)
        decoded.recycle()

        val canvas = Canvas(bmp)
        val cleanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val strokePaint = TextPaint(textPaint).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }

        for (b in bubbles) {
            val fr = b.translatedText.trim()
            if (fr.isEmpty()) continue
            val bgColor = sampleBgColor(bmp, b.x1, b.y1, b.x2, b.y2)
            cleanPaint.color = bgColor
            // Clean each line generously + fill inner oval to erase any stray English strokes/shadows
            for (ln in b.lines) {
                canvas.drawRoundRect(
                    (ln.x1 - 8).coerceAtLeast(0).toFloat(),
                    (ln.y1 - 7).coerceAtLeast(0).toFloat(),
                    (ln.x2 + 8).coerceAtMost(bmp.width).toFloat(),
                    (ln.y2 + 7).coerceAtMost(bmp.height).toFloat(),
                    8f, 8f, cleanPaint
                )
            }
            if (b.lines.size > 1) {
                canvas.drawOval(
                    b.x1.toFloat(), b.y1.toFloat(),
                    b.x2.toFloat(), b.y2.toFloat(),
                    cleanPaint
                )
            }

            val rawW = max(24, b.x2 - b.x1)
            val rawH = max(20, b.y2 - b.y1)
            // Keep text inside oval bubble bounds (~82% width) so top/bottom corners don't overflow
            val insetX = max(4, (rawW * 0.09f).toInt())
            val insetY = max(2, (rawH * 0.04f).toInt())
            val tx1 = (b.x1 + insetX).coerceAtLeast(2)
            val ty1 = (b.y1 + insetY).coerceAtLeast(2)
            val tx2 = (b.x2 - insetX).coerceAtMost(bmp.width - 2)
            val ty2 = (b.y2 - insetY).coerceAtMost(bmp.height - 2)
            val boxW = max(20, tx2 - tx1)
            val boxH = max(16, ty2 - ty1)

            val lum = 0.299 * Color.red(bgColor) + 0.587 * Color.green(bgColor) + 0.114 * Color.blue(bgColor)
            val fgColor = if (lum > 140) Color.rgb(18, 18, 22) else Color.rgb(248, 248, 250)
            val outlineColor = if (lum > 140) Color.WHITE else Color.rgb(15, 15, 20)

            val maxSize = max(9f, min(30f, boxH * 0.40f) * fontScale)
            val minSize = 6f
            var chosenSize = minSize
            var chosenLayout: StaticLayout? = null
            var sz = maxSize
            while (sz >= minSize) {
                textPaint.textSize = sz
                val layout = StaticLayout.Builder.obtain(fr, 0, fr.length, textPaint, boxW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.04f)
                    .build()
                val fitsWidth = (0 until layout.lineCount).all { layout.getLineWidth(it) <= boxW + 1f }
                if (layout.height <= boxH && fitsWidth) {
                    chosenSize = sz
                    chosenLayout = layout
                    break
                }
                sz -= 1f
            }
            val finalLayout = chosenLayout ?: run {
                chosenSize = minSize
                textPaint.textSize = minSize
                StaticLayout.Builder.obtain(fr, 0, fr.length, textPaint, boxW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 0.96f)
                    .build()
            }

            val startY = ty1 + max(0, (boxH - finalLayout.height) / 2)
            canvas.save()
            canvas.clipRect(tx1, ty1, tx2, ty2)
            canvas.translate(tx1.toFloat(), startY.toFloat())
            // Only draw thin proportional outline on mid-tone / textured backgrounds
            if (lum in 55.0..195.0) {
                strokePaint.textSize = chosenSize
                strokePaint.strokeWidth = max(1.5f, chosenSize * 0.14f)
                strokePaint.color = outlineColor
                val sLayout = StaticLayout.Builder.obtain(fr, 0, fr.length, strokePaint, boxW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.08f)
                    .build()
                sLayout.draw(canvas)
            }
            textPaint.color = fgColor
            finalLayout.draw(canvas)
            canvas.restore()
        }

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
