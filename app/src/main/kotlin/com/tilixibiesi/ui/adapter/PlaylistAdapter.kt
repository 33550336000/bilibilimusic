package com.tilixibiesi.ui.adapter

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.PlaylistBean
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.TvCompat

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.TextView

/** 歌单行（名称 + 歌曲数 + 加入按钮）的公共适配器，供主「歌单」页与歌单详情页共用。
 * 点击/长按/加入行为由调用方通过回调注入，适配器不启动页面、不持有页面字段。
 */
class PlaylistAdapter(
    private val context: Context,
    private val list: List<PlaylistBean>,
    private val onOpen: (PlaylistBean) -> Unit,
    private val onLongClick: (PlaylistBean) -> Unit,
    private val onAdd: (PlaylistBean) -> Unit
) : BaseAdapter() {

    private val inflater = LayoutInflater.from(context)

    override fun getCount(): Int = list.size
    override fun getItem(pos: Int): Any = list[pos]
    override fun getItemId(pos: Int): Long = pos.toLong()

    override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
        val view: View
        val holder: ViewHolder
        if (convertView == null) {
            view = inflater.inflate(R.layout.item_playlist, parent, false)
            holder = ViewHolder(
                tvName = view.findViewById(R.id.tv_playlist_name),
                btnAdd = view.findViewById(R.id.btn_add_to_playlist)
            )
            view.tag = holder
            if (TvCompat.needsFocusStyling(context)) {
                TvCompat.prepareListRow(view)
            }
        } else {
            view = convertView
            holder = view.tag as ViewHolder
        }

        val pl = list[pos]
        holder.tvName.text = LanguageUtils.getString(
            context, R.string.playlist_item_format, pl.name, pl.musicList.size
        )
        holder.tvName.setTextColor(FontUtils.color(context))
        holder.tvName.textSize = (SpUtils.getFontSize(context) + 2).toFloat()

        view.setOnClickListener { onOpen(pl) }
        view.setOnLongClickListener {
            onLongClick(pl)
            true
        }
        holder.btnAdd.setOnClickListener { onAdd(pl) }

        if (TvCompat.needsFocusStyling(context)) TvCompat.syncRowSelectedState(view, parent, pos)
        return view
    }

    private class ViewHolder(
        val tvName: TextView,
        val btnAdd: ImageButton
    )
}
