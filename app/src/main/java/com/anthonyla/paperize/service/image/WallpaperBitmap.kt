package com.anthonyla.paperize.service.image

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.HardwareRenderer
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.net.Uri
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import com.anthonyla.paperize.core.ScalingType
import com.anthonyla.paperize.domain.model.WallpaperEffects
import com.anthonyla.paperize.domain.model.WallpaperFrame
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.PreferredColorConfig
import com.awxkee.jxlcoder.ScaleMode
import java.io.ByteArrayInputStream
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val TAG = "WallpaperBitmap"
private const val MAX_BLUR_RADIUS = 25.0f
private const val SKIA_SIGMA_PER_RADIUS = 0.57735f
private const val SKIA_SIGMA_OFFSET = 0.5f

private const val VIGNETTE_DIVISOR = 150f
private const val VIGNETTE_MIN_RADIUS = 1f
private const val VIGNETTE_INNER_ALPHA = 0.1f
private const val VIGNETTE_OUTER_ALPHA = 0.8f
private val VIGNETTE_GRADIENT_POSITIONS = floatArrayOf(0f, 0.7f, 1f)

internal fun blurSigma(percent: Int) = SKIA_SIGMA_PER_RADIUS * (percent / 100f * MAX_BLUR_RADIUS) + SKIA_SIGMA_OFFSET

fun retrieveBitmap(
    context: Context,
    wallpaperUri: Uri,
    width: Int,
    height: Int,
    scaling: ScalingType,
    preserveSourceOverflow: Boolean,
    blurFitBackground: Boolean,
    frame: WallpaperFrame = WallpaperFrame(),
): Bitmap? {
    var cropped = false
    val zoom = if (scaling == ScalingType.FILL && !preserveSourceOverflow) frame.zoom else 1f
    val bitmap =
        decodeBitmap(
            context.contentResolver,
            wallpaperUri,
            (width * zoom).roundToInt(),
            (height * zoom).roundToInt(),
            scaling,
            allowUpscaling = true,
            requireMutable = true,
        ) { decodedWidth, decodedHeight ->
            if (
                scaling == ScalingType.FILL &&
                    !preserveSourceOverflow &&
                    (decodedWidth > width || decodedHeight > height)
            ) {
                val cropX = ((decodedWidth - width) * frame.x).toInt()
                val cropY = ((decodedHeight - height) * frame.y).toInt()
                Rect(cropX, cropY, cropX + width, cropY + height)
            } else if (scaling == ScalingType.NONE) {
                centeredCrop(decodedWidth, decodedHeight, width, height).also { cropped = it != null }
            } else {
                null
            }
        }

    // Exact canvas, or the launcher rescales FIT and NONE
    if (bitmap == null || scaling == ScalingType.FILL || scaling == ScalingType.STRETCH) return bitmap
    if (cropped && bitmap.hasAlpha() && bitmap.width == width && bitmap.height == height) {
        Canvas(bitmap).drawColor(Color.BLACK, PorterDuff.Mode.DST_OVER)
    }
    return centerOnCanvas(bitmap, width, height, blurredBackdrop = scaling == ScalingType.FIT && blurFitBackground)
}

internal fun centeredCrop(width: Int, height: Int, targetWidth: Int, targetHeight: Int): Rect? {
    val x = (width - targetWidth).coerceAtLeast(0) / 2
    val y = (height - targetHeight).coerceAtLeast(0) / 2
    return if (x > 0 || y > 0) Rect(x, y, width - x, height - y) else null
}

/** EXIF orientation already applied by ImageDecoder. */
internal fun decodeBitmap(
    contentResolver: ContentResolver,
    uri: Uri,
    targetWidth: Int,
    targetHeight: Int,
    scaling: ScalingType,
    allowUpscaling: Boolean,
    openedFile: AssetFileDescriptor? = null,
    requireMutable: Boolean = false,
    crop: (decodedWidth: Int, decodedHeight: Int) -> Rect? = { _, _ -> null },
): Bitmap? =
    try {
        val source =
            if (openedFile == null) ImageDecoder.createSource(contentResolver, uri)
            else ImageDecoder.createSource { openedFile }
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val (scaledWidth, scaledHeight) =
                calculateDecodeSize(info.size.width, info.size.height, targetWidth, targetHeight, scaling)
            val width = if (allowUpscaling) scaledWidth else minOf(info.size.width, scaledWidth)
            val height = if (allowUpscaling) scaledHeight else minOf(info.size.height, scaledHeight)
            decoder.setTargetSize(width, height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setOnPartialImageListener { true }
            decoder.isMutableRequired = requireMutable
            crop(width, height)?.let { decoder.crop = it }
        }
    } catch (e: Exception) {
        // ImageDecoder has no JPEG XL decoder; fall back before giving up, so both
        // the static and live paths share the one decode this function owns.
        decodeJxlBitmap(
            contentResolver,
            uri,
            targetWidth,
            targetHeight,
            scaling,
            allowUpscaling,
            requireMutable,
            crop,
        ) ?: run {
            Log.w(TAG, "Could not decode $uri", e)
            null
        }
    } catch (e: OutOfMemoryError) {
        Log.e(TAG, "OOM decoding $uri", e)
        null
    }

/** JPEG XL has no platform decoder on Android, so decode through libjxl instead. */
private fun decodeJxlBitmap(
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
                    rect.width() > 0 && rect.height() > 0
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

private fun centerOnCanvas(source: Bitmap, canvasW: Int, canvasH: Int, blurredBackdrop: Boolean): Bitmap {
    if (source.width == canvasW && source.height == canvasH) return source
    fun centered(width: Float, height: Float) =
        RectF((canvasW - width) / 2f, (canvasH - height) / 2f, (canvasW + width) / 2f, (canvasH + height) / 2f)
    val result = createBitmap(canvasW, canvasH)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    Canvas(result).apply {
        if (blurredBackdrop) {
            val backdrop = createBlurredBackdrop(source)
            val cover = maxOf(canvasW.toFloat() / backdrop.width, canvasH.toFloat() / backdrop.height)
            drawBitmap(backdrop, null, centered(backdrop.width * cover, backdrop.height * cover), paint)
            backdrop.recycle()
        } else {
            drawColor(Color.BLACK)
        }
        drawBitmap(source, null, centered(source.width.toFloat(), source.height.toFloat()), paint)
    }
    source.recycle()
    return result
}

private fun drawVignette(canvas: Canvas, width: Int, height: Int, percent: Int) {
    val centerX = width / 2f
    val centerY = height / 2f
    val radius = (hypot(centerX, centerY) * (1 - percent / VIGNETTE_DIVISOR)).coerceAtLeast(VIGNETTE_MIN_RADIUS)
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader =
                RadialGradient(
                    centerX,
                    centerY,
                    radius,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.argb((VIGNETTE_INNER_ALPHA * 255).toInt(), 0, 0, 0),
                        Color.argb((VIGNETTE_OUTER_ALPHA * 255).toInt(), 0, 0, 0),
                    ),
                    VIGNETTE_GRADIENT_POSITIONS,
                    Shader.TileMode.CLAMP,
                )
        }
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
}

private fun adjustBitmapBrightness(source: Bitmap, brightnessFactor: Float) {
    if (brightnessFactor == 1.0f) return
    val paint =
        Paint().apply {
            colorFilter =
                ColorMatrixColorFilter(
                    ColorMatrix().apply {
                        setScale(brightnessFactor, brightnessFactor, brightnessFactor, 1f)
                    }
                )
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
        }
    Canvas(source).drawBitmap(source, 0f, 0f, paint)
}

fun getAdaptiveBrightnessMultiplier(context: Context, brightness: Float): Float {
    return BrightnessCalculator.getAdaptiveMultiplier(context.resources.configuration.isNightModeActive, brightness)
}

fun adaptiveBrightnessAdjustment(context: Context, source: Bitmap) {
    val brightness = BrightnessCalculator.calculateBitmapBrightness(source)
    adjustBitmapBrightness(source, getAdaptiveBrightnessMultiplier(context, brightness))
}

fun processBitmap(source: Bitmap, effects: WallpaperEffects): Bitmap {
    if (!effects.isActive) return source
    if (effects.activeBlur == 0) return processBitmapCpu(source, effects)

    try {
        return processBitmapGpu(source, effects)
    } catch (e: Exception) {
        Log.w(TAG, "GPU effects pipeline failed, falling back to CPU", e)
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "OOM in GPU effects pipeline, falling back to CPU", e)
    }

    return processBitmapCpu(source, effects)
}

private fun processBitmapGpu(source: Bitmap, effects: WallpaperEffects): Bitmap {
    val w = source.width
    val h = source.height

    val imageReader =
        ImageReader.newInstance(
            w,
            h,
            PixelFormat.RGBA_8888,
            1,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
    val renderNode = RenderNode("EffectsChain")
    val hardwareRenderer = HardwareRenderer()

    try {
        hardwareRenderer.setSurface(imageReader.surface)
        hardwareRenderer.setContentRoot(renderNode)
        renderNode.setPosition(0, 0, w, h)

        val chain = buildList {
            if (effects.activeDarken > 0) {
                val factor = (100 - effects.activeDarken) / 100f
                val matrix = ColorMatrix().apply { setScale(factor, factor, factor, 1f) }
                add(RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix)))
            }
            val radius = (effects.activeBlur / 100f) * MAX_BLUR_RADIUS
            add(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
            if (effects.activeGrayscale > 0) {
                val matrix = ColorMatrix().apply { setSaturation(1 - effects.activeGrayscale / 100f) }
                add(RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix)))
            }
        }
        renderNode.setRenderEffect(chain.reduce { inner, outer -> RenderEffect.createChainEffect(outer, inner) })

        val canvas = renderNode.beginRecording()
        canvas.drawBitmap(source, 0f, 0f, null)

        if (effects.activeVignette > 0) {
            drawVignette(canvas, w, h, effects.activeVignette)
        }

        renderNode.endRecording()

        hardwareRenderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()

        return checkNotNull(imageReader.acquireNextImage()) { "Failed to acquire rendered image" }
            .use { image ->
                checkNotNull(image.hardwareBuffer) { "Failed to acquire hardware buffer" }
                    .use { buffer ->
                        val bitmap =
                            checkNotNull(Bitmap.wrapHardwareBuffer(buffer, null)) { "Failed to wrap hardware buffer" }
                        try {
                            checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, true)) {
                                "Failed to copy hardware bitmap"
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
            }
    } finally {
        hardwareRenderer.destroy()
        renderNode.discardDisplayList()
        imageReader.close()
    }
}

private fun processBitmapCpu(source: Bitmap, effects: WallpaperEffects): Bitmap {
    val result = if (source.isMutable) source else source.copy(source.config ?: Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(result)
    if (effects.activeDarken > 0 || effects.activeGrayscale > 0) {
        val colorMatrix = ColorMatrix()
        if (effects.activeGrayscale > 0) colorMatrix.setSaturation(1 - effects.activeGrayscale / 100f)
        if (effects.activeDarken > 0) {
            val factor = (100 - effects.activeDarken) / 100f
            colorMatrix.postConcat(ColorMatrix().apply { setScale(factor, factor, factor, 1f) })
        }
        val paint =
            Paint().apply {
                colorFilter = ColorMatrixColorFilter(colorMatrix)
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
            }
        canvas.drawBitmap(result, 0f, 0f, paint)
    }
    if (effects.activeVignette > 0) drawVignette(canvas, result.width, result.height, effects.activeVignette)
    return result
}
