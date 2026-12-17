package com.tilixibiesi.ui
import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliHistoryHelper
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.BackgroundHelper
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.WindowUtils

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.widget.*

/**
 * 「把歌曲加入歌单」的选择页，由 [ShareHelper] / 长按菜单等入口拉起。
 *
 * 进来时通过 [EXTRA_PLAYLIST_ID] 指定目标歌单，用户勾选后把结果放在
 * [EXTRA_SELECTED_MUSIC] 里回传给调用方（走 onActivityResult）。
 */
class SelectMusicActivity : BaseActivity() {
    companion object {
        private const val TAG = "SelectMusicActivity"

        const val EXTRA_PLAYLIST_ID = "playlist_id"
        const val EXTRA_SELECTED_MUSIC = "selected_music_list"

        /**
         * 从 `onActivityResult` 的 Intent 里取出用户选中的曲目。
         *
         * `getSerializableExtra(String)` 在 API 33 起废弃（不安全转型），
         * 33+ 用带 Class 的重载，低版本就地抑制。
         */
        @Suppress("DEPRECATION", "UNCHECKED_CAST")
        fun readSelectedMusic(intent: Intent?): List<MusicBean> {
            if (intent == null) return emptyList()
            val raw = if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent.getSerializableExtra(EXTRA_SELECTED_MUSIC, ArrayList::class.java)
            } else {
                intent.getSerializableExtra(EXTRA_SELECTED_MUSIC)
            }
            return (raw as? List<MusicBean>).orEmpty()
        }
    }

    private lateinit var allMusicList: MutableList<MusicBean>
    private lateinit var filteredList: MutableList<MusicBean>
    private lateinit var lvSelect: ListView
    private lateinit var adapter: SelectAdapter
    private lateinit var btnCancel: Button
    private lateinit var btnConfirm: Button
    private val selectedPositions = HashSet<Int>()
    private lateinit var bgHost: View
    private lateinit var etSearch: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_select_music)
        setFullScreen()

        bgHost = findViewById(R.id.select_bg_host)
        lvSelect = findViewById(R.id.lv_select)
        btnCancel = findViewById(R.id.btn_cancel)
        btnConfirm = findViewById(R.id.btn_confirm)
        etSearch = findViewById(R.id.et_search)

        val fontColor = FontUtils.color(this)
        btnCancel.setTextColor(fontColor)
        btnConfirm.setTextColor(fontColor)
        etSearch.setTextColor(fontColor)
        etSearch.setHintTextColor(FontUtils.dimmed(this))

        allMusicList = loadSelectableMusic()

        filteredList = allMusicList.toMutableList()

        adapter = SelectAdapter()
        lvSelect.adapter = adapter

        lvSelect.setOnItemClickListener { _, _, position, _ ->
            if (selectedPositions.contains(position)) selectedPositions.remove(position)
            else selectedPositions.add(position)
            adapter.notifyDataSetChanged()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterMusic(s.toString())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnCancel.setOnClickListener { finish() }
        btnConfirm.setOnClickListener {
            if (selectedPositions.isEmpty()) {
                Toast.makeText(this, LanguageUtils.getString(this@SelectMusicActivity, R.string.no_song_selected), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val selectedList = selectedPositions.map { filteredList[it] }.toList()
            // MusicBean 实现了 Serializable，结果需要用 ArrayList 承载（Intent 只认
            // 具体的集合实现类）；接收端见 [readSelectedMusic]
            val resultIntent = Intent().apply {
                putExtra(EXTRA_SELECTED_MUSIC, ArrayList(selectedList))
            }
            setResult(RESULT_OK, resultIntent)
            finish()
        }

        applyBackground()
    }

    override fun onResume() {
        super.onResume()
        BackgroundHelper.setActive(bgHost, true)
    }

    override fun onPause() {
        super.onPause()
        BackgroundHelper.setActive(bgHost, false)
    }

    override fun onDestroy() {
        BackgroundHelper.release(bgHost)
        super.onDestroy()
    }

    private fun loadSelectableMusic(): MutableList<MusicBean> {
        val local = DataFileUtils.loadMusicList().toMutableList()

        val bili = try {
            BiliHistoryHelper.loadAllNormalized()
        } catch (e: Exception) {
            AppLog.d(TAG, "读取 B 站收藏失败: ${e.message}")
            emptyList()
        }

        val result = ArrayList<MusicBean>(local.size + bili.size)
        result.addAll(bili)
        result.addAll(local)
        DataFileUtils.removeInvisible(result)
        return result
    }

    private fun filterMusic(keyword: String) {
        filteredList.clear()
        if (keyword.isEmpty()) {
            filteredList.addAll(allMusicList)
        } else {
            val lowerKeyword = keyword.lowercase()
            allMusicList.forEach { bean ->
                if (DataFileUtils.getDisplayName(bean.musicName).lowercase().contains(lowerKeyword)) {
                    filteredList.add(bean)
                }
            }
        }
        selectedPositions.clear()
        adapter.notifyDataSetChanged()
    }

    private fun setFullScreen() {
            WindowUtils.setFullScreen(this)
    }

    internal fun applyBackground() {
        val alphaPercent = SpUtils.getBackgroundAlpha(this)
        BackgroundHelper.applyBackground(this, bgHost, alphaPercent)
    }

    inner class SelectAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredList.size
        override fun getItem(pos: Int): Any = filteredList[pos]
        override fun getItemId(pos: Int): Long = pos.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_music_select, parent, false)
            val tvName = view.findViewById<TextView>(R.id.tv_music_name)
            val bean = filteredList[position]
            tvName.text = DataFileUtils.getDisplayName(bean.musicName)

            val selected = selectedPositions.contains(position)
            view.setBackgroundColor(if (selected) Color.WHITE else Color.TRANSPARENT)
            tvName.setTextColor(if (selected) Color.BLACK else FontUtils.color(this@SelectMusicActivity))
            tvName.textSize = SpUtils.getFontSize(this@SelectMusicActivity).toFloat()
            return view
        }
    }
}
