package com.local.ktv

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 新实现：有界分段、长度验证、取消及断点续传；不使用 OkDownload 或 TS 解密。 */
object SongOkDownloadManager {
    const val MIN_VALID_FILE_SIZE = 64L
    private const val CHUNK = 2 * 1024 * 1024
    interface DownloadCallback {
        fun onDownloadStart(song: Song)
        fun onDownloadProgress(song: Song, progress: Int)
        fun onDownloadReadyToPlay(song: Song)
        fun onDownloadComplete(song: Song, localPath: String)
        fun onDownloadFailed(song: Song, error: String)
    }
    private class Job(val filename: String, var destination: SongStorage.Choice = SongStorage.choice(),
                      val source: OpenListConfig? = null, val cloud: OpenListConfig? = null,
                      val copyExisting: Boolean = false) {
        @Volatile var activeDownload: Pair<Long, String>? = null
        var staging: File? = null
        val cancelled = AtomicBoolean(false)
        val readersStopped = AtomicBoolean(false)
        val connections = java.util.concurrent.CopyOnWriteArraySet<HttpURLConnection>()
        val inFlight = hashMapOf<Long, Long>()
        var headerNanos = 0L
        var readNanos = 0L
        var writeNanos = 0L
        var callbackNanos = 0L
        var requests = 0
        var lastProgressTime = 0L
        var lastProgressValue = -1
        val createdAt = System.nanoTime()
        val callbacks = CopyOnWriteArrayList<DownloadCallback>()
        @Volatile var connection: HttpURLConnection? = null
        @Volatile var transferred = 0L
        val rate = TransferRate()
        @Volatile var fetchingRanges = false
        @Volatile var total = 0L
        @Volatile var received = 0L
        @Volatile var progress = 0
    }
    fun transferStatus(song: Song): Pair<Int, Long>? {
        val job = jobs[key(song)]?.takeUnless { it.cancelled.get() } ?: return null
        return synchronized(job) {
        val speed = job.rate.bytesPerSecond()
        val percent = if (job.total > 0) ((job.received + job.inFlight.values.sum()) * 100 / job.total).toInt().coerceIn(0, 99) else job.progress
        percent to speed
        }
    }

    private data class Block(val bytes: ByteArray, val end: Long, val total: Long)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val spaceBudget = DownloadSpaceBudget()
    private val io = Executors.newFixedThreadPool(3)
    private val rangeIo = Executors.newFixedThreadPool(RangeBudget.TOTAL)
    @Volatile private var playingId: String? = null

    fun prioritize(song: Song?) {
        playingId = song?.let { key(it) }
    }

    private fun rangeLimit(id: String): Int {
        val active = jobs.entries.filter { it.value.fetchingRanges && !it.value.cancelled.get() }
            .sortedBy { it.value.createdAt }.map { it.key }
        return RangeBudget.limit(id, active, playingId)
    }
    @Volatile private var resetting = false
    @Volatile internal var reclaimCache: ((SongStorage.Choice, Long) -> Unit)? = null
    private val orderLock = Any()
    @Volatile internal var orderSnapshot: (() -> List<String>)? = null

    /** Cancel and drain writers before clearing local files; never delete USB files here. */
    fun resetLocalCache(clear: () -> Unit) {
        val active = synchronized(this) {
            check(!resetting) { "曲库正在重置" }
            resetting = true
            jobs.toMap().also { snapshot ->
                snapshot.values.forEach { job ->
                    job.cancelled.set(true)
                    job.connection?.disconnect()
                    job.connections.forEach { it.disconnect() }
                }
            }
        }
        try {
            active.forEach { (id, _) -> synchronized(locks.getOrPut(id) { Any() }) { } }
            clear()
        } finally { synchronized(this) { resetting = false } }
    }
    private fun key(song: Song) = KtvStore.stableId(song)
    @JvmStatic fun getLocalFile(song: Song): File {
        if (song.isOpenList()) {
            val original = song.openListPath.orEmpty().substringAfterLast('/')
            val safe = original.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            return File(AppPaths.cloudSongsDir, song.id.orEmpty().substringAfter(':').take(12) + "_" + safe)
        }
        if (song.sourceSongNumber.isNullOrBlank() && !song.filename.isNullOrBlank()) {
            val safe = song.filename.orEmpty().replace(Regex("[\\\\/:*?\"<>|]"), "_")
            return File(AppPaths.cloudSongsDir, key(song).hashCode().toUInt().toString(16) + "_" + safe)
        }
        val name = song.filename?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+\\.(mkv|mp4|mpg|avi)", RegexOption.IGNORE_CASE)) }
            ?: "${song.sourceSongNumber ?: key(song).replace(Regex("[^A-Za-z0-9_-]"), "_")}.mkv"
        return File(AppPaths.cloudSongsDir, name)
    }
    private fun cacheDirectories(requireUsb: Boolean = false): List<SongStorage.Directory> {
        val choices = listOf(SongStorage.Choice(), SongStorage.choice().copy(usb = true))
        return choices.mapNotNull { choice ->
            if (requireUsb && choice.usb && choice.tree.isNotBlank()) SongStorage.directory(choice)
            else runCatching { SongStorage.directory(choice) }.getOrNull()
        }
    }
    @JvmStatic fun isDownloaded(song: Song): Boolean {
        if (song.hasLocalFile()) return true
        val name = getLocalFile(song).name
        for (directory in cacheDirectories()) {
            val target = directory.child(name)
            val valid = runCatching {
                val info = JSONObject(directory.child(name + ".complete.json").readText())
                info.optJSONObject("song")?.optString("id") == song.id &&
                    target.info()?.bytes == info.getLong("bytes") && SongStorage.valid(target)
            }.getOrDefault(false)
            if (valid) { song.path = target.path; return true }
        }
        return false
    }
    @JvmStatic fun isDownloadingFilename(filename: String): Boolean =
        jobs.values.any { it.filename == filename && !it.cancelled.get() }
    @JvmStatic fun isDownloading(song: Song): Boolean = jobs[key(song)]?.cancelled?.get() == false
    @JvmStatic fun getDownloadProgress(song: Song): Int = jobs[key(song)]?.progress ?: if(isDownloaded(song)) 100 else 0
    @JvmStatic fun cancelDownload(song: Song) {
        jobs[key(song)]?.let { job ->
            job.cancelled.set(true); job.connection?.disconnect()
            job.connections.forEach { it.disconnect() }
        }
    }
    @JvmStatic fun deleteCache(song: Song): Boolean {
        val destination = jobs[key(song)]?.destination
        cancelDownload(song)
        return runCatching { synchronized(locks.getOrPut(key(song)) { Any() }) {
            val directories = cacheDirectories(requireUsb = true).toMutableList()
            destination?.let { choice ->
                runCatching { SongStorage.directory(choice) }.getOrNull()?.let(directories::add)
            }
            val name = getLocalFile(song).name
            val deleted = directories.distinctBy { it.file?.absolutePath ?: it.document.toString() }
                .flatMap { directory ->
                    listOf("", ".download", ".resume.json", ".complete.json").map { suffix ->
                        runCatching { directory.child(name + suffix).delete() }.getOrDefault(false)
                    }
                }.all { it }
            if (deleted) song.path = null
            deleted
        } }.getOrDefault(false)
    }
    @JvmStatic @Synchronized fun download(song: Song, callback: DownloadCallback?,
        source: OpenListConfig? = null, cloud: OpenListConfig? = null, copyExisting: Boolean = false) {
        if (resetting) {
            callback?.onDownloadFailed(song, "曲库正在重置，请稍后重试")
            return
        }
        if (!copyExisting && cloud == null && isDownloaded(song)) {
            callback?.onDownloadComplete(song, checkNotNull(song.path)); return
        }
        val id=key(song)
        val job=Job(getLocalFile(song).name, source = source, cloud = cloud, copyExisting = copyExisting)
        callback?.let(job.callbacks::add)
        var existing: Job? = null
        jobs.compute(id) { _, old ->
            if(old != null && !old.cancelled.get()) { existing=old; old } else job
        }
        if(existing != null) { callback?.let(existing!!.callbacks::add); callback?.onDownloadStart(song); return }
        io.execute {
            synchronized(locks.getOrPut(id) { Any() }) {
                try {
                    if(job.cancelled.get()) return@synchronized
                    job.callbacks.forEach { it.onDownloadStart(song) }
                    job.destination = if (cloud == null) SongStorage.prepareDownloadChoice(job.destination) else SongStorage.Choice()
                    if (cloud != null) {
                        job.staging = File(KtvApplication.getInstance().cacheDir, "openlist-transfer-" + id.hashCode()).apply {
                            check(exists() || mkdirs()) { "无法创建上传暂存目录" }
                        }
                    }
                    try {
                        if (cloud != null && song.openListServer == cloud.server &&
                            song.openListPath?.let { OpenListPaths.parent(it, cloud.root) == cloud.root } == true) {
                            job.callbacks.forEach { it.onDownloadComplete(song, song.path.orEmpty()) }
                        } else if (song.hasLocalFile() && copyExisting) {
                            copyMedia(song, job, SongStorage.fromPath(checkNotNull(song.path)))
                        } else if (song.isOpenList()) fetchOpenList(song, job)
                        else throw IOException("该歌曲既非本地文件也非网盘歌曲，无法下载")
                    } catch (error: Exception) {
                        if (!job.destination.usb || job.cancelled.get() || !isUsbStorageFailure(error)) throw error
                        spaceBudget.release(id)
                        job.destination = job.destination.copy(usb = false, tree = "")
                        job.progress = 0
                        android.util.Log.w("SongOkDownload", "U盘不可用或空间不足，回退本地，歌曲=${song.filename}")
                        if (song.hasLocalFile() && copyExisting) {
                            copyMedia(song, job, SongStorage.fromPath(checkNotNull(song.path)))
                        } else if (song.isOpenList()) fetchOpenList(song, job)
                        else throw IOException("该歌曲既非本地文件也非网盘歌曲，无法下载")
                    }
                } catch(error: Exception) {
                    jobs.remove(id, job)
                    if(!job.cancelled.get()) job.callbacks.forEach {
                        it.onDownloadFailed(song, error.message?.take(180) ?: "下载失败")
                    }
                } finally {
                    job.readersStopped.set(true)
                    job.connections.forEach { it.disconnect() }
                    job.connection?.disconnect()
                    val elapsed = (System.nanoTime() - job.createdAt) / 1_000_000
                    android.util.Log.i("SongOkDownload", "传输统计 song=$id elapsedMs=$elapsed bytes=${job.transferred} requests=${job.requests} headerMs=${job.headerNanos / 1_000_000} readMs=${job.readNanos / 1_000_000} writeMs=${job.writeNanos / 1_000_000} callbackMs=${job.callbackNanos / 1_000_000}")
                    spaceBudget.release(id)
                    job.staging?.deleteRecursively()
                    jobs.remove(id,job)
                }
            }
        }
    }

    private fun isUsbStorageFailure(error: Exception): Boolean {
        if (error is DownloadSpaceBudget.InsufficientSpace) return true
        val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        return causes.any { cause ->
            cause is android.system.ErrnoException && cause.errno in setOf(
                android.system.OsConstants.ENOSPC, android.system.OsConstants.EROFS,
                android.system.OsConstants.ENODEV, android.system.OsConstants.EIO,
                android.system.OsConstants.EACCES, android.system.OsConstants.ENOENT)
        } || error.message.orEmpty().let { message ->
            message.contains("U盘") || message.contains("歌曲目录") ||
                message.contains("No space left", true) || message.contains("Read-only file system", true)
        }
    }

    private fun destination(job: Job): SongStorage.Directory =
        job.staging?.let { SongStorage.Directory(file = it) }
            ?: checkNotNull(SongStorage.directory(job.destination, true)) { "保存位置不可用" }

    private fun progress(song: Song, job: Job, value: Int) {
        job.progress = value.coerceIn(0, 99)
        val now = System.nanoTime()
        if (job.progress == job.lastProgressValue || now - job.lastProgressTime < 250_000_000L) return
        job.lastProgressTime = now
        job.lastProgressValue = job.progress
        val begin = System.nanoTime()
        job.callbacks.forEach { it.onDownloadProgress(song, job.progress) }
        job.callbackNanos += System.nanoTime() - begin
    }

    private fun upload(song: Song, job: Job, media: SongStorage.Media) {
        val config = checkNotNull(job.cloud)
        val extension = media.name.substringAfterLast('.', "mkv")
        val clean = "${song.singer.orEmpty()}-${song.title.orEmpty()}"
            .replace(Regex("[\\\\/:*?\"<>|]"), "_").take(180).ifBlank { "歌曲" }
        val name = if (!song.sourceSongNumber.isNullOrBlank()) job.filename else "$clean.$extension"
        val path = OpenListPaths.child(config.root, name)
        val size = media.info()?.bytes ?: error("无法读取歌曲长度")
        media.input().use { input ->
            OpenListClient(config).upload(path, size, input, { job.cancelled.get() },
                { progress(song, job, 50 + it / 2) }, { job.connection = it })
        }
        song.openListServer = config.server
        song.openListPath = path
        song.downloadUrl = null; song.videoUrl = null
        job.callbacks.forEach { it.onDownloadComplete(song, song.path.orEmpty()) }
    }

    private fun copyMedia(song: Song, job: Job, source: SongStorage.Media) {
        if (job.cloud != null) { upload(song, job, source); return }
        val size = source.info()?.bytes ?: error("无法读取歌曲长度")
        source.input().use { saveStream(song, job, size, it) }
    }

    private fun fetchOpenList(song: Song, job: Job) {
        val config = checkNotNull(job.source) { "请先连接网盘" }
        check(config.server == song.openListServer) { "请连接歌曲所属的网盘" }
        val path = checkNotNull(song.openListPath)
        check(OpenListPaths.within(path, config.root)) { "歌曲超出网盘目录范围" }
        val url = OpenListClient(config).resolve(path)
        val connection = URL(url).openConnection() as HttpURLConnection
        job.connection = connection
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.setRequestProperty("Accept-Encoding", "identity")
            check(connection.responseCode == 200) { "网盘媒体下载失败" }
            val size = connection.getHeaderField("Content-Length")?.toLongOrNull()
                ?: error("网盘未返回歌曲长度，请启用代理下载")
            connection.inputStream.use { saveStream(song, job, size, it) }
        } finally { connection.disconnect(); if (job.connection === connection) job.connection = null }
    }

    private fun saveStream(song: Song, job: Job, size: Long, input: java.io.InputStream) {
        check(size >= MIN_VALID_FILE_SIZE) { "歌曲文件过小" }
        val directory = destination(job)
        val target = directory.child(job.filename)
        if (target.path == song.path && SongStorage.valid(target)) {
            job.callbacks.forEach { it.onDownloadComplete(song, checkNotNull(song.path)) }
            return
        }
        val partial = directory.child(job.filename + ".download")
        var received = 0L
        var nextSpaceCheck = 0L
        partial.writer().use { output ->
            output.reset()
            val buffer = ByteArray(64 * 1024)
            while (received < size) {
                check(!job.cancelled.get()) { "保存已暂停" }
                if (received >= nextSpaceCheck) {
                    spaceBudget.reserve(key(song), SongStorage.volumeKey(job.destination),
                        size - received, output.available(), job.destination.reserveBytes)
                    nextSpaceCheck = received + CHUNK
                }
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - received).toInt())
                check(count > 0) { "歌曲下载不完整" }
                val writeStarted = System.nanoTime()
                output.write(buffer, 0, count)
                job.writeNanos += System.nanoTime() - writeStarted
                synchronized(job) {
                    job.rate.record(count)
                    job.transferred += count
                }
                job.received = received + count
                job.total = size
                received += count
                progress(song, job, ((received * (if (job.cloud == null) 99 else 49)) / size).toInt())
            }
            check(input.read() == -1) { "歌曲长度超出声明范围" }
            output.sync()
            check(output.size() == size) { "歌曲长度校验失败" }
        }
        check(!job.cancelled.get()) { "保存已暂停" }
        check(SongStorage.valid(partial)) { "歌曲媒体校验失败" }
        check(target.delete() && partial.renameTo(target)) { "保存歌曲失败" }
        if (target is SongStorage.FileMedia) SongFileValidator.forget(target.file)
        if (!SongStorage.valid(target)) { target.delete(); error("歌曲媒体校验失败") }
        if (job.cloud != null) { upload(song, job, target); return }
        song.path = target.path
        directory.child(job.filename + ".complete.json").writeText(JSONObject()
            .put("provider", "openlist")
            .put("bytes", size).put("song", song.toJson()).toString())
        PersonalMediaStore.remember(song)
        job.callbacks.forEach { it.onDownloadComplete(song, checkNotNull(song.path)) }
    }
}
