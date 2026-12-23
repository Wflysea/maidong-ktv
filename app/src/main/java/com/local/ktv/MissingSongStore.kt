package com.local.ktv

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/**
 * 记录搜索不到的歌曲/关键词，供用户在扫码点歌页导出成表格（CSV），
 * 便于后续按表补歌。独立文件存储，不干扰个人状态快照。
 */
class MissingSongStore(private val file: File) {
    data class Entry(
        val keyword: String,
        val type: String,
        val source: String,
        val count: Int,
        val firstAt: Long,
        val lastAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("keyword", keyword)
            put("type", type)
            put("source", source)
            put("count", count)
            put("firstAt", firstAt)
            put("lastAt", lastAt)
        }
    }

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun load() {
        entries.clear()
        runCatching {
            if (!file.exists()) return
            val array = JSONArray(file.bufferedReader(Charsets.UTF_8).use { it.readText() })
            repeat(array.length()) {
                val obj = array.optJSONObject(it) ?: return@repeat
                val keyword = obj.optString("keyword").trim()
                if (keyword.isEmpty()) return@repeat
                val type = obj.optString("type", "song")
                entries[keyOf(keyword, type)] = Entry(
                    keyword = keyword,
                    type = type,
                    source = obj.optString("source", "tv"),
                    count = obj.optInt("count", 1).coerceAtLeast(1),
                    firstAt = obj.optLong("firstAt", System.currentTimeMillis()),
                    lastAt = obj.optLong("lastAt", System.currentTimeMillis()),
                )
            }
        }.onFailure { android.util.Log.e("MissingSongStore", "读取未搜到歌曲记录失败", it) }
    }

    /** 记录一次搜索无结果。相同关键词+类型合并并累加次数。 */
    @Synchronized
    fun record(keyword: String, type: String, source: String): Boolean {
        val key = keyword.trim()
        if (key.isEmpty()) return false
        val searchType = if (type == "singer") "singer" else "song"
        val now = System.currentTimeMillis()
        val id = keyOf(key, searchType)
        val old = entries[id]
        entries[id] = Entry(
            keyword = key,
            type = searchType,
            source = source,
            count = (old?.count ?: 0) + 1,
            firstAt = old?.firstAt ?: now,
            lastAt = now,
        )
        if (entries.size > MAX_ENTRIES) {
            val overflow = entries.size - MAX_ENTRIES
            entries.entries.sortedBy { it.value.lastAt }.take(overflow)
                .forEach { entries.remove(it.key) }
        }
        save()
        return true
    }

    @Synchronized fun snapshot(): List<Entry> = entries.values.sortedByDescending { it.lastAt }
    @Synchronized fun count(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
        save()
    }

    /** 生成 UTF-8 BOM 的 CSV 表格，Excel/WPS 可直接打开且中文不乱码。 */
    @Synchronized
    fun csv(): String = buildString {
        append('\uFEFF')
        append("序号,歌曲/关键词,搜索类型,未找到次数,搜索来源,首次搜索时间,最近搜索时间\r\n")
        snapshot().forEachIndexed { index, entry ->
            listOf(
                (index + 1).toString(),
                entry.keyword,
                typeLabel(entry.type),
                entry.count.toString(),
                sourceLabel(entry.source),
                formatTime(entry.firstAt),
                formatTime(entry.lastAt),
            ).joinToString(",") { escapeCsv(it) }.let { append(it).append("\r\n") }
        }
    }

    private fun save() {
        runCatching {
            file.parentFile?.mkdirs()
            val array = JSONArray()
            snapshot().forEach { array.put(it.toJson()) }
            val text = array.toString(2)
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(text.toByteArray(Charsets.UTF_8))
                atomic.finishWrite(output)
            } catch (error: Exception) {
                atomic.failWrite(output)
                throw error
            }
        }.onFailure { android.util.Log.e("MissingSongStore", "保存未搜到歌曲记录失败", it) }
    }

    companion object {
        private const val MAX_ENTRIES = 500
        private fun keyOf(keyword: String, type: String): String = "$type|$keyword"
        fun typeLabel(type: String): String = if (type == "singer") "歌手" else "歌名/综合"
        fun sourceLabel(source: String): String = if (source == "mobile") "手机点歌" else "电视点歌"
        private fun formatTime(ms: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(ms))

        private fun escapeCsv(value: String): String {
            val safe = value.replace("\"", "\"\"")
            val needsQuote = safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
            return if (needsQuote) "\"$safe\"" else safe
        }
    }
}
