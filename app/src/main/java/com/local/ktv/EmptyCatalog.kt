package com.local.ktv

import java.io.File

/**
 * 空曲库实现：应用不再内置或在线同步任何中心曲库。
 *
 * 本地歌曲（songs/import/U盘）与网盘歌曲（OpenList）由 SongLibrary 自行管理，
 * 本实现仅作为 SongCatalog 契约的空实现，保证搜索/浏览框架在无中心曲库时安全返回空结果。
 */
class EmptyCatalog : SongCatalog {
    override fun open(): Boolean = true
    override fun close() = Unit
    override fun isAvailable(): Boolean = false
    override fun dbFile(): File = File(AppPaths.databaseDir, "catalog.db")
    override fun songCount(): Int = 0
    override fun singerCount(): Int = 0

    override fun searchSongs(keyword: String?, offset: Int, limit: Int, language: String?): MutableList<Song> = mutableListOf()
    override fun searchSongCount(keyword: String?, language: String?): Int = 0
    override fun searchSongsBySingerKeyword(keyword: String?, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun searchSongsBySingerKeywordCount(keyword: String?): Int = 0
    override fun phoneSearchSongs(keyword: String, singerOnly: Boolean, offset: Int, limit: Int,
                                  localNumbers: Set<String>, localOnly: Boolean): MutableList<Song> = mutableListOf()
    override fun hdSongs(offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun quickSongs(limit: Int): MutableList<Song> = mutableListOf()
    override fun hotSongs(offset: Int, limit: Int, localNumbers: Set<String>): MutableList<Song> = mutableListOf()

    override fun songsByLanguage(language: String?, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun countByLanguage(language: String?): Int = 0
    override fun songsByWordCount(wordCount: Int, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun countByWordCount(wordCount: Int): Int = 0
    override fun languages(): MutableList<String> = mutableListOf()

    override fun singers(area: String?, type: String?, offset: Int, limit: Int): MutableList<Array<String?>> = mutableListOf()
    override fun searchSingers(keyword: String?, area: String?, type: String?, offset: Int, limit: Int): MutableList<Array<String?>> = mutableListOf()
    override fun singerCount(area: String?, type: String?): Int = 0
    override fun searchSingerCount(keyword: String?, area: String?, type: String?): Int = 0
    override fun songsBySinger(singerId: String, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun countSongsBySinger(singerId: String): Int = 0
    override fun searchSongsBySinger(singerId: String, keyword: String?, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun countSearchSongsBySinger(singerId: String, keyword: String?): Int = 0
    override fun songsBySingerName(singerName: String, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun countSongsBySingerName(singerName: String): Int = 0

    override fun playlists(offset: Int, limit: Int): MutableList<Array<String?>> = mutableListOf()
    override fun categoryPlaylists(keyword: String?, offset: Int, limit: Int): MutableList<Array<String?>> = mutableListOf()
    override fun categoryPlaylistCount(keyword: String?): Int = 0
    override fun rankPlaylists(): MutableList<Array<String?>> = mutableListOf()
    override fun rankSongs(playlistId: String, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun rankSongCount(playlistId: String): Int = 0
    override fun playlistSongCount(playlistId: String): Int = 0
    override fun songsInPlaylist(playlistId: String, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun searchSongsInPlaylist(playlistId: String, keyword: String?, offset: Int, limit: Int): MutableList<Song> = mutableListOf()
    override fun countSearchSongsInPlaylist(playlistId: String, keyword: String?): Int = 0

    override fun songById(songId: String?): Song? = songId?.let { PersonalMediaStore.find(it) }
    override fun matchLegacySong(legacy: Song): Song? = null
    override fun songsByFilenames(filenames: Collection<String>): MutableList<Song> = mutableListOf()
    override fun songsByNumbers(numbers: Collection<String>): MutableList<Song> = mutableListOf()
    override fun localPathSongs(): MutableList<Song> = mutableListOf()

    companion object {
        const val PAGE_SIZE = 10
    }
}
