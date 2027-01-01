package tv.danmaku.ijk.media.player.misc

/**
 * 自定义 IO 回调 (对照原版 IAndroidIO.java).
 *
 * native 侧通过 JNI 按方法名 open/read/seek/close 调用, 方法名不可改.
 */
interface IAndroidIO {

    fun open(url: String): Int

    fun read(buffer: ByteArray, size: Int): Int

    fun seek(offset: Long, whence: Int): Long

    fun close(): Int
}
