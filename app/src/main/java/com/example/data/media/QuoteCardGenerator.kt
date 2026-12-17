package com.example.data.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.domain.RateCalculator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

object QuoteCardGenerator {

    private const val CARDS_DIR = "generated_cards"
    private const val GOLD_DATE_COLOR = 0xFFDFB859.toInt()
    private const val PURE_BLACK = 0xFF000000.toInt()

    /**
     * Generates the updated BCV quote Bitmap by taking the bundled Bisutería 888 template
     * (or a custom template chosen by the user) and seamlessly rendering the current date
     * and BCV rate in the exact template typography and coordinates.
     */
    suspend fun generateQuoteBitmap(
        context: Context,
        bcvRate: Double,
        dateFormatted: String,
        customTemplateUri: String = "",
    ): Bitmap = withContext(Dispatchers.Default) {
        val baseBitmap = loadBaseTemplate(context, customTemplateUri)
        val mutable = baseBitmap.copy(Bitmap.Config.ARGB_8888, true)
        if (baseBitmap != mutable) {
            baseBitmap.recycle()
        }

        val canvas = Canvas(mutable)
        val w = mutable.width.toFloat()
        val h = mutable.height.toFloat()

        // 1. Date region (covers old 25/11/2026 without touching 9:00AM-6:00PM or Cotización)
        val dateMaskRect = RectF(
            w * 0.30f,
            h * 0.236f,
            w * 0.70f,
            h * 0.285f,
        )

        // 2. Rate region (covers old Bs.922,56 inside inner gold border lines)
        val rateMaskRect = RectF(
            w * 0.098f,
            h * 0.438f,
            w * 0.902f,
            h * 0.638f,
        )

        if (customTemplateUri.isBlank()) {
            // Bundled template has pure black #000000 background with baked-in sample date & rate
            val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = PURE_BLACK
                style = Paint.Style.FILL
            }
            canvas.drawRect(dateMaskRect, maskPaint)
            canvas.drawRect(rateMaskRect, maskPaint)
        } else {
            // Custom template: only erase if old text actually exists in the region, and blend
            // seamlessly with surrounding gradient pixels so NO rectangular highlight ever appears.
            eraseRegionSeamlesslyIfNeeded(mutable, dateMaskRect)
            eraseRegionSeamlesslyIfNeeded(mutable, rateMaskRect)
        }

        // Load bundled Montserrat font for faithful geometric match
        val montserratBase = runCatching {
            ResourcesCompat.getFont(context, R.font.montserrat)
        }.getOrNull() ?: Typeface.SANS_SERIF
        val boldTypeface = Typeface.create(montserratBase, Typeface.BOLD)

        // 3. Draw updated date in champagne gold centered in dateMaskRect
        val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GOLD_DATE_COLOR
            typeface = boldTypeface
            textAlign = Paint.Align.CENTER
            textSize = h * 0.044f
            letterSpacing = 0.02f
        }
        val dateBounds = Rect()
        datePaint.getTextBounds(dateFormatted, 0, dateFormatted.length, dateBounds)
        val dateCenterY = (dateMaskRect.top + dateMaskRect.bottom) / 2f
        val dateBaseline = dateCenterY - dateBounds.exactCenterY()
        canvas.drawText(dateFormatted, w * 0.50f, dateBaseline, datePaint)

        // 4. Draw updated BCV rate (e.g., "Bs.922,56") auto-fitted inside the gold frame
        val rateText = if (bcvRate > 0.0) RateCalculator.formatCardBcvText(bcvRate) else "Bs.--,--"
        val maxRateWidth = w * 0.785f
        val ratePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = boldTypeface
            textAlign = Paint.Align.CENTER
            textSize = h * 0.165f
            letterSpacing = -0.02f
        }
        // Shrink text size smoothly if the number is wider (e.g., 4+ digits like Bs.1.245,80)
        while (ratePaint.measureText(rateText) > maxRateWidth && ratePaint.textSize > h * 0.07f) {
            ratePaint.textSize -= 2f
        }

        val rateBounds = Rect()
        ratePaint.getTextBounds(rateText, 0, rateText.length, rateBounds)
        val rateCenterY = (rateMaskRect.top + rateMaskRect.bottom) / 2f
        val rateBaseline = rateCenterY - rateBounds.exactCenterY()
        canvas.drawText(rateText, w * 0.50f, rateBaseline, ratePaint)

        mutable
    }

    /**
     * Saves the generated Bitmap into the FileProvider-backed cache directory with a unique
     * timestamped filename so WhatsApp never hits a stale or deleted URI while attaching media.
     */
    suspend fun saveForSharing(
        context: Context,
        bitmap: Bitmap,
        dateKey: String = RateCalculator.formatDateKey(),
    ): Uri = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, CARDS_DIR).apply { mkdirs() }
        val now = System.currentTimeMillis()

        // Clean only old cached PNGs (older than 2 minutes) and keep at most 3 recent files
        val existingCards = dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("cotizacion_bcv_") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        existingCards.forEachIndexed { index, file ->
            val isExpired = (now - file.lastModified()) > 120_000L
            if (index >= 3 || (index >= 1 && isExpired)) {
                runCatching { file.delete() }
            }
        }

        val outFile = File(dir, "cotizacion_bcv_${dateKey.replace("-", "")}_$now.png")
        FileOutputStream(outFile).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            outFile,
        )
    }

    /**
     * Removes all temporary generated PNG files from the app cache so automation starts clean.
     */
    suspend fun clearGeneratedCache(context: Context): Int = withContext(Dispatchers.IO) {
        var deletedCount = 0
        val dir = File(context.cacheDir, CARDS_DIR)
        if (dir.exists()) {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && runCatching { file.delete() }.getOrDefault(false)) {
                    deletedCount++
                }
            }
        }
        // Also clear any stray root cache PNG/tmp files without touching system/DB folders
        context.cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".png", true) || file.name.endsWith(".tmp", true))) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    deletedCount++
                }
            }
        }
        deletedCount
    }

    /**
     * Saves a copy of the generated quote card into the device's Pictures/TasaBisu album via MediaStore.
     */
    suspend fun saveToGallery(
        context: Context,
        bitmap: Bitmap,
        dateKey: String = RateCalculator.formatDateKey(),
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val fileName = "Cotizacion_BCV_${dateKey.replace("-", "")}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_PICTURES}/TasaBisu",
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("No se pudo crear el archivo en la galería")

            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.flush()
            } ?: error("No se pudo escribir la imagen")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        }
    }

    private fun loadBaseTemplate(context: Context, customTemplateUri: String): Bitmap {
        if (customTemplateUri.isNotBlank()) {
            runCatching {
                context.contentResolver.openInputStream(Uri.parse(customTemplateUri))?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }.getOrNull()?.let { return it }
        }

        val options = BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeResource(
            context.resources,
            R.drawable.bcv_template_base,
            options,
        ) ?: Bitmap.createBitmap(873, 875, Bitmap.Config.ARGB_8888)
    }

    /**
     * Erases old baked-in text inside [rect] on a custom template ONLY when high-contrast text
     * pixels are actually detected. If the custom template already has a clean/blank space for
     * the date or rate, leaves the background 100% untouched.
     *
     * When old text IS present, reconstructs the background using VERTICAL column-by-column
     * interpolation from clean pixels just above and below [rect] (rejecting bright text/gold
     * graphics and smoothly bridging gaps + horizontal smoothing). This faithfully preserves
     * centered radial gradients (brighter in the center, darker near the edges) without ever
     * creating a dark or light rectangular box.
     */
    private fun eraseRegionSeamlesslyIfNeeded(bitmap: Bitmap, rect: RectF) {
        val bw = bitmap.width
        val bh = bitmap.height
        val left = rect.left.toInt().coerceIn(0, bw - 1)
        val top = rect.top.toInt().coerceIn(0, bh - 1)
        val right = rect.right.toInt().coerceIn(left + 1, bw)
        val bottom = rect.bottom.toInt().coerceIn(top + 1, bh)
        val rw = right - left
        val rh = bottom - top
        if (rw <= 2 || rh <= 2) return

        // Sample clean background luminance along the top & bottom perimeter of the rect
        val borderSamples = IntArray(40)
        var sampleCount = 0
        val topSampleY = (top - 3).coerceAtLeast(0)
        val bottomSampleY = (bottom + 2).coerceAtMost(bh - 1)
        for (i in 0 until 20) {
            val sx = left + ((rw - 1) * i) / 19
            borderSamples[sampleCount++] = pixelLuminance(bitmap.getPixel(sx, topSampleY))
            borderSamples[sampleCount++] = pixelLuminance(bitmap.getPixel(sx, bottomSampleY))
        }
        borderSamples.sort(0, sampleCount)
        val bgLuminance = borderSamples[sampleCount / 4]

        val pixels = IntArray(rw * rh)
        bitmap.getPixels(pixels, 0, rw, left, top, rw, rh)

        // Detect actual high-contrast text (white/gold letters), never a soft radial background glow
        var brightPixels = 0
        val textThreshold = bgLuminance + 75
        for (p in pixels) {
            if (pixelLuminance(p) > textThreshold) {
                brightPixels++
            }
        }
        // If less than 0.4% of the area has bright text pixels, the template is already clean -> skip!
        if (brightPixels * 250 < pixels.size) return

        // Sample clean background strips just ABOVE and BELOW each column to preserve radial gradients
        val maxBgLum = bgLuminance + 42
        val rawTop = IntArray(rw) { col ->
            sampleCleanVerticalStrip(
                bitmap = bitmap,
                x = left + col,
                startY = (top - 12).coerceAtLeast(0),
                endY = (top - 1).coerceAtLeast(0),
                maxBgLum = maxBgLum,
            )
        }
        val rawBottom = IntArray(rw) { col ->
            sampleCleanVerticalStrip(
                bitmap = bitmap,
                x = left + col,
                startY = bottom.coerceAtMost(bh - 1),
                endY = (bottom + 11).coerceAtMost(bh - 1),
                maxBgLum = maxBgLum,
            )
        }

        val fallbackColor = Color.rgb(bgLuminance, bgLuminance, bgLuminance)
        fillMissingEdgeColumns(rawTop, fallbackColor)
        fillMissingEdgeColumns(rawBottom, fallbackColor)

        val topEdgeColors = smoothColorArray(rawTop, radius = 18)
        val bottomEdgeColors = smoothColorArray(rawBottom, radius = 18)

        val featherPx = 10f
        val maxRowF = (rh - 1).coerceAtLeast(1).toFloat()
        for (row in 0 until rh) {
            val rowOffset = row * rw
            val ty = row / maxRowF
            val edgeAlphaY = minOf(
                (row + 1) / featherPx,
                (rh - row) / featherPx,
                1f,
            )
            for (col in 0 until rw) {
                val fillColor = lerpColor(topEdgeColors[col], bottomEdgeColors[col], ty)
                val edgeAlphaX = minOf(
                    (col + 1) / featherPx,
                    (rw - col) / featherPx,
                    1f,
                )
                val alpha = minOf(edgeAlphaX, edgeAlphaY)
                pixels[rowOffset + col] = if (alpha >= 0.99f) {
                    fillColor
                } else {
                    lerpColor(pixels[rowOffset + col], fillColor, alpha)
                }
            }
        }
        bitmap.setPixels(pixels, 0, rw, left, top, rw, rh)
    }

    /**
     * Averages clean dark background pixels along a short vertical strip at column [x].
     * Returns -1 if all pixels in the strip are bright foreground elements (e.g., diamond or title).
     */
    private fun sampleCleanVerticalStrip(
        bitmap: Bitmap,
        x: Int,
        startY: Int,
        endY: Int,
        maxBgLum: Int,
    ): Int {
        val lo = minOf(startY, endY)
        val hi = maxOf(startY, endY)
        var rSum = 0
        var gSum = 0
        var bSum = 0
        var count = 0
        for (y in lo..hi) {
            val c = bitmap.getPixel(x, y)
            if (pixelLuminance(c) <= maxBgLum) {
                rSum += Color.red(c)
                gSum += Color.green(c)
                bSum += Color.blue(c)
                count++
            }
        }
        return if (count > 0) {
            Color.rgb(rSum / count, gSum / count, bSum / count)
        } else {
            -1
        }
    }

    /**
     * Bridges any missing (-1) columns by linearly interpolating between nearest valid neighbors.
     */
    private fun fillMissingEdgeColumns(colors: IntArray, fallbackColor: Int) {
        val n = colors.size
        var firstValid = -1
        for (i in 0 until n) {
            if (colors[i] != -1) {
                firstValid = i
                break
            }
        }
        if (firstValid == -1) {
            colors.fill(fallbackColor)
            return
        }
        for (i in 0 until firstValid) {
            colors[i] = colors[firstValid]
        }
        var lastValid = firstValid
        var i = firstValid + 1
        while (i < n) {
            if (colors[i] != -1) {
                if (i - lastValid > 1) {
                    val span = (i - lastValid).toFloat()
                    for (k in (lastValid + 1) until i) {
                        colors[k] = lerpColor(colors[lastValid], colors[i], (k - lastValid) / span)
                    }
                }
                lastValid = i
            }
            i++
        }
        for (k in (lastValid + 1) until n) {
            colors[k] = colors[lastValid]
        }
    }

    /**
     * Applies a horizontal box-average smoothing pass to eliminate noise/sparkles along the edge.
     */
    private fun smoothColorArray(colors: IntArray, radius: Int): IntArray {
        val n = colors.size
        val out = IntArray(n)
        for (i in 0 until n) {
            val lo = (i - radius).coerceAtLeast(0)
            val hi = (i + radius).coerceAtMost(n - 1)
            var rSum = 0
            var gSum = 0
            var bSum = 0
            val count = hi - lo + 1
            for (j in lo..hi) {
                val c = colors[j]
                rSum += Color.red(c)
                gSum += Color.green(c)
                bSum += Color.blue(c)
            }
            out[i] = Color.rgb(rSum / count, gSum / count, bSum / count)
        }
        return out
    }

    private fun pixelLuminance(color: Int): Int {
        return (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000
    }

    private fun lerpColor(c1: Int, c2: Int, t: Float): Int {
        val clamped = t.coerceIn(0f, 1f)
        val inv = 1f - clamped
        val r = (Color.red(c1) * inv + Color.red(c2) * clamped).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * inv + Color.green(c2) * clamped).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * inv + Color.blue(c2) * clamped).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
