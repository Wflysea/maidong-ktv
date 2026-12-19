package com.local.ktv

import android.os.Looper
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections

/** 表单协议直连，不加载旧 JS、设备模拟或旧 CDN 地址。 */
object IgebaApiClient {
    const val CLOUD_URL = "http://app.ige8.net/cloud.php"
    const val ADDRESS_URL = "http://app.ige8.net/telnet.php"
    const val USER_AGENT = "Mozilla/3.0 (compatible; Indy Library)"
    @Volatile internal var cloudUrlOverride: String? = null
    private val activeCatalogConnections = Collections.synchronizedSet(HashSet<HttpURLConnection>())

    internal class HttpStatusException(val statusCode: Int) : IOException("目录接口 HTTP $statusCode")

    /** 上游对空 Filter 全库查询会返回“请使用鸿蒙客户端”的拒绝文案，属不可通过重试恢复的永久性错误。 */
    internal class CatalogUnsupportedException :
        IOException("曲库查询条件无效，已保留现有曲库，可直接点歌使用")

    fun cancelCatalogRequests() {
        val snapshot = synchronized(activeCatalogConnections) { activeCatalogConnections.toList() }
        snapshot.forEach { runCatching { it.disconnect() } }
    }

    fun post(
        command: String,
        params: JSONObject,
        address: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): JSONObject {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        check(mainLooper == null || Looper.myLooper() != mainLooper) { "目录及地址请求必须在后台线程执行" }
        val form = linkedMapOf("VER" to if (address) "10.0" else "6",
            "CMD" to command, "PARAMS" to params.toString())
        val body = form.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }.toByteArray(Charsets.UTF_8)
        val targetUrl = if (address) ADDRESS_URL else (cloudUrlOverride ?: CLOUD_URL)
        // 取址同样会遭遇服务端 503 限流；允许多次尝试，配合下方 5xx 退避重试。
        val maxAttempts = 3
        var lastError: IOException? = null
        for (attempt in 1..maxAttempts) {
            if (isCancelled()) throw InterruptedIOException("已取消曲库更新")
            val connection = URL(targetUrl).openConnection() as HttpURLConnection
            if (!address) activeCatalogConnections.add(connection)
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 15_000
                connection.readTimeout = 40_000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                connection.setRequestProperty("User-Agent", USER_AGENT)
                IgebaAccount.attach(connection)
                connection.outputStream.use { it.write(body) }
                val statusCode = connection.responseCode
                if (statusCode in 500..599 && attempt < maxAttempts) {
                    lastError = HttpStatusException(statusCode)
                    if (isCancelled()) throw InterruptedIOException("已取消曲库更新")
                    Thread.sleep(400L * attempt)
                    continue
                }
                if (statusCode !in 200..299) throw HttpStatusException(statusCode)
                IgebaAccount.receive(connection)
                val result = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                if (result.has("Result") && result.optInt("Result") < 0) {
                    val description = result.optString("Description", "歌源拒绝请求")
                    // 上游对非鸿蒙客户端返回“请使用鸿蒙客户端.”，属永久性拒绝，转成清晰文案且不再重试。
                    if (description.contains("鸿蒙")) throw CatalogUnsupportedException()
                    throw IOException(description)
                }
                return result
            } catch (error: InterruptedIOException) {
                if (isCancelled()) throw InterruptedIOException("已取消曲库更新")
                if (attempt >= maxAttempts) throw error
                lastError = error
                runCatching { Thread.sleep(400L * attempt) }
            } catch (error: HttpStatusException) {
                throw error
            } catch (error: IOException) {
                if (isCancelled()) throw InterruptedIOException("已取消曲库更新")
                // 鸿蒙限制等永久性错误立即抛出，避免重复请求无意义地等待。
                if (attempt >= maxAttempts || error is CatalogUnsupportedException) throw error
                lastError = error
                runCatching { Thread.sleep(400L * attempt) }
            } finally {
                activeCatalogConnections.remove(connection)
                connection.disconnect()
            }
        }
        throw lastError ?: IOException("目录请求失败")
    }

    data class MediaAddress(val songNumber: String, val url: String, val voiceChannel: Int,
        val rightsCode: Int, val reason: String)

    fun address(songNumber: String, userId: Long = IgebaAccount.session?.userId ?: throw IOException("请先登录 i歌霸账号")): MediaAddress {
        require(songNumber.matches(Regex("\\d{1,16}"))) { "缺少有效的新歌源歌曲编号" }
        val result = post("GET_SONGADDR", JSONObject()
            .put("UserId", userId).put("SongNumber", songNumber), true)
        val rights = result.optJSONObject("Rights") ?: throw IOException("歌源未返回权限状态")
        val code = rights.optInt("Code", Int.MIN_VALUE)
        if (code != 0 && code != 1) throw IOException(rights.optString("Reason", "歌源未提供播放权限"))
        val url = result.optString("FileUrl")
        if (code == 1 && url.isBlank()) throw MissingSongAddress()
        require(url.startsWith("http://") || url.startsWith("https://")) { "歌源未返回播放地址" }
        return MediaAddress(songNumber, url, result.optInt("VoiceChannel", 0),
            code, rights.optString("Reason"))
    }

    fun tags(tagType: Int = 1, tagFor: Int = 1, tagTo: Int = 2, isCancelled: () -> Boolean = { false }): List<String> {
        val result = post("GET_TAGS", JSONObject().put("TagType", tagType).put("TagFor", tagFor).put("TagTo", tagTo),
            isCancelled = isCancelled)
        val array = result.optJSONArray("Tags") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf(String::isNotBlank) }
    }

    fun songs(page: Int, pageSize: Int, filter: JSONObject = JSONObject(), isCancelled: () -> Boolean = { false }): JSONObject {
        val params = JSONObject().put("UserId", 0).put("Filter", filter)
            .put("Page", JSONObject().put("PageNo", page).put("PageSize", pageSize))
        // 默认发布时间排序存在大量并列值，会在全库跨页同步时重复/漏项；
        // 全库按语种翻页（带 LanguageName、无 Package）必须显式按歌名排序。
        if (filter.has("LanguageName") && !filter.has("Package")) {
            params.put("Order", org.json.JSONArray().put(JSONObject().put("SongName", 0)))
        }
        return post("GET_SONGS", params, isCancelled = isCancelled)
    }

    fun packages(type: Int, page: Int, pageSize: Int, isCancelled: () -> Boolean = { false }): JSONObject =
        post("GET_PACGS", JSONObject().put("PackageType", type).put("Filter", "")
            .put("Page", JSONObject().put("PageNo", page).put("PageSize", pageSize)), isCancelled = isCancelled)
}
