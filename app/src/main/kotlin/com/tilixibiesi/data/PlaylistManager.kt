package com.tilixibiesi.data
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.model.PlaylistBean

import android.content.Context

/**
 * 歌单的读写入口。`Playlist.txt` 每次修改都是整份读改写（无增量格式），
 * 主线程与 io 线程（如拖拽排序落盘）可能并发，故所有入口统一经 [lock] 串行化，
 * 且保持同步语义以兼容「改完立刻读」的调用方。
 */
object PlaylistManager {

    /** 串行化 `Playlist.txt` 的全部读改写与读取：读也排队，避免读到后台写落盘前的旧内容。 */
    private val lock = Any()

    fun getPlaylists(context: Context): MutableList<PlaylistBean> = synchronized(lock) {
        DataFileUtils.loadPlaylists().toMutableList()
    }

    fun savePlaylists(context: Context, list: List<PlaylistBean>): Unit = synchronized(lock) {
        DataFileUtils.savePlaylists(list)
    }

    /**
     * 在锁内完成一次「读 → 改 → 写」，[block] 拿到最新列表，返回值透传给调用方。
     * 返回 [SKIP_WRITE] 表示无改动、不写盘（避免无谓序列化，也避免损坏文件读成空表后被覆盖）。
     */
    fun update(context: Context, block: (MutableList<PlaylistBean>) -> Any?): Unit =
        synchronized(lock) {
            val list = DataFileUtils.loadPlaylists().toMutableList()
            val result = block(list)
            if (result !== SKIP_WRITE) DataFileUtils.savePlaylists(list)
        }

    /** [update] 的哨兵返回值：与 `null` 区分，表示无改动、不写盘。 */
    object SKIP_WRITE

    fun createPlaylist(context: Context, name: String): PlaylistBean {
        val newPl = PlaylistBean(System.currentTimeMillis().toString(), name)
        update(context) { list ->
            list.add(newPl)
        }
        FootprintUtils.recordPlaylistEvent("创建歌单:$name")
        return newPl
    }

    private fun findPlaylistRecursive(list: List<PlaylistBean>, id: String): PlaylistBean? {
        for (pl in list) {
            if (pl.id == id) return pl
            val found = findPlaylistRecursive(pl.subPlaylists, id)
            if (found != null) return found
        }
        return null
    }

    fun addMusicToPlaylist(context: Context, playlistId: String, music: MusicBean) {
        var event: String? = null
        update(context) { list ->
            val pl = findPlaylistRecursive(list, playlistId)
                ?: return@update SKIP_WRITE
            pl.addMusic(music)
            event = "添加了:${pl.name}:${music.musicName}"
        }
        event?.let { FootprintUtils.recordPlaylistEvent(it) }
    }

    fun removeMusicFromPlaylist(context: Context, playlistId: String, music: MusicBean) {
        var event: String? = null
        update(context) { list ->
            val pl = findPlaylistRecursive(list, playlistId)
                ?: return@update SKIP_WRITE
            pl.musicList.remove(music)
            event = "删除了:${pl.name}:${music.musicName}"
        }
        event?.let { FootprintUtils.recordPlaylistEvent(it) }
    }

    fun addSubPlaylist(context: Context, parentPlaylistId: String, name: String): PlaylistBean? {
        var parentName: String? = null
        val newPl = PlaylistBean(System.currentTimeMillis().toString(), name)
        update(context) { list ->
            val parent = findPlaylistRecursive(list, parentPlaylistId)
                ?: return@update SKIP_WRITE
            parent.addSubPlaylist(newPl)
            parentName = parent.name
        }
        val owner = parentName ?: return null
        FootprintUtils.recordPlaylistEvent("在歌单「$owner」中创建了子歌单:$name")
        return newPl
    }

    fun deletePlaylist(context: Context, playlistId: String) {
        update(context) { list ->
            val existed = list.any { it.id == playlistId } ||
                containsRecursive(list, playlistId)
            list.removeAll { it.id == playlistId }
            removePlaylistRecursive(list, playlistId)
            if (existed) Unit else SKIP_WRITE
        }
    }

    /** 递归判断某个 id 是否存在于子歌单里（[deletePlaylist] 判断是否改动）。 */
    private fun containsRecursive(list: List<PlaylistBean>, id: String): Boolean =
        list.any { it.id == id || containsRecursive(it.subPlaylists, id) }

    private fun removePlaylistRecursive(list: List<PlaylistBean>, id: String) {
        for (pl in list) {
            pl.subPlaylists.removeAll { it.id == id }
            removePlaylistRecursive(pl.subPlaylists, id)
        }
    }

    fun renamePlaylist(context: Context, playlistId: String, newName: String) {
        update(context) { list ->
            val pl = findPlaylistRecursive(list, playlistId)
                ?: return@update SKIP_WRITE
            pl.name = newName
        }
    }
}
