package com.github.catvod.server

import java.io.File
import java.net.InetAddress

/**
 * 本地服务 `/file/` 路由的访问限制: 本服务监听所有网卡, 该路由能读手机存储,
 * 只允许本机访问, 且不能越出存储根目录.
 */
internal object FileAccess {

    /** [ip] 是否本机回环地址 (空值按非本机处理). */
    fun isLocalClient(ip: String?): Boolean =
        !ip.isNullOrEmpty() && runCatching { InetAddress.getByName(ip).isLoopbackAddress }.getOrDefault(false)

    /** 把请求路径解析到 [root] 之内; `..` 或软链指向外部时返回 null. */
    fun resolve(root: String, path: String): File? = runCatching {
        val base = File(root).canonicalFile
        val file = File(base, path).canonicalFile
        file.takeIf { it == base || it.path.startsWith(base.path + File.separator) }
    }.getOrNull()
}
