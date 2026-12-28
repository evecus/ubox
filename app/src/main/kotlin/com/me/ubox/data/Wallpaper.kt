package com.me.ubox.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.InputStream

/**
 * 全界面背景壁纸.
 *
 * 选中的图片缩放后复制到私有目录 (原图被移动/删除不受影响, 也不用长期持有读取授权);
 * 文件存在 = 已设置壁纸.
 */
object Wallpaper {

    const val RELATIVE_PATH = "wallpaper/wallpaper.jpg"
    private const val MAX_SIDE = 2560
    private const val THUMBNAIL_SIDE = 480

    private val _image = MutableStateFlow<ImageBitmap?>(null)
    val image: StateFlow<ImageBitmap?> = _image.asStateFlow()

    private const val KEY_SCRIM = "wallpaper_scrim"

    /** 是否在壁纸上压一层半透明蒙版 (默认开启). 与图片分开保存, 换图/清除壁纸不影响它. */
    private val _scrim = MutableStateFlow(true)
    val scrim: StateFlow<Boolean> = _scrim.asStateFlow()

    fun setScrim(on: Boolean) {
        _scrim.value = on
        Ctx.prefs.edit().putBoolean(KEY_SCRIM, on).apply()
    }

    private fun file(): File = File(Ctx.filesDir, RELATIVE_PATH)

    fun load() {
        _scrim.value = Ctx.prefs.getBoolean(KEY_SCRIM, true)
        _image.value = try {
            file().takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }
        } catch (_: Throwable) {
            null
        }
    }

    /** 设为背景. 解码耗时, 在 IO 线程调用. 失败返回 false, 原背景不变. */
    fun set(context: Context, uri: Uri): Boolean = try {
        val bitmap = decode(MAX_SIDE) { context.contentResolver.openInputStream(uri) }
        if (bitmap == null) {
            false
        } else {
            val target = file()
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "wallpaper.tmp")
            val written = tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (written && tmp.renameTo(target)) {
                _image.value = bitmap.asImageBitmap()
                true
            } else {
                tmp.delete()
                false
            }
        }
    } catch (_: Throwable) {
        // 含 OutOfMemoryError: 超大图片在低内存盒子上可能解不开.
        false
    }

    /** 图片列表用的小图; 解码失败返回 null. 在 IO 线程调用. */
    fun thumbnail(file: File): Bitmap? = try {
        decode(THUMBNAIL_SIDE) { file.inputStream() }
    } catch (_: Throwable) {
        null
    }

    /** 恢复主题原本的背景. */
    fun clear() {
        file().delete()
        _image.value = null
    }

    private fun decode(maxSide: Int, open: () -> InputStream?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // 只读尺寸时 decodeStream 固定返回 null, 不能用返回值判断成败.
        (open() ?: return null).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = open()?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        // 手机照片常靠 EXIF 标记方向, BitmapFactory 不会自动旋转.
        val orientation = try {
            open()?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        } catch (_: Exception) {
            null
        }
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
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
