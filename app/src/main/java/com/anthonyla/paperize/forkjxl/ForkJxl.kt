package com.anthonyla.paperize.forkjxl

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import coil3.ImageLoader
import com.anthonyla.paperize.core.ScalingType
import com.anthonyla.paperize.service.image.calculateDecodeSize
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.PreferredColorConfig
import com.awxkee.jxlcoder.ScaleMode
import com.awxkee.jxlcoder.coil.JxlDecoder
import java.io.ByteArrayInputStream

private const val TAG = "ForkJxl"

/** Coil needs the JPEG XL decoder factory for album thumbnails and library covers. */
fun forkImageLoader(context: Context): ImageLoader =
    ImageLoader.Builder(context)
        .components { add(JxlDecoder.Factory()) }
        .build()

/** JPEG XL has no platform decoder on Android, so decode through libjxl instead. */
internal fun decodeJxlBitmap(
    contentResolver: ContentResolver,
    uri: Uri,
    targetWidth: Int,
    targetHeight: Int,
    scaling: ScalingType,
    allowUpscaling: Boolean,
    requireMutable: Boolean,
    crop: (decodedWidth: Int, decodedHeight: Int) -> Rect?,
): Bitmap? =
    try {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        if (!JxlCoder.isJXL(bytes)) return null
        val size = JxlCoder.getSize(bytes) ?: return null
        val orientation =
            try {
                ExifInterface(ByteArrayInputStream(bytes))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (e: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }
        val swapsAxes =
            orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE
        val sourceWidth = if (swapsAxes) size.height else size.width
        val sourceHeight = if (swapsAxes) size.width else size.height
        val (scaledWidth, scaledHeight) =
            calculateDecodeSize(sourceWidth, sourceHeight, targetWidth, targetHeight, scaling)
        val orientedWidth = if (allowUpscaling) scaledWidth else minOf(sourceWidth, scaledWidth)
        val orientedHeight = if (allowUpscaling) scaledHeight else minOf(sourceHeight, scaledHeight)
        val decodeWidth = if (swapsAxes) orientedHeight else orientedWidth
        val decodeHeight = if (swapsAxes) orientedWidth else orientedHeight
        val scaleMode = if (scaling == ScalingType.STRETCH) ScaleMode.RESIZE else ScaleMode.FIT
        var bitmap =
            JxlCoder.decodeSampled(bytes, decodeWidth, decodeHeight, PreferredColorConfig.RGBA_8888, scaleMode)
        bitmap = applyOrientation(bitmap, orientation)
        crop(bitmap.width, bitmap.height)?.let { rect ->
            if (
                rect.left >= 0 &&
                    rect.top >= 0 &&
                    rect.right <= bitmap.width &&
                    rect.bottom <= bitmap.height &&
                    rect.width() > 0 &&
                    rect.height() > 0
            ) {
                val cropped = Bitmap.createBitmap(bitmap, rect.left, rect.top, rect.width(), rect.height())
                if (cropped !== bitmap) bitmap.recycle()
                bitmap = cropped
            }
        }
        if (requireMutable && !bitmap.isMutable) {
            val mutable = checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, true))
            bitmap.recycle()
            bitmap = mutable
        }
        bitmap
    } catch (e: Exception) {
        Log.w(TAG, "Could not decode JPEG XL $uri", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.e(TAG, "OOM decoding JPEG XL $uri", e)
        null
    }

/** The same rotation ImageDecoder applies from EXIF, for the JPEG XL path. */
private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        else -> return bitmap
    }
    val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (transformed !== bitmap) bitmap.recycle()
    return transformed
}
