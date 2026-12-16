package com.examples.ollamagui

import java.util.Locale

/** When an image must be converted before going to Claude or Gemini, and to
 *  what size. Pure (JVM-tested); the Bitmap work is in ImageConvert. */
object ImagePrep {

    val ACCEPTED: Set<String> = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
    const val MAX_BYTES = 1_500_000   // history resends images; Gemini caps a request near 20 MB
    const val MAX_SIDE = 1568

    fun needsConversion(mime: String, sizeBytes: Int): Boolean =
        mime.lowercase(Locale.ROOT) !in ACCEPTED || sizeBytes > MAX_BYTES

    /** (w, h) scaled so the long side is at most MAX_SIDE, aspect kept. */
    fun targetSize(w: Int, h: Int): Pair<Int, Int> {
        val long = maxOf(w, h)
        if (long <= MAX_SIDE) return w to h
        val scale = MAX_SIDE.toDouble() / long
        return Math.round(w * scale).toInt() to Math.round(h * scale).toInt()
    }

    /** Decoded size of a base64 string (no padding precision needed). */
    fun byteSize(base64: String): Int = (base64.length.toLong() * 3 / 4).toInt()
}
