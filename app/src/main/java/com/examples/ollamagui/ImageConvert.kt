package com.examples.ollamagui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream

/** Android side of ImagePrep: re-encode an image Claude/Gemini can't take
 *  (HEIC, too big) as JPEG q85 with the long side ≤ 1568 px. */
object ImageConvert {

    /** A safe copy, or [img] itself if no conversion is needed or it fails. */
    fun toSafe(img: ImageData): ImageData {
        if (!ImagePrep.needsConversion(img.mime, ImagePrep.byteSize(img.base64))) return img
        return try {
            val bytes = Base64.decode(img.base64, Base64.DEFAULT)
            val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return img
            val (w, h) = ImagePrep.targetSize(src.width, src.height)
            val scaled = if (w == src.width && h == src.height) src
            else Bitmap.createScaledBitmap(src, w, h, true)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            if (scaled !== src) scaled.recycle()
            src.recycle()
            ImageData("image/jpeg", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
        } catch (e: Exception) {
            img
        } catch (e: OutOfMemoryError) {
            img
        }
    }
}
