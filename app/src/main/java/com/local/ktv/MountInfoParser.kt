package com.local.ktv

/**
 * 解析 /proc/self/mountinfo 中的可挂载路径，供本机主存储路径回退使用。
 * 不做文件系统类型白名单判断。
 */
internal object MountInfoParser {
    private val internalMnt = setOf("runtime", "user", "installer", "pass_through", "expand",
        "obb", "asec", "secure", "shell", "vendor", "product", "misc", "androidwritable")
    private fun decode(value: String): String =
        Regex("""\\([0-7]{3})""").replace(value) { it.groupValues[1].toInt(8).toChar().toString() }

    fun candidates(mountInfo: String): List<String> {
        val mounts = linkedMapOf<String, String>()
        mountInfo.lineSequence().forEach { line ->
            val fields = line.trim().split(Regex("\\s+"))
            val separator = fields.indexOf("-")
            if (fields.size < 10 || separator < 6 || fields.size <= separator + 2) return@forEach
            val path = decode(fields[4]).trimEnd('/')
            val fs = fields[separator + 1]
            val source = decode(fields[separator + 2])
            val parts = path.split('/').filter(String::isNotEmpty)
            if (parts.size < 2 || "Android" in parts) return@forEach
            when (parts[0]) {
                "storage" -> if (parts.size != 2 || parts[1] in setOf("emulated", "self")) return@forEach
                "mnt" -> if (parts[1] in internalMnt || !source.startsWith("/dev/") &&
                    !fs.startsWith("fuse") && fs !in setOf("sdcardfs", "esdfs")) return@forEach
                else -> return@forEach
            }
            // 同一挂载在不同可见路径下的别名优先使用 /storage。
            val identity = fields[2] + ":" + fields[3]
            val previous = mounts[identity]
            if (previous == null || path.startsWith("/storage/") && !previous.startsWith("/storage/")) {
                mounts[identity] = path
            }
        }
        return mounts.values.sortedWith(compareBy<String> { !it.startsWith("/storage/") }.thenBy { it })
    }
}
