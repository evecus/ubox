package com.me.ubox.data

import java.io.File

/** 应用内文件列表的一项. */
class LocalFile(val file: File, val fromUsb: Boolean) {
    val label: String get() = if (fromUsb) "[U盘] ${file.name}" else file.name
}

/**
 * 在本机目录和 U 盘里查找文件 (用于没有系统文件选择器的场景).
 * U 盘挂载点因系统而异, 调用方给出候选目录, 这里负责筛选.
 */
object LocalFiles {

    private const val MAX_RESULTS = 200

    /** 每个根目录最多遍历的条目数, 避免大容量 U 盘扫很久. */
    private const val VISIT_BUDGET = 20_000

    /** 从候选目录里挑出真正的外置存储: 可读, 且不是内置存储本身. */
    fun usbRoots(candidates: List<File>, primary: File): List<File> {
        val primaryPath = canonical(primary)
        return candidates
            .filter { it.isDirectory && it.canRead() }
            .map { File(canonical(it)) }
            .filterNot {
                it.path == primaryPath || it.path.startsWith("$primaryPath/") ||
                    it.path.startsWith("/storage/emulated") || it.path.startsWith("/storage/self")
            }
            .distinctBy { it.path }
    }

    fun find(
        localRoots: List<File>,
        usbRoots: List<File>,
        accept: (File) -> Boolean,
    ): List<LocalFile> {
        // U 盘上多看一层: 通常是用户自己建的 "壁纸/分类" 目录.
        val usb = usbRoots.flatMap { scan(it, 3, accept) }.map { LocalFile(it, true) }
        val local = localRoots.flatMap { scan(it, 2, accept) }.map { LocalFile(it, false) }
        return (usb + local)
            .distinctBy { canonical(it.file) }
            .sortedByDescending { it.file.lastModified() }
            .take(MAX_RESULTS)
    }

    private fun scan(root: File, depth: Int, accept: (File) -> Boolean): List<File> =
        root.walkTopDown()
            .onEnter { it == root || (!it.name.startsWith(".") && it.name != "Android") }
            .maxDepth(depth)
            .take(VISIT_BUDGET)
            // "._xxx" 是 macOS 拷到 U 盘时生成的附属文件, 不是图片.
            .filter { it.isFile && !it.name.startsWith(".") && accept(it) }
            .toList()

    private fun canonical(f: File): String = try {
        f.canonicalPath
    } catch (_: Exception) {
        f.absolutePath
    }
}
