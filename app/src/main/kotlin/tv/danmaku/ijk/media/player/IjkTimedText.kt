package tv.danmaku.ijk.media.player

import android.graphics.Rect

/** 内嵌字幕/位图文本 (对照原版 IjkTimedText.java). */
class IjkTimedText private constructor(
    private val textBounds: Rect?,
    private val textChars: String?,
    private val bitmapData: IntArray?,
) {

    /** 文本字幕 (bounds 恒为占位矩形, 实际布局由上层处理). */
    constructor(bounds: Rect?, text: String?) : this(bounds, text, null)

    /**
     * 位图字幕原始数据:
     *   [0]=planeWidth [1]=planeHeight [2]=bitmapX [3]=bitmapY
     *   [4]=bitmapWidth [5]=bitmapHeight, 其后为 ARGB_8888 像素.
     */
    constructor(bitmap: IntArray) : this(null, null, bitmap)

    fun getBounds(): Rect? = textBounds

    fun getBitmapData(): IntArray? = bitmapData

    fun getText(): String? = textChars
}
