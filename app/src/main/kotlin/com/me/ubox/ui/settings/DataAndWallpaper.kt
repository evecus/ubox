package com.me.ubox.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.me.ubox.AppRestart
import com.me.ubox.TvMode
import com.me.ubox.data.Backup
import com.me.ubox.data.BackupData
import com.me.ubox.data.BackupException
import com.me.ubox.data.DownloadStore
import com.me.ubox.data.LocalFile
import com.me.ubox.data.LocalFiles
import com.me.ubox.data.Wallpaper
import com.me.ubox.ui.AppSnackbar
import com.me.ubox.ui.components.TvDialogButton
import com.me.ubox.ui.dialogs.SinglePickSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/*
 * 设置页的"背景壁纸"与"备份与还原".
 *
 * TV 模式固定用应用内列表 (系统选择器在电视上常常缺失或无法用遥控器操作);
 * 手机 / 平板优先用系统选择器, 没有时同样退回应用内列表.
 * 应用内流程: 备份写到 Download/UBox/backup, 还原和壁纸从本机目录与 U 盘里挑.
 */

/** 需要自己读写文件的操作. */
internal enum class LocalAction { Export, Restore, Image }

internal class DataUiState(private val context: Context, private val scope: CoroutineScope) {

    var showWallpaperMenu by mutableStateOf(false)
    var imageChoices by mutableStateOf<List<LocalFile>>(emptyList())
    var backupChoices by mutableStateOf<List<LocalFile>>(emptyList())

    /** 非空 = 显示授权指引, 授权后继续执行该操作. */
    var needAccess by mutableStateOf<LocalAction?>(null)
    var grantFailed by mutableStateOf(false)
    var pendingRestore by mutableStateOf<BackupData?>(null)

    /** 非空 = 正在处理, 弹出不可关闭的进度框 (防止重复操作). */
    var working by mutableStateOf<String?>(null)

    lateinit var launchCreate: (String) -> Unit
    lateinit var launchOpenBackup: () -> Unit
    lateinit var launchOpenImage: () -> Unit
    lateinit var requestStorage: () -> Unit

    // ---------------------------------------------------------------- 壁纸

    fun onWallpaperClick() {
        if (Wallpaper.image.value == null) pickImage() else showWallpaperMenu = true
    }

    fun pickImage() {
        if (useSystemPicker(Intent.ACTION_OPEN_DOCUMENT, "image/*") && tryLaunch(launchOpenImage)) return
        runLocal(LocalAction.Image)
    }

    fun applyWallpaper(uri: Uri) {
        working = "正在设置背景..."
        scope.launch {
            val ok = withContext(Dispatchers.IO) { Wallpaper.set(context, uri) }
            working = null
            AppSnackbar.show(if (ok) "背景已更换" else "无法读取这张图片")
        }
    }

    // ---------------------------------------------------------------- 备份

    fun backup() {
        val name = Backup.fileName()
        if (useSystemPicker(Intent.ACTION_CREATE_DOCUMENT, "application/json") &&
            tryLaunch { launchCreate(name) }
        ) {
            return
        }
        runLocal(LocalAction.Export)
    }

    private fun exportLocal() {
        val name = Backup.fileName()
        // 没授权时只能放私有目录, 它会随卸载删除.
        val public = DownloadStore.publicWritable()
        val dir = File(if (public) DownloadStore.publicRoot else DownloadStore.privateRoot, "backup")
        write("备份已保存到 ${File(dir, name).absolutePath}" + if (public) "" else " (卸载应用会一并删除)") {
            dir.mkdirs()
            File(dir, name).writeBytes(it)
        }
    }

    fun backupTo(uri: Uri) = write("备份完成") { bytes ->
        // "wt" 覆盖同名旧文件时会截断; 个别文件提供方不支持, 退回 "w".
        val out = try {
            context.contentResolver.openOutputStream(uri, "wt")
        } catch (_: Exception) {
            context.contentResolver.openOutputStream(uri)
        } ?: throw BackupException("无法写入所选位置")
        out.use { it.write(bytes) }
    }

    private fun write(done: String, sink: (ByteArray) -> Unit) {
        working = "正在备份..."
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    sink(Backup.export(context))
                    null
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
            }
            working = null
            AppSnackbar.show(if (error == null) done else "备份失败: $error")
        }
    }

    // ---------------------------------------------------------------- 还原

    fun restore() {
        if (useSystemPicker(Intent.ACTION_OPEN_DOCUMENT, "*/*") && tryLaunch(launchOpenBackup)) return
        runLocal(LocalAction.Restore)
    }

    /** 先读取校验, 通过后再让用户确认覆盖. */
    fun loadBackup(uri: Uri) {
        working = "正在读取备份..."
        scope.launch {
            try {
                pendingRestore = withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw BackupException("无法打开所选文件")
                    input.use { Backup.read(it) }
                }
            } catch (e: Exception) {
                AppSnackbar.show("还原失败: ${e.message}")
            }
            working = null
        }
    }

    fun confirmRestore() {
        val data = pendingRestore ?: return
        pendingRestore = null
        working = "正在还原, 即将重启应用..."
        scope.launch {
            try {
                withContext(Dispatchers.IO) { Backup.restore(context, data) }
            } catch (e: Exception) {
                working = null
                AppSnackbar.show("还原失败: ${e.message}")
                return@launch
            }
            AppSnackbar.show("数据已还原, 即将自动重启应用")
            // 进度框保持显示直到进程结束, 避免旧的内存状态被再次写回.
            AppRestart.restart(context, delayMs = 1200)
        }
    }

    // ---------------------------------------------------------------- 应用内文件列表

    private fun runLocal(action: LocalAction) {
        if (hasFileAccess()) {
            proceed(action)
        } else {
            grantFailed = false
            needAccess = action
        }
    }

    /** 授权指引里选择"不授权继续", 或授权完成后执行. */
    fun proceed(action: LocalAction) {
        needAccess = null
        if (action == LocalAction.Export) {
            exportLocal()
            return
        }
        working = "正在查找文件..."
        scope.launch {
            val files = withContext(Dispatchers.IO) { findFiles(action) }
            working = null
            when {
                files.isEmpty() -> AppSnackbar.show(
                    if (action == LocalAction.Image) {
                        "没找到图片. 请放到 U 盘, 或本机的 Download / Pictures 目录"
                    } else {
                        "没找到 ubox-backup 开头的备份文件. 请放到 U 盘或 Download/UBox/backup"
                    },
                )
                action == LocalAction.Image -> imageChoices = files
                else -> backupChoices = files
            }
        }
    }

    /** 从系统设置页返回时调用. */
    fun onResume() {
        val action = needAccess ?: return
        if (hasFileAccess()) proceed(action)
    }

    private fun findFiles(action: LocalAction): List<LocalFile> {
        val local = listOf(
            File(DownloadStore.publicRoot, "backup"),
            File(DownloadStore.privateRoot, "backup"),
            publicDir(Environment.DIRECTORY_DOWNLOADS),
            publicDir(Environment.DIRECTORY_PICTURES),
            publicDir(Environment.DIRECTORY_DCIM),
        )
        val usb = LocalFiles.usbRoots(storageCandidates(), Environment.getExternalStorageDirectory())
        val images = setOf("jpg", "jpeg", "png", "webp", "bmp")
        return LocalFiles.find(local, usb) {
            if (action == LocalAction.Image) {
                it.extension.lowercase() in images
            } else {
                it.extension.lowercase() == "json" && it.name.startsWith("ubox-backup")
            }
        }
    }

    /** 可能是 U 盘挂载点的目录. 各家盒子路径不同, 几种来源都收集. */
    private fun storageCandidates(): List<File> {
        val out = mutableListOf<File>()
        context.getExternalFilesDirs(null).filterNotNull().forEach {
            out.add(File(it.absolutePath.substringBefore("/Android/")))
        }
        if (Build.VERSION.SDK_INT >= 30) {
            context.getSystemService(StorageManager::class.java)?.storageVolumes
                ?.filter { it.isRemovable }
                ?.mapNotNull { it.directory }
                ?.let { out.addAll(it) }
        }
        for (parent in listOf("/storage", "/mnt/media_rw")) {
            File(parent).listFiles()?.let { out.addAll(it) }
        }
        out.add(File("/mnt/usb_storage"))
        out.add(File("/mnt/usb"))
        return out
    }

    @Suppress("DEPRECATION")
    private fun publicDir(type: String): File = Environment.getExternalStoragePublicDirectory(type)

    // ---------------------------------------------------------------- 系统能力

    private fun useSystemPicker(action: String, type: String): Boolean {
        if (TvMode.isRemote.value) return false
        val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType(type)
        val target = intent.resolveActivity(context.packageManager) ?: return false
        // Android TV 的占位实现: 能解析到, 但只会提示"没有可执行此操作的应用".
        return !target.packageName.contains("stubs")
    }

    private fun tryLaunch(launch: () -> Unit): Boolean = try {
        launch()
        true
    } catch (_: Exception) {
        false
    }

    private fun hasFileAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    fun openGrant() {
        if (Build.VERSION.SDK_INT < 30) {
            requestStorage()
            return
        }
        val uri = Uri.parse("package:${context.packageName}")
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
        )
        for (intent in tries) {
            if (tryLaunch { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) return
        }
        grantFailed = true
    }
}

@Composable
internal fun rememberDataUiState(): DataUiState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember { DataUiState(context, scope) }

    val create = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri -> if (uri != null) state.backupTo(uri) }
    val openBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) state.loadBackup(uri) }
    val openImage = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) state.applyWallpaper(uri) }
    val storage = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) state.onResume() else state.grantFailed = true
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { state.onResume() }

    state.launchCreate = { create.launch(it) }
    // 很多文件管理器给 .json 标的类型不是 application/json, 这里不按类型过滤.
    state.launchOpenBackup = { openBackup.launch(arrayOf("*/*")) }
    state.launchOpenImage = { openImage.launch(arrayOf("image/*")) }
    state.requestStorage = { storage.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) }
    return state
}

@Composable
internal fun DataUiDialogs(state: DataUiState) {
    if (state.showWallpaperMenu) {
        SinglePickSheet(
            title = "背景壁纸",
            items = listOf("pick", "reset"),
            labelOf = { if (it == "pick") "更换图片" else "恢复默认背景" },
            current = null,
            onPick = {
                state.showWallpaperMenu = false
                if (it == "pick") {
                    state.pickImage()
                } else {
                    Wallpaper.clear()
                    AppSnackbar.show("已恢复默认背景")
                }
            },
            onDismiss = { state.showWallpaperMenu = false },
        )
    }
    if (state.imageChoices.isNotEmpty()) {
        ImagePickerDialog(
            images = state.imageChoices,
            onPick = {
                state.imageChoices = emptyList()
                state.applyWallpaper(Uri.fromFile(it.file))
            },
            onDismiss = { state.imageChoices = emptyList() },
        )
    }
    if (state.backupChoices.isNotEmpty()) {
        SinglePickSheet(
            title = "请选择备份文件",
            items = state.backupChoices,
            labelOf = { it.label },
            subtitleOf = { it.file.parent.orEmpty() },
            current = null,
            onPick = {
                state.backupChoices = emptyList()
                state.loadBackup(Uri.fromFile(it.file))
            },
            onDismiss = { state.backupChoices = emptyList() },
        )
    }
    state.needAccess?.let { action ->
        FileAccessDialog(
            openFailed = state.grantFailed,
            skipLabel = when (action) {
                LocalAction.Export -> "仅存到应用目录"
                LocalAction.Restore -> "仅查应用目录"
                LocalAction.Image -> null
            },
            onGrant = { state.openGrant() },
            onSkip = { state.proceed(action) },
            onDismiss = { state.needAccess = null },
        )
    }
    if (state.pendingRestore != null) {
        AlertDialog(
            onDismissRequest = { state.pendingRestore = null },
            title = { Text("还原数据") },
            text = {
                Text(
                    "当前的设置、配置、观看历史、收藏和背景壁纸将被备份内容覆盖, 无法撤销. " +
                        "完成后应用自动重启.\n\n备份里的配置地址会被应用加载, 请只还原来源可信的文件.",
                )
            },
            confirmButton = { TvDialogButton("覆盖还原") { state.confirmRestore() } },
            dismissButton = { TvDialogButton("取消") { state.pendingRestore = null } },
        )
    }
    state.working?.let { message ->
        AlertDialog(
            onDismissRequest = {},
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(message)
                }
            },
            confirmButton = {},
        )
    }
}
