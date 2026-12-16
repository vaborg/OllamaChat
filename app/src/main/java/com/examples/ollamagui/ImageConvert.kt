package com.examples.ollamagui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Android side of ImagePrep: re-encode an image Claude/Gemini can't take
 *  (HEIC, too big) as JPEG q85 with the long side ≤ 1568 px.
 *  ImageDecoder decodes HEIC, applies the photo's EXIF rotation and scales
 *  while decoding, so a 50 MP photo never becomes a full-size bitmap. */
object ImageConvert {

    /** A safe copy, or [img] itself if no conversion is needed or it fails. */
    fun toSafe(img: ImageData): ImageData {
        if (!ImagePrep.needsConversion(img.mime, ImagePrep.byteSize(img.base64))) return img
        var bmp: Bitmap? = null
        return try {
            val bytes = Base64.decode(img.base64, Base64.DEFAULT)
            val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val (w, h) = ImagePrep.targetSize(info.size.width, info.size.height)
                decoder.setTargetSize(w, h)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE   // compress() needs a software bitmap
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            ImageData("image/jpeg", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
        } catch (e: Exception) {
            img
        } catch (e: OutOfMemoryError) {
            img
        } finally {
            bmp?.recycle()
        }
    }
}
