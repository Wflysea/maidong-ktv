package com.local.ktv

import android.system.Os
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Local-disk file access for downloaded and imported songs. */
internal object SongStorage {
    data class Choice(val reserveBytes: Long = 1_073_741_824L)
    data class Info(val bytes: Long, val modified: Long, val directory: Boolean, val flags: Int = 0)
    @Volatile private var selected = Choice()
    @Volatile var automaticCleanup = true

    fun configure(reserveGb: Double, autoDelete: Boolean = true) {
        automaticCleanup = autoDelete
        val requested = if (reserveGb.isFinite()) reserveGb.coerceIn(0.0, 64.0) else 1.0
        val preferred = Choice((requested * 1_073_741_824.0).toLong())
        selected = preferred
        val available = runCatching { capacity(preferred).available.coerceAtLeast(0) }.getOrNull()
        if (available != null) selected = preferred.copy(reserveBytes = minOf(preferred.reserveBytes, available))
    }

    fun choice(): Choice = selected

    /** 下载开始前验证目录及实际写入权限。 */
    fun prepareDownloadChoice(preferred: Choice = choice()): Choice {
        directory(preferred, true)
        return preferred
    }

    fun directory(choice: Choice = choice(), create: Boolean = false): Directory {
        if (create) check(AppPaths.cloudSongsDir.exists() || AppPaths.cloudSongsDir.mkdirs()) { "无法创建本地歌曲缓存目录" }
        return Directory(file = AppPaths.cloudSongsDir)
    }

    data class Capacity(val available: Long, val total: Long)
    fun capacity(choice: Choice = choice()): Capacity {
        val root = AppPaths.cloudSongsDir
        val existing = generateSequence(root) { it.parentFile }.firstOrNull { it.exists() }
            ?: error("保存位置不可用")
        val stats = Os.statvfs(existing.absolutePath)
        val unit = stats.f_frsize
        check(unit > 0 && stats.f_blocks <= Long.MAX_VALUE / unit &&
            stats.f_bavail <= Long.MAX_VALUE / unit) { "保存位置容量无效" }
        return Capacity(stats.f_bavail * unit, stats.f_blocks * unit)
    }

    private fun descriptorCapacity(stats: android.system.StructStatVfs): Capacity {
        val unit = stats.f_frsize
        check(unit > 0 && stats.f_blocks > 0 && stats.f_blocks <= Long.MAX_VALUE / unit &&
            stats.f_bavail >= 0 && stats.f_bavail <= Long.MAX_VALUE / unit) { "保存位置容量信息无效" }
        return Capacity(stats.f_bavail * unit, stats.f_blocks * unit)
    }

    fun volumeKey(choice: Choice): String = "local"

    class Directory(val file: File? = null) {
        fun child(name: String): Media {
            check(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name) { "歌曲文件名无效" }
            return FileMedia(File(checkNotNull(file), name))
        }
        fun entries(): List<Media> {
            val root = checkNotNull(file)
            if (!root.exists()) return emptyList()
            return checkNotNull(root.listFiles()) { "无法读取歌曲文件夹" }.map(::FileMedia)
        }
    }

    sealed class Media {
        abstract val name: String
        abstract val path: String?
        abstract fun info(): Info?
        abstract fun input(): InputStream
        abstract fun writer(): Output
        abstract fun delete(): Boolean
        abstract fun renameTo(target: Media): Boolean
        fun readText(): String = input().bufferedReader(Charsets.UTF_8).use { it.readText() }
        fun writeText(value: String) = writer().use { output ->
            output.reset()
            output.write(value.toByteArray(Charsets.UTF_8))
            output.sync()
        }
        fun readAt(offset: Long, count: Int): ByteArray = input().use { stream ->
            var remaining = offset
            while (remaining > 0) {
                val skipped = stream.skip(remaining)
                if (skipped > 0) remaining -= skipped
                else { check(stream.read() >= 0) { "本地媒体长度不足" }; remaining-- }
            }
            val bytes = ByteArray(count)
            var at = 0
            while (at < count) {
                val n = stream.read(bytes, at, count - at)
                check(n > 0) { "本地媒体读取不完整" }
                at += n
            }
            bytes
        }
    }

    class FileMedia(val file: File) : Media() {
        override val name get() = file.name
        override val path get() = file.absolutePath
        override fun info(): Info? = if (file.exists()) Info(file.length(), file.lastModified(), file.isDirectory) else null
        override fun input(): InputStream = file.inputStream()
        override fun writer(): Output {
            check(file.parentFile?.let { it.exists() || it.mkdirs() } == true) { "无法创建歌曲目录" }
            val handle = RandomAccessFile(file, "rw")
            return Output(handle.channel, handle) {
                descriptorCapacity(Os.fstatvfs(handle.fd))
            }
        }
        override fun delete(): Boolean = !file.exists() || file.delete()
        override fun renameTo(target: Media): Boolean = target is FileMedia && file.renameTo(target.file)
    }

    class Output(private val channel: FileChannel, private val owner: Closeable,
                 private val capacityReader: () -> Capacity) : Closeable {
        fun capacity(): Capacity = capacityReader()
        fun available(): Long = capacity().available
        fun position(offset: Long) { channel.position(offset) }
        fun reset() { channel.truncate(0); channel.position(0) }
        fun size(): Long = channel.size()
        fun write(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset) {
            val buffer = ByteBuffer.wrap(bytes, offset, count)
            while (buffer.hasRemaining()) check(channel.write(buffer) > 0) { "歌曲文件写入中断" }
        }
        fun sync() { channel.force(true) }
        override fun close() { owner.close() }
    }

    fun valid(media: Media): Boolean = runCatching {
        media is FileMedia && SongFileValidator.inspect(media.file, SongFileValidator.requiresTransportStream(media.file)).valid
    }.getOrDefault(false)

    fun fromPath(path: String): Media = FileMedia(File(path))
}
