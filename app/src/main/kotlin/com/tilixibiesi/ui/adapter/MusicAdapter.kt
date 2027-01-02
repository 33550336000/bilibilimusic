package com.tilixibiesi.ui.adapter
import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliCoverLoader
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.TvCompat
import com.tilixibiesi.util.ViewUtils

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView

class MusicAdapter(
    private val context: Context,
    private val musicList: MutableList<MusicBean>
) : BaseAdapter() {

    companion object {
        private const val TAG = "MusicAdapter"
    }

    var showMoveButton: Boolean = false
    var onMoveClick: RowAction? = null
    var onAddToPlaylistClick: RowAction? = null
    var onDeleteClick: RowAction? = null
    var showAddButton: Boolean = true
    var showDeleteButton: Boolean = false
    var showCoverInsteadOfIndex: Boolean = false

    override fun notifyDataSetChanged() {

        themeLoaded = false
        super.notifyDataSetChanged()
        // 列表内容/文字变化不改变玻璃的几何签名，主动通知重新采样
        LiquidGlassLayout.notifyContentChanged()
    }

    private var themeFontColor: Int = Color.WHITE
    private var themeFontSize: Int = 15
    private var themeLoaded = false

    private val playingColor: Int by lazy { Color.HSVToColor(floatArrayOf(210f, 1f, 1f)) }
    private val authorColor: Int by lazy { Color.parseColor("#AAAAAA") }
    private val deleteColor: Int by lazy { Color.parseColor("#FF0000") }

    private fun ensureTheme() {
        if (themeLoaded) return
        themeLoaded = true
        themeFontSize = SpUtils.getFontSize(context)
        themeFontColor = try {
            Color.parseColor(SpUtils.getFontColor(context))
        } catch (e: Exception) {
            AppLog.d(TAG, "解析主题字体颜色失败: ${e.message}")
            Color.WHITE
        }
    }

    override fun getCount(): Int = musicList.size
    override fun getItem(position: Int): Any = musicList[position]
    override fun getItemId(position: Int): Long = position.toLong()

    /**
     * 渲染一行歌曲。标准 ViewHolder 复用写法，每行按设置项决定显示哪些按钮：
     * 序号/封面、歌名、作者、加入歌单、删除、移动。
     *
     * 主题色（字体颜色/字号）每次 `notifyDataSetChanged` 后重新读取一次，
     * 因为用户可能在设置页改了字号再切回来。
     */
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        var view = convertView
        val holder: ViewHolder
        if (view == null) {
            view = LayoutInflater.from(context).inflate(R.layout.item_music, parent, false)
            holder = ViewHolder(
                ivIndexCover = view.findViewById(R.id.iv_index_cover),
                tvMusicName = view.findViewById(R.id.tv_music_name),
                tvAuthor = view.findViewById(R.id.tv_author),
                btnAddToPlaylist = view.findViewById(R.id.btn_add_to_playlist),
                btnDelete = view.findViewById(R.id.btn_delete),
                btnMove = view.findViewById(R.id.btn_move)
            )
            // 圆角封面裁剪：XML 的 clipToOutline 要 API31，改用 API21 的 View 方法。
            holder.ivIndexCover.clipToOutline = true
            view.tag = holder
            if (TvCompat.needsFocusStyling(view.context)) {
                // TV 遥控器靠 ListView 行焦点上下移动，行内按钮不抢焦点；
                // 手机继续屏蔽子控件焦点，保持原有触摸行为不变。
                TvCompat.prepareListRow(view)
            } else {
                (view as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }

            ViewUtils.applyScaleToItemView(view, positionProvider = {
                (view.parent as? android.widget.ListView)?.getPositionForView(view) ?: -1
            })
            ViewUtils.applyScaleToButton(holder.btnAddToPlaylist)
            ViewUtils.applyScaleToButton(holder.btnDelete)
            ViewUtils.applyScaleToButton(holder.btnMove)

            holder.btnDelete.text = "+"
            holder.btnDelete.rotation = 45f
            holder.btnDelete.setTextColor(deleteColor)
            holder.btnMove.setTextColor(Color.WHITE)
        } else {
            holder = view.tag as ViewHolder
        }

        ensureTheme()

        val musicBean = musicList[position]
        val coverUrl = musicBean.coverUrl
        if (showCoverInsteadOfIndex && musicBean.isBilibili && !coverUrl.isNullOrEmpty()) {
            holder.ivIndexCover.visibility = View.VISIBLE
            BiliCoverLoader.load(holder.ivIndexCover, coverUrl, BiliCoverLoader.THUMBNAIL_WIDTH)
        } else {
            holder.ivIndexCover.visibility = View.GONE
            holder.ivIndexCover.tag = null
        }
        val displayName = DataFileUtils.getDisplayName(musicBean.musicName)
        holder.tvMusicName.text = displayName

        if (musicBean.isBilibili && !musicBean.author.isNullOrEmpty()) {
            holder.tvAuthor.visibility = View.VISIBLE
            holder.tvAuthor.text = musicBean.author
        } else {
            holder.tvAuthor.visibility = View.GONE
        }

        holder.tvMusicName.setTextColor(if (musicBean.isPlaying) playingColor else themeFontColor)
        holder.tvAuthor.setTextColor(authorColor)

        holder.tvMusicName.textSize = themeFontSize.toFloat()
        holder.tvAuthor.textSize = (themeFontSize - 3).coerceAtLeast(1).toFloat()

        holder.btnAddToPlaylist.visibility =
            if (showAddButton && onAddToPlaylistClick != null) View.VISIBLE else View.GONE

        if (showDeleteButton && onDeleteClick != null) {
            holder.btnDelete.visibility = View.VISIBLE
            holder.btnDelete.setOnClickListener {
                onDeleteClick?.onRow(position, musicBean)
            }
        } else {
            holder.btnDelete.visibility = View.GONE
            holder.btnDelete.setOnClickListener(null)
        }

        if (showMoveButton && onMoveClick != null) {
            holder.btnMove.visibility = View.VISIBLE
            holder.btnMove.setOnClickListener {
                onMoveClick?.onRow(position, musicBean)
            }
        } else {
            holder.btnMove.visibility = View.GONE
            holder.btnMove.setOnClickListener(null)
        }

        holder.btnAddToPlaylist.setOnClickListener {
            onAddToPlaylistClick?.onRow(position, musicBean)
        }

        // TV 列表的选中行靠 selected 状态显示描边；复用行绑定到当前选中位置时同步一次。
        if (TvCompat.needsFocusStyling(context)) TvCompat.syncRowSelectedState(view, parent, position)
        return view
    }

    data class ViewHolder(
        val ivIndexCover: ImageView,
        val tvMusicName: TextView,
        val tvAuthor: TextView,
        val btnAddToPlaylist: ImageButton,
        val btnDelete: TextView,
        val btnMove: TextView
    )

    /**
     * 行内按钮（加入歌单 / 删除 / 移动）共用的点击回调。
     *
     * 三个原本独立的监听接口签名完全相同，合为一个；[position] 与 [bean]
     * 仍是当前行在适配器数据列表里的下标与对应条目。
     */
    fun interface RowAction {
        fun onRow(position: Int, bean: MusicBean)
    }
}
