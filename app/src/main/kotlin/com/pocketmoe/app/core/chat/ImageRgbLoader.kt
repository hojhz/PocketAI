package com.pocketmoe.app.core.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import java.io.IOException

data class RgbImage(
    val width: Int,
    val height: Int,
    val rgb: ByteArray,
)

/** Decodes an image, applies EXIF rotation and converts it to packed RGB for libmtmd. */
object ImageRgbLoader {
    const val MAX_LONG_EDGE = 1280
    private const val CACHE_CAPACITY = 2

    private data class CacheKey(
        val path: String,
        val length: Long,
        val modified: Long,
    )

    private val cache = object : LinkedHashMap<CacheKey, RgbImage>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, RgbImage>?): Boolean =
            size > CACHE_CAPACITY
    }

    @Synchronized
    fun load(file: File): RgbImage {
        if (!file.isFile) throw IOException("图片不存在")
        val key = CacheKey(file.absolutePath, file.length(), file.lastModified())
        cache[key]?.let { return it }
        val image = decode(file)
        cache[key] = image
        return image
    }

    private fun decode(file: File): RgbImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("无法解码图片")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_LONG_EDGE * 2) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
            ?: throw IOException("无法解码图片")
        var current = decoded
        try {
            current = applyExif(file, current)
            val longEdge = maxOf(current.width, current.height)
            if (longEdge > MAX_LONG_EDGE) {
                val scale = MAX_LONG_EDGE.toFloat() / longEdge
                val width = (current.width * scale).toInt().coerceAtLeast(1)
                val height = (current.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(current, width, height, true)
                if (scaled !== current) {
                    current.recycle()
                    current = scaled
                }
            }
            val width = current.width
            val height = current.height
            val pixels = IntArray(width * height)
            current.getPixels(pixels, 0, width, 0, 0, width, height)
            val rgb = ByteArray(width * height * 3)
            var offset = 0
            for (pixel in pixels) {
                rgb[offset++] = ((pixel shr 16) and 0xFF).toByte()
                rgb[offset++] = ((pixel shr 8) and 0xFF).toByte()
                rgb[offset++] = (pixel and 0xFF).toByte()
            }
            return RgbImage(width, height, rgb)
        } finally {
            if (current !== decoded) current.recycle()
            decoded.recycle()
        }
    }

    private fun applyExif(file: File, bitmap: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        val transformed = Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true,
        )
        if (transformed !== bitmap) bitmap.recycle()
        return transformed
    }
}
