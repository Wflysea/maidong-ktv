package com.local.ktv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * APK 只携带 i歌霸目录和歌星图片索引，首次使用原子安装。
 * 内置库带 [BUILTIN_GENERATION] 代次：覆盖安装后若本地库代次更低，用内置全量库原子替换，
 * 解决"装了新 APK 却仍停留在旧快照（如 81801 首）"的问题。在线更新重建库时继承代次，
 * 使已在线同步到更新数据的用户不会被内置库回退。
 */
object CatalogAssets {
    private lateinit var context: Context
    fun init(value: Context) { context = value.applicationContext }
    internal val catalogBackupFile: File get() = File(AppPaths.databaseDir, "igeba_catalog.previous")

    /** 当前 APK 内置曲库的代次。每次重新打包全量库时必须递增。 */
    const val BUILTIN_GENERATION = 2
    internal const val META_GENERATION = "catalog_generation"

    @Synchronized fun install() {
        AppPaths.databaseDir.mkdirs()
        val target = AppPaths.databaseFile
        val backup = catalogBackupFile
        if (!target.exists() && backup.isFile) {
            check(backup.renameTo(target)) { "无法恢复上一份曲库" }
        }
        if (target.isFile) {
            upgradeBuiltinIfNeeded(target)
        } else {
            installOne("igeba_catalog.db", target)
        }
        installOne("singer_portraits.db", AppPaths.singerPortraitFile)
    }

    /** 本地库代次低于 APK 内置库时升级：用内置全量库原子替换。旧库无该字段视为 0。 */
    private fun upgradeBuiltinIfNeeded(target: File) {
        val localGeneration = runCatching { readGeneration(target) }.getOrDefault(0)
        if (!shouldUpgradeBuiltin(localGeneration)) return
        installFromAsset("igeba_catalog.db", target)
    }

    /** 纯判定：本地代次低于内置代次才升级；读库异常的调用方传入 0 也会触发升级。 */
    internal fun shouldUpgradeBuiltin(localGeneration: Int): Boolean =
        localGeneration < BUILTIN_GENERATION

    /** 读取库文件代次；缺字段或读取失败由调用方决定默认值。 */
    internal fun readGeneration(file: File): Int {
        if (!file.isFile) return 0
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            db.rawQuery("SELECT value FROM meta WHERE key=?", arrayOf(META_GENERATION)).use {
                if (it.moveToFirst()) it.getString(0).toIntOrNull() ?: 0 else 0
            }
        } finally { db.close() }
    }

    private fun installOne(asset: String, target: File) {
        if (target.isFile) return
        installFromAsset(asset, target)
    }

    /** 从 assets 拷贝库、校验完整性，并原子替换到 target；失败时回滚到替换前状态。 */
    private fun installFromAsset(asset: String, target: File) {
        val temporary = File(target.parentFile, target.name + ".install")
        val replaceBackup = File(target.parentFile, target.name + ".builtin-prev")
        listOf("-journal", "-wal", "-shm").forEach { File(temporary.parentFile, temporary.name + it).delete() }
        context.assets.open(asset).use { input -> temporary.outputStream().use { input.copyTo(it) } }
        val db = SQLiteDatabase.openDatabase(temporary.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            db.rawQuery("PRAGMA integrity_check", null).use {
                check(it.moveToFirst() && it.getString(0) == "ok") { "目录资源校验失败" }
            }
        } finally { db.close() }
        val hadTarget = target.isFile
        if (hadTarget) {
            replaceBackup.delete()
            check(target.renameTo(replaceBackup)) { "无法暂存旧曲库" }
        }
        try {
            check(temporary.renameTo(target)) { "无法安装目录资源" }
            if (hadTarget) replaceBackup.delete()
        } catch (error: Throwable) {
            if (hadTarget && !target.isFile) {
                check(replaceBackup.renameTo(target)) { "无法恢复旧曲库" }
            }
            temporary.delete()
            throw error
        }
    }

    fun pinyinChars(): String = context.assets.open("pinyin_chars.json").bufferedReader().use { it.readText() }
}
