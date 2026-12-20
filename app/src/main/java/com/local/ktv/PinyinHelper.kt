package com.local.ktv

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * 通用汉字转拼音工具，供本地歌曲与网盘歌曲的搜索索引使用。
 * 数据来自随 APK 分发的 pinyin_chars.json（与任何在线曲库无关）。
 */
object PinyinHelper {
    private var chars: JSONObject? = null

    fun init(context: Context) {
        if (chars != null) return
        chars = runCatching {
            JSONObject(context.applicationContext.assets.open("pinyin_chars.json")
                .bufferedReader().use { it.readText() })
        }.getOrNull()
    }

    fun fullPinyin(name: String): String = name.map { ch ->
        chars?.optString(ch.toString(), ch.toString()) ?: ch.toString()
    }.joinToString("").uppercase(Locale.ROOT)

    fun initials(name: String): String = name.map { ch ->
        (chars?.optString(ch.toString(), ch.toString()) ?: ch.toString()).take(1)
    }.joinToString("").uppercase(Locale.ROOT)
}
