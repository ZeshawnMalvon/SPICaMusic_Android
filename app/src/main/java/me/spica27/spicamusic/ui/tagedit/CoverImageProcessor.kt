package me.spica27.spicamusic.ui.tagedit

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream

/**
 * 把用户选中的图片处理成可写进音频文件的封面。
 *
 * 直接写原图会让文件暴涨（一张手机照片 5 MB，塞进 MP3 里等于翻倍），
 * 而封面在界面上最大也就铺满一屏，1200px 足够。统一压成 JPEG。
 */
object CoverImageProcessor {
    /** 封面长边上限；车机 1440×1920 竖屏下仍有余量 */
    private const val MAX_DIMENSION = 1200

    private const val JPEG_QUALITY = 88

    data class Cover(
        val bytes: ByteArray,
        val mimeType: String,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Cover) return false
            return bytes.contentEquals(other.bytes) && mimeType == other.mimeType
        }

        override fun hashCode(): Int = 31 * bytes.contentHashCode() + mimeType.hashCode()
    }

    suspend fun load(
        resolver: ContentResolver,
        uri: Uri,
    ): Cover? =
        withContext(Dispatchers.IO) {
            runCatching { loadBlocking(resolver, uri) }
                .onFailure { Timber.tag(TAG).w(it, "读取封面图片失败: $uri") }
                .getOrNull()
        }

    private fun loadBlocking(
        resolver: ContentResolver,
        uri: Uri,
    ): Cover? {
        val bounds =
            BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options =
            BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        val decoded =
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                ?: return null

        val scaled =
            if (maxOf(decoded.width, decoded.height) > MAX_DIMENSION) {
                val ratio = MAX_DIMENSION.toFloat() / maxOf(decoded.width, decoded.height)
                val width = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val height = (decoded.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, width, height, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

        return try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            Cover(bytes = out.toByteArray(), mimeType = "image/jpeg")
        } finally {
            scaled.recycle()
        }
    }

    /** 采样率取 2 的幂，保证采样后仍不小于目标尺寸 */
    private fun sampleSizeFor(
        width: Int,
        height: Int,
    ): Int {
        var sample = 1
        var longest = maxOf(width, height)
        while (longest / 2 >= MAX_DIMENSION) {
            longest /= 2
            sample *= 2
        }
        return sample
    }

    private const val TAG = "CoverImageProcessor"
}
