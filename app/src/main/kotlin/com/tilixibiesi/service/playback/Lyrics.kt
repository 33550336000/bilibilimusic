package com.tilixibiesi.service.playback

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliLyric
import com.tilixibiesi.bili.BiliLyricHelper
import com.tilixibiesi.bili.BiliLyricStore
import com.tilixibiesi.bili.BiliSearchHelper
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.CacheManager

import android.content.Context
import android.os.Handler

/**
 * 歌词的加载与逐行取词。
 *
 * ### 为什么单独一个类
 * 歌词有两个容易写错的点：一是它**必须按 bvid 判断"这次结果是不是还该要"**
 * （异步加载期间用户可能已经切歌，晚到的歌词会把通知栏改成上一首的词）；
 * 二是取词要用**播放器进度**而不是 UI 广播的进度，否则通知栏歌词会比声音慢一拍。
 *
 * 这两个约束散在服务里时，前者靠一个 `lyricLoadingBvid` 变量、后者靠调用点自己
 * 记得传对参数，都没法从签名上体现。抽出来之后，前者变成 [load] 内部的代际校验，
 * 后者变成 [lineAt] 的唯一入参语义。
 */
class Lyrics(
    private val context: Context,
    private val handler: Handler,
    /** 通知副标题刷新：歌词变了要让通知栏跟上。 */
    private val onLyricReady: () -> Unit
) {

    private companion object {
        const val TAG = "Lyrics"
    }

    private var current: BiliLyric? = null

    /** 正在加载哪首歌的歌词；用于丢弃过期结果。 */
    private var loadingBvid: String? = null

    /** 已经加载完（含"确认没有歌词"）的 bvid，避免重复请求。 */
    private var finishedBvid: String? = null

    /** 当前歌词；无歌词时为 null。 */
    fun current(): BiliLyric? = current

    /**
     * 按播放进度取当前应显示的那一行。
     *
     * @param isPlaying 没有歌词时用它决定显示"正在播放"还是"已暂停"
     */
    fun lineAt(positionMs: Long, isPlaying: Boolean): String {
        val lyric = current
        if (lyric != null) {
            val text = lyric.textAt(positionMs)
            if (!text.isNullOrEmpty()) return text
        }
        return LanguageUtils.getString(
            context,
            if (isPlaying) R.string.text_playing else R.string.text_paused
        )
    }

    /**
     * 加载某首 B 站曲目的歌词。
     *
     * 优先读本地缓存，未命中再走网络（先解析 cid）。整个过程中若用户切了歌
     * （[loadingBvid] 不再是 [bvid]），结果直接丢弃——这是唯一需要判代际的地方。
     */
    fun load(bean: MusicBean, bvid: String, durationSec: Int) {
        if (finishedBvid == bvid) return
        loadingBvid = bvid
        current = null

        val baseName = CacheManager.baseNameOf(bean)

        AppExecutors.io.execute {
            val local = BiliLyricStore.load(baseName)
            if (local != null) {
                handler.post {
                    if (loadingBvid != bvid) return@post
                    finishedBvid = bvid
                    current = local
                    onLyricReady()
                }
                return@execute
            }

            val cookie = SpUtils.getBiliCookie(context)
            val cid = BiliSearchHelper.resolveCid(bvid, cookie) ?: 0L
            if (cid <= 0L) {
                handler.post { if (loadingBvid == bvid) finishedBvid = bvid }
                return@execute
            }
            val lyric = BiliLyricHelper.fetch(
                bvid = bvid,
                cid = cid,
                durationSec = durationSec,
                cookie = cookie
            )
            if (lyric != null) BiliLyricStore.save(baseName, lyric)
            handler.post {
                if (loadingBvid != bvid) return@post
                finishedBvid = bvid
                current = lyric
                onLyricReady()
            }
        }
    }

    /** 换歌时清空。不猜"同 bvid 可以复用"——换歌就是换上下文。 */
    fun clear() {
        current = null
        loadingBvid = null
        finishedBvid = null
    }
}
