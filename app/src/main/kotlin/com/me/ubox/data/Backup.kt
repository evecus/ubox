package com.me.ubox.data

import android.content.Context
import android.content.SharedPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * 数据备份 / 还原.
 *
 * 备份: 全部 SharedPreferences (设置项 / 配置与直播地址 / 观看历史 / 播放进度 / 收藏 / 站源脚本存储等),
 *       配置本地缓存, 背景壁纸.
 * 还原: 覆盖式 —— 上述内容以备份文件为准, 备份里没有的会被清掉.
 * 只属于本机的内容不导出也不覆盖, 见 [isDeviceLocal].
 */
object Backup {

    private const val MAX_BYTES = 64 * 1024 * 1024

    private val DATA_FILES = listOf(
        "config_cache/${ConfigCache.KIND_TVBOX}.json",
        "config_cache/${ConfigCache.KIND_LIVE}.json",
        "config_cache/${ConfigCache.KIND_API}.json",
        Wallpaper.RELATIVE_PATH,
    )

    fun fileName(): String {
        val fmt = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
        return "ubox-backup-${fmt.format(java.util.Date())}.json"
    }

    /** 下载记录指向本机视频文件; 投屏 UUID 是本机身份; 豆瓣热播是按天的缓存. */
    private fun isDeviceLocal(prefsName: String, key: String): Boolean =
        prefsName == "ubox" &&
            (key == "cast_uuid" || key == "downloads_v1" || key.startsWith("home_hot"))

    /** 本机现有的偏好文件名. 爬虫 jar 可能自建偏好, 所以扫目录而不是写死. */
    private fun prefsNames(context: Context): Set<String> {
        val dir = File(context.applicationInfo.dataDir, "shared_prefs")
        val onDisk = dir.list().orEmpty()
            .filter { it.endsWith(".xml") }
            .map { it.removeSuffix(".xml") }
            .filterNot { it.startsWith("WebView") }
        // 主偏好与脚本存储显式列出: 刚写入还没落盘时目录里可能没有.
        return (listOf("ubox", "jsRuntime") + onDisk).toSet()
    }

    private fun prefs(context: Context, name: String): SharedPreferences =
        context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun export(context: Context): ByteArray {
        val all = LinkedHashMap<String, Map<String, Any>>()
        for (name in prefsNames(context)) {
            val values = LinkedHashMap<String, Any>()
            for ((key, value) in prefs(context, name).all) {
                if (value != null && !isDeviceLocal(name, key)) values[key] = value
            }
            all[name] = values
        }
        val files = LinkedHashMap<String, ByteArray>()
        for (path in DATA_FILES) {
            val f = File(context.filesDir, path)
            if (f.isFile) files[path] = f.readBytes()
        }
        return BackupCodec.encode(BackupData(all, files), System.currentTimeMillis())
            .toByteArray(Charsets.UTF_8)
    }

    /** 读取并校验备份文件, 不改动任何数据. */
    fun read(input: InputStream): BackupData {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BYTES) throw BackupException("文件过大, 不是 UBox 备份文件")
        }
        return BackupCodec.decode(out.toString("UTF-8"))
    }

    /** 覆盖写入. 调用后必须立即重启应用: 内存里的各项状态仍是旧值. */
    fun restore(context: Context, data: BackupData) {
        // 换了点播配置: 旧配置的 jar / js 缓存一并清掉. 必须在写偏好之前, 清理动作会重置首页源.
        val oldUrl = prefs(context, "ubox").getString("configUrl", "")
        val newUrl = data.prefs["ubox"]?.get("configUrl") ?: ""
        if (oldUrl != newUrl) ConfigCleaner.cleanOldConfigFiles(null)

        // 只处理白名单路径, 备份里的其它路径忽略.
        for (path in DATA_FILES) {
            val f = File(context.filesDir, path)
            val bytes = data.files[path]
            if (bytes == null) {
                if (f.exists() && !f.delete()) throw BackupException("无法删除旧数据文件")
            } else {
                f.parentFile?.mkdirs()
                f.writeBytes(bytes)
            }
        }

        for (name in prefsNames(context) + data.prefs.keys) {
            val target = prefs(context, name)
            val editor = target.edit()
            for (key in target.all.keys) {
                if (!isDeviceLocal(name, key)) editor.remove(key)
            }
            for ((key, value) in data.prefs[name].orEmpty()) {
                if (isDeviceLocal(name, key)) continue
                @Suppress("UNCHECKED_CAST")
                when (value) {
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Set<*> -> editor.putStringSet(key, value as Set<String>)
                }
            }
            // commit: 紧接着就要结束进程, 必须同步落盘.
            if (!editor.commit()) throw BackupException("写入数据失败, 请检查存储空间")
        }
    }
}
