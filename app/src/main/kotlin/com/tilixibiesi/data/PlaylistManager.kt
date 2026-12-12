package com.tilixibiesi.data
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.model.PlaylistBean

import android.content.Context

/**
 * 歌单的读写入口。
 *
 * ### 为什么所有"读 → 改 → 写"都要走 [update]
 * `Playlist.txt` 的每次修改都是**整份读取、改内存、整份写回**，没有任何增量格式。
 * 只要两个修改并发，后完成的那次就会用它的旧快照覆盖前一次的改动 ——
 * 表现是"刚删掉的歌下次打开又回来了""刚加的歌不见了"。
 *
 * 改造前所有修改都在主线程，天然串行，所以这个问题不存在。后来把"拖拽排序落盘"
 * 挪到 io 线程（拖拽收尾那一刻正卡动画帧，不能做整份 JSON 序列化 + 原子写），
 * 并发维度就出现了：后台的拖拽写会和主线程的删除/添加/重命名交错。
 *
 * 现在用 [lock] 把这批读改写串起来。锁的顺序是"先拿锁、再读盘"，所以
 * [update] 里的读一定能看到上一次 [update] 落盘后的内容。
 *
 * ### 为什么不用单线程执行器
 * 现有调用方全部是"改完立刻读"（例如 [com.tilixibiesi.ui.PlaylistPage] 创建歌单后
 * 马上 `loadPlaylists()`），改成异步会牵连一大片调用点。加锁能在不改变同步语义的
 * 前提下把并发问题解决掉；真正的重活（拖拽那一整份序列化）本来就已经在 io 线程，
 * 它拿锁的时间只是一次读 + 一次写。
 */
object PlaylistManager {

    /**
     * 串行化 `Playlist.txt` 的全部读改写。
     *
     * 覆盖面刻意包含 [getPlaylists]：读也必须排队，否则一个后台写正在进行时，
     * 主线程会读到"写了一半"的文件之外，还会读到**落盘之前**的旧内容，
     * 于是 UI 依据旧快照刷新、把用户刚做的改动回滚掉。
     */
    private val lock = Any()

    fun getPlaylists(context: Context): MutableList<PlaylistBean> = synchronized(lock) {
        DataFileUtils.loadPlaylists().toMutableList()
    }

    fun savePlaylists(context: Context, list: List<PlaylistBean>): Unit = synchronized(lock) {
        DataFileUtils.savePlaylists(list)
    }

    /**
     * 在锁内完成一次"读 → 改 → 写"。
     *
     * [block] 收到的是刚从磁盘读到的最新列表，改完由本方法统一落盘。
     * 返回 [block] 的返回值，方便调用方拿新建的对象。
     *
     * 需要后台执行的场合（例如拖拽排序）直接在 io 线程里调用本方法即可：
     * 锁会保证它与主线程的修改互斥，不会丢写。
     *
     * [block] 返回 [SKIP_WRITE] 表示"什么都没改，别写盘"。用于"目标歌单不存在"
     * 这类早退分支：此时无条件写盘会把刚读到的内容原样覆盖一遍，既白做一次
     * 序列化 + 原子写，也会在文件恰好损坏（读到的是空表）时把空表落回去。
     */
    fun update(context: Context, block: (MutableList<PlaylistBean>) -> Any?): Unit =
        synchronized(lock) {
            val list = DataFileUtils.loadPlaylists().toMutableList()
            val result = block(list)
            if (result !== SKIP_WRITE) DataFileUtils.savePlaylists(list)
        }

    /**
     * [update] 的哨兵返回值：表示这次没有产生修改，不要写盘。
     *
     * 用独立单例而不是 `null`：`null` 在调用方看来也可能是"正常的无操作结果"，
     * 两者必须能区分，否则每个早退分支都得记得自己返回什么。
     */
    object SKIP_WRITE

    fun createPlaylist(context: Context, name: String): PlaylistBean {
        val newPl = PlaylistBean(System.currentTimeMillis().toString(), name)
        update(context) { list ->
            list.add(newPl)
        }
        FootprintUtils.recordPlaylistEvent("创建歌单:$name")
        return newPl
    }

    fun getPlaylistById(context: Context, id: String): PlaylistBean? {
        return findPlaylistRecursive(getPlaylists(context), id)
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

    fun getSubPlaylists(context: Context, playlistId: String): List<PlaylistBean> {
        val playlist = getPlaylistById(context, playlistId)
        return playlist?.subPlaylists ?: emptyList()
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

    /** 递归判断某个 id 是否存在于子歌单里（[deletePlaylist] 用来判断"改没改到东西"）。 */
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
