package tv.danmaku.ijk.media.player.ffmpeg

/**
 * ijkplayer ffmpeg 工具入口 (对照原版 FFmpegApi.java).
 *
 * native 侧按「类名 FFmpegApi + 静态方法」注册 JNI, 因此必须保持
 * @JvmStatic 静态方法的形式, 不能改成 object 单例的实例方法.
 */
class FFmpegApi private constructor() {

    companion object {
        @JvmStatic
        external fun av_base64_encode(input: ByteArray?): String?
    }
}
