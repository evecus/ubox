package com.me.ubox.data

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** 备份内容: SharedPreferences (按文件名) + 私有目录里的少量数据文件 (按相对路径). */
class BackupData(
    val prefs: Map<String, Map<String, Any>>,
    val files: Map<String, ByteArray>,
)

class BackupException(message: String) : Exception(message)

/**
 * 备份文件格式 (JSON, UTF-8):
 *   {"format":"ubox-backup","version":1,"createdAt":..,
 *    "prefs":{"ubox":{"<key>":{"t":"s|i|l|f|b|ss","v":..}}, ..},
 *    "files":{"<相对路径>":"<base64>"}}
 * 偏好值带类型标记: 还原时类型必须与写入时一致, 否则读取方会抛 ClassCastException.
 */
object BackupCodec {

    private const val FORMAT = "ubox-backup"
    private const val VERSION = 1

    fun encode(data: BackupData, createdAt: Long): String {
        val prefs = JSONObject()
        for ((name, values) in data.prefs) {
            val o = JSONObject()
            for ((key, value) in values) o.put(key, encodeValue(value) ?: continue)
            prefs.put(name, o)
        }
        val files = JSONObject()
        for ((path, bytes) in data.files) files.put(path, Base64.encodeToString(bytes, Base64.NO_WRAP))
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("createdAt", createdAt)
            .put("prefs", prefs)
            .put("files", files)
            .toString()
    }

    private fun encodeValue(value: Any): JSONObject? {
        val (type, v) = when (value) {
            is String -> "s" to value
            is Int -> "i" to value
            is Long -> "l" to value
            is Float -> "f" to value.toString()
            is Boolean -> "b" to value
            is Set<*> -> "ss" to JSONArray().also { a -> value.forEach { a.put(it) } }
            else -> return null
        }
        return JSONObject().put("t", type).put("v", v)
    }

    /** 完整解析并校验; 任何一处不对都整体失败, 保证还原不会只写一半. */
    fun decode(text: String): BackupData {
        try {
            val root = JSONObject(text.removePrefix("\uFEFF"))
            if (root.optString("format") != FORMAT) throw BackupException("不是 UBox 备份文件")
            if (root.getInt("version") > VERSION) throw BackupException("备份来自更新版本的 App, 请先升级")

            val prefs = LinkedHashMap<String, Map<String, Any>>()
            val prefsObj = root.getJSONObject("prefs")
            // 主偏好缺失说明文件不完整, 覆盖还原会清空全部数据.
            if (!prefsObj.has("ubox")) throw BackupException("备份文件内容不完整")
            for (name in prefsObj.keys()) {
                if (!isSafePrefsName(name)) throw BackupException("备份文件内容异常")
                val o = prefsObj.getJSONObject(name)
                val values = LinkedHashMap<String, Any>()
                for (key in o.keys()) values[key] = decodeValue(o.getJSONObject(key))
                prefs[name] = values
            }

            val files = LinkedHashMap<String, ByteArray>()
            val filesObj = root.getJSONObject("files")
            for (path in filesObj.keys()) {
                files[path] = Base64.decode(filesObj.getString(path), Base64.NO_WRAP)
            }
            return BackupData(prefs, files)
        } catch (e: BackupException) {
            throw e
        } catch (_: Exception) {
            throw BackupException("备份文件已损坏或格式不正确")
        }
    }

    private fun decodeValue(o: JSONObject): Any = when (o.getString("t")) {
        "s" -> o.getString("v")
        "i" -> o.getInt("v")
        "l" -> o.getLong("v")
        "f" -> o.getString("v").toFloat()
        "b" -> o.getBoolean("v")
        "ss" -> o.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
        else -> throw BackupException("备份文件内容异常")
    }

    /** 偏好文件名不得带路径成分. */
    fun isSafePrefsName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }
}
