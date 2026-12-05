package com.caprichooms.capricore

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Native Kotlin port of CapriCore's v1.3.1 HSV 3-region recolor engine (avatar-colors.mjs)
 * supporting hair, greenBody, and redBody custom tints across both WebView (?c=) and Overlay.
 */
class CapriAvatarRecolor(context: Context) {

    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.cacheDir, "avatar_recolor").apply { mkdirs() }
    private val memoryCache = object : LruCache<String, ByteArray>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    fun getRecoloredPng(assetPath: String, artKey: String): ByteArray? {
        if (artKey.length != 18) return null
        val cacheKey = sha256("$assetPath|$artKey")
        memoryCache.get(cacheKey)?.let { return it }

        val diskFile = File(cacheDir, "$cacheKey.png")
        if (diskFile.exists() && diskFile.length() > 64) {
            val bytes = diskFile.readBytes()
            memoryCache.put(cacheKey, bytes)
            return bytes
        }

        val srcBitmap = appContext.assets.open(assetPath).use { BitmapFactory.decodeStream(it) }
            ?: return null
        val recolored = recolorBitmap(srcBitmap, artKey)
        if (recolored !== srcBitmap) srcBitmap.recycle()

        val baos = ByteArrayOutputStream()
        recolored.compress(Bitmap.CompressFormat.PNG, 100, baos)
        recolored.recycle()
        val outBytes = baos.toByteArray()
        memoryCache.put(cacheKey, outBytes)
        try {
            diskFile.writeBytes(outBytes)
        } catch (_: Throwable) {
        }
        return outBytes
    }

    fun recolorBitmap(source: Bitmap, artKey: String): Bitmap {
        if (artKey.length != 18) return source
        val hairHsv = hexToHsv(artKey.substring(0, 6))
        val greenHsv = hexToHsv(artKey.substring(6, 12))
        val redHsv = hexToHsv(artKey.substring(12, 18))

        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        val hairTargetHue = 174f
        val greenTargetHue = 148f
        val redTargetHue = 348f

        val hairDelta = hairHsv[0] - hairTargetHue
        val greenDelta = greenHsv[0] - greenTargetHue
        val redDelta = redHsv[0] - redTargetHue

        val hsv = FloatArray(3)
        for (i in pixels.indices) {
            val c = pixels[i]
            val a = Color.alpha(c)
            if (a < 16) continue

            Color.colorToHSV(c, hsv)
            val hue = hsv[0]
            val sat = hsv[1]
            val value = hsv[2]

            // Preserve outlines (very low brightness) and bright white hair stars (low sat + high val)
            if (value < 0.09f || (sat < 0.14f && value > 0.72f)) continue

            when {
                // Cyan/teal hair spectrum (~155..205 deg)
                sat >= 0.22f && hue in 155f..210f -> {
                    hsv[0] = wrapHue(hue + hairDelta)
                    hsv[1] = (sat * (hairHsv[1] / 0.82f).coerceIn(0.35f, 1.45f)).coerceIn(0f, 1f)
                    hsv[2] = (value * (0.45f + 0.65f * hairHsv[2])).coerceIn(0f, 1f)
                    pixels[i] = Color.HSVToColor(a, hsv)
                }
                // Cyber green accent spectrum (~85..154 deg)
                sat >= 0.25f && hue in 85f..154.9f -> {
                    hsv[0] = wrapHue(hue + greenDelta)
                    hsv[1] = (sat * (greenHsv[1] / 0.85f).coerceIn(0.35f, 1.45f)).coerceIn(0f, 1f)
                    hsv[2] = (value * (0.45f + 0.65f * greenHsv[2])).coerceIn(0f, 1f)
                    pixels[i] = Color.HSVToColor(a, hsv)
                }
                // Crimson red jacket/stripe spectrum (320..360 or 0..22 deg)
                sat >= 0.26f && (hue >= 320f || hue <= 24f) -> {
                    hsv[0] = wrapHue(hue + redDelta)
                    hsv[1] = (sat * (redHsv[1] / 0.88f).coerceIn(0.35f, 1.45f)).coerceIn(0f, 1f)
                    hsv[2] = (value * (0.45f + 0.65f * redHsv[2])).coerceIn(0f, 1f)
                    pixels[i] = Color.HSVToColor(a, hsv)
                }
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun hexToHsv(hex6: String): FloatArray {
        val rgb = hex6.toIntOrNull(16) ?: 0x68EEFF
        val r = ((rgb shr 16) and 0xFF) / 255f
        val g = ((rgb shr 8) and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f
        val maxV = max(r, max(g, b))
        val minV = min(r, min(g, b))
        val d = maxV - minV
        var h = 0f
        if (d > 1e-4f) {
            h = when (maxV) {
                r -> ((g - b) / d) % 6f
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            } * 60f
            if (h < 0f) h += 360f
        }
        val s = if (maxV <= 1e-4f) 0f else d / maxV
        return floatArrayOf(h, s, maxV)
    }

    private fun wrapHue(h: Float): Float {
        var r = h % 360f
        if (r < 0f) r += 360f
        return r
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
