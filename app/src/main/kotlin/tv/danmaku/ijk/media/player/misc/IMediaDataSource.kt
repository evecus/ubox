package tv.danmaku.ijk.media.player.misc

/**
 * 字节流数据源 (对照原版 IMediaDataSource.java).
 *
 * native 侧通过 JNI 按方法名 readAt/getSize/close 调用, 方法名不可改.
 */
interface IMediaDataSource {

    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int

    fun getSize(): Long

    fun close()
}
