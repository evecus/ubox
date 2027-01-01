package tv.danmaku.ijk.media.player.annotations

/**
 * 标记会被 native 代码通过 JNI (GetFieldID) 直接读写的字段.
 * 对应 Java 版的 @AccessedByNative, 仅作文档约定 (本项目无 JNI 代码生成器).
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.SOURCE)
annotation class AccessedByNative

/** 标记会被 native 代码通过 JNI (GetStaticMethodID / GetMethodID) 调用的静态方法. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class CalledByNative
