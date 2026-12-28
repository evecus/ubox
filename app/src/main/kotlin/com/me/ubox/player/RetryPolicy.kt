package com.me.ubox.player

/** 解码能力 / DRM 类错误: 同一地址重试多少次结果都一样. */
fun isRetryableError(code: Int): Boolean =
    code != PlayerEngines.ERROR_NO_DECODER && code !in 4000..4999 && code !in 6000..6999

/**
 * 点播同一线路的重试阶梯: 原地址重连 → 重新解析地址 (链接过期时有效) → 放弃该线路.
 * 换集 / 换线路 / 手动重试 / 稳定播放一段时间后 [reset].
 */
class VodRetryPolicy {

    enum class Action { RECONNECT, RESOLVE_AGAIN, GIVE_UP_LINE }

    private var attempts = 0

    fun onFailure(retryable: Boolean): Action {
        if (!retryable) return Action.GIVE_UP_LINE
        return when (++attempts) {
            1 -> Action.RECONNECT
            2 -> Action.RESOLVE_AGAIN
            else -> Action.GIVE_UP_LINE
        }
    }

    fun reset() {
        attempts = 0
    }
}

/**
 * 直播失败处理:
 *  - 出错: 先重连当前线路 (单线路 2 次, 多线路 1 次);
 *  - 超时: 多线路直接换下一条 (已经等过一轮了), 单线路同样重连 2 次;
 *  - 全部线路失败才换频道; 连续换过 [MAX_CHANNEL_SKIPS] 个都不通就停下 (多半是断网).
 */
class LiveRetryPolicy {

    enum class Action { RETRY_LINE, NEXT_LINE, NEXT_CHANNEL, STOP }

    private var lineRetries = 0
    private var failedLines = 0
    private var skippedChannels = 0

    fun onFailure(lineCount: Int, timedOut: Boolean): Action {
        val limit = when {
            lineCount <= 1 -> 2
            timedOut -> 0
            else -> 1
        }
        if (lineRetries < limit) {
            lineRetries++
            return Action.RETRY_LINE
        }
        lineRetries = 0
        if (++failedLines < lineCount) return Action.NEXT_LINE
        failedLines = 0
        if (skippedChannels < MAX_CHANNEL_SKIPS) {
            skippedChannels++
            return Action.NEXT_CHANNEL
        }
        skippedChannels = 0
        return Action.STOP
    }

    /** 用户主动操作, 或画面已稳定播放. */
    fun reset() {
        lineRetries = 0
        failedLines = 0
        skippedChannels = 0
    }

    companion object {
        const val MAX_CHANNEL_SKIPS = 3
    }
}
