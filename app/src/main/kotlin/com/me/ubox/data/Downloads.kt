package com.me.ubox.data

import com.me.ubox.data.Ctx.prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 点播下载任务模型 (一部剧 = 一个任务, 内含勾选的若干集).
 *
 * 持久化沿用 [Favorites] 的 SharedPreferences + JSON 方案:
 * 任务的元数据 (集列表/状态/进度) 存 sp, 视频文件落 [downloadRoot]/<taskId>/<epIndex>/.
 */
object DownloadState {
    const val WAITING = 0   // 等待下载
    const val DOWNLOADING = 1
    const val DONE = 2      // 已完成, 可离线播放
    const val FAILED = 3
    const val PAUSED = 4
}

data class DownloadEpisode(
    val index: Int,              // 在所选线路 eps 中的序号
    val name: String,            // 剧集名
    val url: String,             // 原始播放地址 (重新解析/补下用)
    var state: Int = DownloadState.WAITING,
    var progress: Int = 0,       // 0..100
    var bytes: Long = 0L,        // 已落盘字节
    var localPath: String = "",  // 本地 m3u8 / 视频文件路径
    var error: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("index", index)
        put("name", name)
        put("url", url)
        put("state", state)
        put("progress", progress)
        put("bytes", bytes)
        put("localPath", localPath)
        put("error", error)
    }

    companion object {
        fun from(o: JSONObject) = DownloadEpisode(
            index = o.optInt("index"),
            name = o.optString("name") ?: "",
            url = o.optString("url") ?: "",
            state = o.optInt("state", DownloadState.WAITING),
            progress = o.optInt("progress", 0),
            bytes = o.optLong("bytes", 0L),
            localPath = o.optString("localPath") ?: "",
            error = o.optString("error") ?: "",
        )
    }
}

data class DownloadTask(
    val id: String,                       // 唯一 id (siteKey + vodId 的稳定 hash)
    val siteKey: String,
    val siteName: String,
    val vodId: String,
    val name: String,
    val cover: String,
    val flag: String,                     // 下载时选的线路
    val episodes: MutableList<DownloadEpisode>,
    val createdAt: Long = System.currentTimeMillis(),
    var state: Int = DownloadState.WAITING,
) {
    /** 已完成集数 / 总集数. */
    fun doneCount(): Int = episodes.count { it.state == DownloadState.DONE }
    fun progress(): Int = if (episodes.isEmpty()) 0 else episodes.sumOf { it.progress } / episodes.size

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("siteKey", siteKey)
        put("siteName", siteName)
        put("vodId", vodId)
        put("name", name)
        put("cover", cover)
        put("flag", flag)
        put("createdAt", createdAt)
        put("state", state)
        put("episodes", JSONArray().also { arr ->
            episodes.forEach { arr.put(it.toJson()) }
        })
    }

    companion object {
        fun from(o: JSONObject): DownloadTask? {
            val id = o.optString("id") ?: "" ; if (id.isEmpty()) return null
            val arr = o.optJSONArray("episodes") ?: JSONArray()
            val eps = mutableListOf<DownloadEpisode>()
            for (i in 0 until arr.length()) {
                (arr.opt(i) as? JSONObject)?.let { eps.add(DownloadEpisode.from(it)) }
            }
            return DownloadTask(
                id = id,
                siteKey = o.optString("siteKey") ?: "",
                siteName = o.optString("siteName") ?: "",
                vodId = o.optString("vodId") ?: "",
                name = o.optString("name") ?: "",
                cover = o.optString("cover") ?: "",
                flag = o.optString("flag") ?: "",
                episodes = eps,
                createdAt = o.optLong("createdAt", 0L),
                state = o.optInt("state", DownloadState.WAITING),
            )
        }

        fun makeId(siteKey: String, vodId: String): String {
            val raw = "${siteKey}::${vodId}"
            var h = 1469598103934665603L
            for (c in raw) { h = h xor c.code.toLong(); h *= 1099511628211L }
            return java.lang.Long.toUnsignedString(h, 36)
        }
    }
}

/** 下载任务的持久化 + 文件目录管理. StateFlow 驱动下载页实时刷新. */
object DownloadStore {

    private const val PREF_KEY = "downloads_v1"

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private var loaded = false

    /** 视频文件根目录 (外部私有目录, 无需存储权限, 卸载随 App 删除). */
    val downloadRoot: File
        get() = File(Ctx.app.getExternalFilesDir("downloads") ?: Ctx.filesDir, "videos").also { it.mkdirs() }

    fun taskDir(taskId: String): File = File(downloadRoot, taskId).also { it.mkdirs() }
    fun episodeDir(taskId: String, epIndex: Int): File = File(taskDir(taskId), epIndex.toString()).also { it.mkdirs() }

    fun load() {
        if (loaded) return
        loaded = true
        val raw = prefs.getString(PREF_KEY, null)
        if (raw.isNullOrEmpty()) { _tasks.value = emptyList(); return }
        _tasks.value = try {
            val arr = JSONArray(raw)
            val out = mutableListOf<DownloadTask>()
            for (i in 0 until arr.length()) {
                (arr.opt(i) as? JSONObject)?.let { DownloadTask.from(it) }?.let { out.add(it) }
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    fun list(): List<DownloadTask> { load(); return _tasks.value }

    fun find(id: String): DownloadTask? = list().firstOrNull { it.id == id }

    fun exists(id: String): Boolean = list().any { it.id == id }

    /** 新增/替换任务 (整剧任务, 同一 id 覆盖). */
    fun upsert(task: DownloadTask) {
        load()
        val out = list().toMutableList()
        val idx = out.indexOfFirst { it.id == task.id }
        if (idx >= 0) out[idx] = task else out.add(0, task)
        saveAll(out)
    }

    /** 就地更新某任务 (修改其集状态/进度后调用). */
    fun update(task: DownloadTask) = upsert(task)

    fun remove(id: String) {
        load()
        saveAll(list().filterNot { it.id == id })
        File(downloadRoot, id).deleteRecursively()
    }

    /** 清空所有已完成任务的文件 (保留任务记录). */
    fun clearFiles() {
        list().forEach { t ->
            t.episodes.filter { it.state == DownloadState.DONE }.forEach { ep ->
                if (ep.localPath.isNotEmpty()) File(ep.localPath).parentFile?.deleteRecursively()
            }
        }
    }

    fun has(siteKey: String, vodId: String): Boolean =
        list().any { it.siteKey == siteKey && it.vodId == vodId }

    private fun saveAll(items: List<DownloadTask>) {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(PREF_KEY, arr.toString()).apply()
        _tasks.value = items
    }
}
