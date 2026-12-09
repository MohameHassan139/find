package com.example.myapplication.utils

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.widget.ImageView
import androidx.annotation.DrawableRes
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.example.myapplication.R
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

/**
 * High-clarity circular avatar loader matching iOS UserAvatarView / RemoteImage sharpness.
 *
 * Glide's built-in `.circleCrop()` internally applies `DownsampleStrategy.CENTER_INSIDE`,
 * which downsamples non-square photos along their longest dimension first and then upscales
 * the shorter dimension inside `CircleCrop`, causing noticeable blur on landscape/portrait
 * avatars. This loader decodes at 2x supersampled resolution in ARGB_8888 using
 * `CENTER_OUTSIDE` and performs progressive multi-step area-averaged halving + anti-aliased
 * circular shader rendering with hardware mipmaps enabled.
 */
object AvatarLoader {

    fun loadCircle(
        imageView: ImageView,
        url: String?,
        @DrawableRes placeholderRes: Int = R.drawable.ic_avatar_placeholder
    ) {
        val ctx = imageView.context ?: return
        if (!isContextValid(ctx)) return

        if (url.isNullOrBlank()) {
            Glide.with(imageView).clear(imageView)
            imageView.setImageResource(placeholderRes)
            return
        }

        val density = imageView.resources.displayMetrics.density
        val fallbackPx = (56f * density).toInt().coerceAtLeast(1)
        val viewPx = listOf(
            imageView.width,
            imageView.height,
            imageView.layoutParams?.width ?: 0,
            imageView.layoutParams?.height ?: 0
        ).firstOrNull { it > 0 } ?: fallbackPx

        // 2x supersampled render target for crisp downsampling + smooth circular edges
        val renderSizePx = (viewPx * 2).coerceIn((112f * density).toInt(), 512)

        Glide.with(imageView)
            .load(url)
            .diskCacheStrategy(DiskCacheStrategy.ALL)
            .format(DecodeFormat.PREFER_ARGB_8888)
            .downsample(DownsampleStrategy.CENTER_OUTSIDE)
            .override(renderSizePx, renderSizePx)
            .transform(HighQualityCircleCrop)
            .placeholder(placeholderRes)
            .error(placeholderRes)
            .dontAnimate()
            .into(imageView)
    }

    private fun isContextValid(context: Context): Boolean {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return !current.isDestroyed && !current.isFinishing
            }
            current = current.baseContext
        }
        return true
    }
}

/**
 * Progressive multi-step downsampling + circular anti-aliased crop transformation.
 */
object HighQualityCircleCrop : BitmapTransformation() {

    private const val ID = "com.example.myapplication.utils.HighQualityCircleCrop.1"
    private val ID_BYTES = ID.toByteArray(CHARSET)

    override fun transform(
        pool: BitmapPool,
        toTransform: Bitmap,
        outWidth: Int,
        outHeight: Int
    ): Bitmap {
        val targetSize = min(outWidth, outHeight).coerceAtLeast(1)
        val srcW = toTransform.width
        val srcH = toTransform.height
        if (srcW <= 0 || srcH <= 0) return toTransform

        val squareSize = min(srcW, srcH)
        var cropX = (srcW - squareSize) / 2f
        var cropY = (srcH - squareSize) / 2f
        var currentBitmap = toTransform
        var currentSquareSize = squareSize
        var ownsCurrent = false

        val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

        // First crop + progressive 2x halving while > 2x targetSize so every source pixel
        // contributes via area-averaging (eliminating single-pass bilinear aliasing).
        while (currentSquareSize / 2 >= targetSize) {
            val nextSize = max(currentSquareSize / 2, targetSize)
            val stepBitmap = pool.get(nextSize, nextSize, Bitmap.Config.ARGB_8888)
            stepBitmap.setHasAlpha(true)

            val canvas = Canvas(stepBitmap)
            val matrix = Matrix().apply {
                postTranslate(-cropX, -cropY)
                val scale = nextSize.toFloat() / currentSquareSize.toFloat()
                postScale(scale, scale)
            }
            canvas.drawBitmap(currentBitmap, matrix, scalePaint)

            if (ownsCurrent) {
                pool.put(currentBitmap)
            }
            currentBitmap = stepBitmap
            currentSquareSize = nextSize
            cropX = 0f
            cropY = 0f
            ownsCurrent = true
        }

        val result = pool.get(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        result.setHasAlpha(true)

        val shader = BitmapShader(currentBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val finalScale = targetSize.toFloat() / currentSquareSize.toFloat()
        val shaderMatrix = Matrix().apply {
            postTranslate(-cropX, -cropY)
            postScale(finalScale, finalScale)
        }
        shader.setLocalMatrix(shaderMatrix)

        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
            this.shader = shader
        }

        val radius = targetSize / 2f
        val outCanvas = Canvas(result)
        outCanvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        outCanvas.drawCircle(radius, radius, radius, circlePaint)

        if (ownsCurrent) {
            pool.put(currentBitmap)
        }

        result.setHasMipMap(true)
        return result
    }

    override fun equals(other: Any?): Boolean = other is HighQualityCircleCrop

    override fun hashCode(): Int = ID.hashCode()

    override fun updateDiskCacheKey(messageDigest: MessageDigest) {
        messageDigest.update(ID_BYTES)
    }
}
