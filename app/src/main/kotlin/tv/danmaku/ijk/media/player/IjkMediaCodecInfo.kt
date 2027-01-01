package tv.danmaku.ijk.media.player

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.os.Build
import android.text.TextUtils
import android.util.Log
import java.util.Locale
import java.util.TreeMap

/**
 * MediaCodec 解码器打分表 (对照原版 IjkMediaCodecInfo.java).
 *
 * 硬解时 native 侧回调 [IjkMediaPlayer.OnMediaCodecSelectListener], 由
 * [IjkMediaPlayer.DefaultMediaCodecSelect] 按此表挑选最优解码器组件.
 */
class IjkMediaCodecInfo private constructor() {

    lateinit var mCodecInfo: MediaCodecInfo
    var mRank: Int = 0
    var mMimeType: String? = null

    companion object {

        const val TAG = "IjkMediaCodecInfo"

        const val RANK_MAX = 1000
        const val RANK_TESTED = 800
        const val RANK_ACCEPTABLE = 700
        const val RANK_LAST_CHANCE = 600
        const val RANK_SECURE = 300
        const val RANK_SOFTWARE = 200
        const val RANK_NON_STANDARD = 100
        const val RANK_NO_SENSE = 0

        private var sKnownCodecList: MutableMap<String, Int>? = null

        @get:Synchronized
        private val knownCodecList: MutableMap<String, Int>
            get() {
                var list = sKnownCodecList
                if (list != null) return list

                list = TreeMap(String.CASE_INSENSITIVE_ORDER)

                // ----- Nvidia -----
                // Tegra3 / Nexus 7 (2012), Tegra K1 / Nexus 9
                list["OMX.Nvidia.h264.decode"] = RANK_TESTED
                list["OMX.Nvidia.h264.decode.secure"] = RANK_SECURE

                // ----- Intel -----
                // Atom Z3735 / Teclast X98 Air, Atom Z2560 / Dell Venue 7 3730
                list["OMX.Intel.hw_vd.h264"] = RANK_TESTED + 1
                list["OMX.Intel.VideoDecoder.AVC"] = RANK_TESTED

                // ----- Qualcomm -----
                // MSM8260 / Xiaomi MI 1S
                list["OMX.qcom.video.decoder.avc"] = RANK_TESTED
                list["OMX.ittiam.video.decoder.avc"] = RANK_NO_SENSE

                // ----- Samsung -----
                // Exynos 3110 / Nexus S
                list["OMX.SEC.avc.dec"] = RANK_TESTED
                list["OMX.SEC.AVC.Decoder"] = RANK_TESTED - 1
                // OMX.SEC.avcdec 在 GT-9100 上会乱序输出画面
                list["OMX.SEC.avcdec"] = RANK_TESTED - 2
                list["OMX.SEC.avc.sw.dec"] = RANK_SOFTWARE
                // Exynos 5 ?
                list["OMX.Exynos.avc.dec"] = RANK_TESTED
                list["OMX.Exynos.AVC.Decoder"] = RANK_TESTED - 1

                // ------ Huawei hisilicon ------
                // Kirin 910 / HONOR 3C, Kirin 920 / HONOR 6
                list["OMX.k3.video.decoder.avc"] = RANK_TESTED
                list["OMX.IMG.MSVDX.Decoder.AVC"] = RANK_TESTED

                // ----- TI -----
                // TI OMAP4460 / Galaxy Nexus
                list["OMX.TI.DUCATI1.VIDEO.DECODER"] = RANK_TESTED

                // ------ RockChip ------
                // Youku TVBox
                list["OMX.rk.video_decoder.avc"] = RANK_TESTED

                // ------ AMLogic -----
                // MiBox1 / 1s / 2
                list["OMX.amlogic.avc.decoder.awesome"] = RANK_TESTED

                // ------ Marvell ------
                // Lenovo A788t
                list["OMX.MARVELL.VIDEO.HW.CODA7542DECODER"] = RANK_TESTED
                list["OMX.MARVELL.VIDEO.H264DECODER"] = RANK_SOFTWARE

                // --------------- Useless codec ---------------
                list["OMX.google.h264.decoder"] = RANK_SOFTWARE
                list["OMX.google.h264.lc.decoder"] = RANK_SOFTWARE
                list["OMX.k3.ffmpeg.decoder"] = RANK_SOFTWARE
                list["OMX.ffmpeg.video.decoder"] = RANK_SOFTWARE
                list["OMX.sprd.soft.h264.decoder"] = RANK_SOFTWARE

                sKnownCodecList = list
                return list
            }

        fun setupCandidate(codecInfo: MediaCodecInfo?, mimeType: String?): IjkMediaCodecInfo? {
            if (codecInfo == null) return null

            var name = codecInfo.name
            if (TextUtils.isEmpty(name)) return null

            name = name.lowercase(Locale.US)
            val rank: Int = when {
                !name.startsWith("omx.") -> RANK_NON_STANDARD
                name.startsWith("omx.pv") -> RANK_SOFTWARE
                name.startsWith("omx.google.") -> RANK_SOFTWARE
                name.startsWith("omx.ffmpeg.") -> RANK_SOFTWARE
                name.startsWith("omx.k3.ffmpeg.") -> RANK_SOFTWARE
                name.startsWith("omx.avcodec.") -> RANK_SOFTWARE
                name.startsWith("omx.ittiam.") -> RANK_NO_SENSE
                name.startsWith("omx.mtk.") -> {
                    // MTK 仅 4.3+ 与 MIUI 6 (4.2.1) 可用
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) {
                        RANK_NO_SENSE
                    } else {
                        RANK_TESTED
                    }
                }
                else -> {
                    val knownRank = knownCodecList[name]
                    if (knownRank != null) {
                        knownRank
                    } else {
                        try {
                            val cap = codecInfo.getCapabilitiesForType(mimeType)
                            if (cap != null) RANK_ACCEPTABLE else RANK_LAST_CHANCE
                        } catch (_: Throwable) {
                            RANK_LAST_CHANCE
                        }
                    }
                }
            }

            val candidate = IjkMediaCodecInfo()
            candidate.mCodecInfo = codecInfo
            candidate.mRank = rank
            candidate.mMimeType = mimeType
            return candidate
        }
    }

    fun dumpProfileLevels(mimeType: String?) {
        try {
            val caps = mCodecInfo.getCapabilitiesForType(mimeType)
            var maxProfile = 0
            var maxLevel = 0
            if (caps != null) {
                for (profileLevel in caps.profileLevels) {
                    if (profileLevel == null) continue
                    maxProfile = maxOf(maxProfile, profileLevel.profile)
                    maxLevel = maxOf(maxLevel, profileLevel.level)
                }
            }
            Log.i(TAG, getProfileLevelName(maxProfile, maxLevel))
        } catch (_: Throwable) {
            Log.i(TAG, "profile-level: exception")
        }
    }

    private fun getProfileLevelName(profile: Int, level: Int): String =
        String.format(Locale.US, " %s Profile Level %s (%d,%d)",
            getProfileName(profile), getLevelName(level), profile, level)

    private fun getProfileName(profile: Int): String = when (profile) {
        CodecProfileLevel.AVCProfileBaseline -> "Baseline"
        CodecProfileLevel.AVCProfileMain -> "Main"
        CodecProfileLevel.AVCProfileExtended -> "Extends"
        CodecProfileLevel.AVCProfileHigh -> "High"
        CodecProfileLevel.AVCProfileHigh10 -> "High10"
        CodecProfileLevel.AVCProfileHigh422 -> "High422"
        CodecProfileLevel.AVCProfileHigh444 -> "High444"
        else -> "Unknown"
    }

    private fun getLevelName(level: Int): String = when (level) {
        CodecProfileLevel.AVCLevel1 -> "1"
        CodecProfileLevel.AVCLevel1b -> "1b"
        CodecProfileLevel.AVCLevel11 -> "11"
        CodecProfileLevel.AVCLevel12 -> "12"
        CodecProfileLevel.AVCLevel13 -> "13"
        CodecProfileLevel.AVCLevel2 -> "2"
        CodecProfileLevel.AVCLevel21 -> "21"
        CodecProfileLevel.AVCLevel22 -> "22"
        CodecProfileLevel.AVCLevel3 -> "3"
        CodecProfileLevel.AVCLevel31 -> "31"
        CodecProfileLevel.AVCLevel32 -> "32"
        CodecProfileLevel.AVCLevel4 -> "4"
        CodecProfileLevel.AVCLevel41 -> "41"
        CodecProfileLevel.AVCLevel42 -> "42"
        CodecProfileLevel.AVCLevel5 -> "5"
        CodecProfileLevel.AVCLevel51 -> "51"
        65536 -> "52" // CodecProfileLevel.AVCLevel52
        else -> "0"
    }
}
