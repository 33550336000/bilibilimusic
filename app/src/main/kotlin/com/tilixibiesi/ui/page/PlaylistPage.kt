package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.PlaylistManager
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.PlaylistBean
import com.tilixibiesi.ui.PlaylistDetailActivity
import com.tilixibiesi.ui.SelectMusicActivity
import com.tilixibiesi.ui.adapter.PlaylistAdapter
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.ShareHelper
import com.tilixibiesi.util.TvCompat

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * 主页面 1「歌单」：展示全部歌单（支持子歌单），点击进入 [PlaylistDetailActivity]。
 *
 * 歌单数据结构是无限层级的 [PlaylistBean]，落盘在 `Appdata/Playlist.txt`；
 * 本页只做扁平化的树形展示，增删改都委托给 [PlaylistManager]。
 */
class PlaylistPage(base: Context) : BasePage(base) {

    private lateinit var lvPlaylists: ListView
    private lateinit var playlistList: MutableList<PlaylistBean>
    private lateinit var adapter: PlaylistAdapter
    private lateinit var btnAddPlaylist: ImageButton
    private lateinit var tvPlaylistHint: TextView
    private var pendingPlaylistId: String? = null

    companion object {
        private const val REQUEST_SELECT_MUSIC = 1001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setContentView(R.layout.activity_playlist)

        lvPlaylists = findViewById(R.id.lv_playlists)!!
        btnAddPlaylist = findViewById(R.id.btn_add_playlist)!!
        tvPlaylistHint = findViewById(R.id.tv_playlist_hint)!!

        applyTitleStyle()
        loadPlaylists()

        adapter = PlaylistAdapter(
            context = this,
            list = playlistList,
            onOpen = ::openPlaylist,
            onLongClick = ::showPlaylistOptionsDialog,
            onAdd = ::pickSongsForPlaylist
        )
        lvPlaylists.adapter = adapter
        // 遥控器确认键走 AdapterView.performItemClick，只认 OnItemClickListener；
        // 行的 setOnClickListener 只覆盖触摸，缺此监听时确认键无反应。
        lvPlaylists.onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
            val playlist = playlistList.getOrNull(position) ?: return@OnItemClickListener
            openPlaylist(playlist)
        }

        btnAddPlaylist.setOnClickListener { showCreatePlaylistDialog() }
    }

    override fun onResume() {
        applyTitleStyle()
        loadPlaylists()
        adapter.notifyDataSetChanged()
        TvCompat.attachRowSelectionHighlight(lvPlaylists)
    }

    override fun initialFocusView(): View? =
        if (playlistList.isNotEmpty()) lvPlaylists else btnAddPlaylist

    private fun showMaterialDialog(builder: AlertDialog.Builder): AlertDialog =
        DialogHelper.createStyledDialog(this, builder)

    private fun openPlaylist(playlist: PlaylistBean) {
        val intent = Intent(this, PlaylistDetailActivity::class.java)
        intent.putExtra(PlaylistDetailActivity.EXTRA_PLAYLIST_ID, playlist.id)
        startActivity(intent)
    }

    private fun pickSongsForPlaylist(playlist: PlaylistBean) {
        pendingPlaylistId = playlist.id
        val intent = Intent(this, SelectMusicActivity::class.java)
        intent.putExtra(SelectMusicActivity.EXTRA_PLAYLIST_ID, playlist.id)
        startActivityForResult(intent, REQUEST_SELECT_MUSIC)
    }

    private fun applyTitleStyle() {
        val fontColor = FontUtils.color(this)
        val fontSize = SpUtils.getFontSize(this).toFloat()
        tvPlaylistHint.setTextColor(fontColor)
        tvPlaylistHint.textSize = fontSize
    }

    private fun loadPlaylists() {
        val loaded = PlaylistManager.getPlaylists(this).toMutableList()
        for (pl in loaded) DataFileUtils.removeInvisible(pl.musicList)

        if (!::playlistList.isInitialized) {
            playlistList = loaded
        } else {
            playlistList.clear()
            playlistList.addAll(loaded)
        }
    }

    private fun showCreatePlaylistDialog() {
        val fontColor = DialogHelper.fontColor(this)

        val input = EditText(this).apply {
            hint = LanguageUtils.getString(this@PlaylistPage, R.string.playlist_name_hint)
            setTextColor(fontColor)
            setHintTextColor(Color.GRAY)
        }
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.new_playlist_title)
                .setView(input)
                .setPositiveButton(R.string.btn_ok) { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isEmpty()) {
                        Toast.makeText(this, R.string.rename_empty_error, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    PlaylistManager.createPlaylist(this, name)
                    loadPlaylists()
                    adapter.notifyDataSetChanged()
                }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }

    private fun showPlaylistOptionsDialog(playlist: PlaylistBean) {
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(
                    LanguageUtils.getString(
                        this@PlaylistPage, R.string.playlist_options_title, playlist.name
                    )
                )
                .setItems(
                    arrayOf(
                        LanguageUtils.getString(this@PlaylistPage, R.string.now_playing_share),
                        LanguageUtils.getString(this@PlaylistPage, R.string.rename_button),
                        LanguageUtils.getString(this@PlaylistPage, R.string.delete)
                    )
                ) { _, which ->
                    when (which) {
                        0 -> ShareHelper.sharePlaylist(this@PlaylistPage, playlist)
                        1 -> showRenameDialog(playlist)
                        else -> showDeletePlaylistConfirm(playlist)
                    }
                }
        )
    }

    private fun showRenameDialog(playlist: PlaylistBean) {
        val fontColor = DialogHelper.fontColor(this)

        val input = EditText(this).apply {
            setText(playlist.name)
            setSelection(text.length)
            setTextColor(fontColor)
            setHintTextColor(Color.GRAY)
        }
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.rename_playlist_title)
                .setView(input)
                .setPositiveButton(R.string.btn_ok) { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isEmpty()) {
                        Toast.makeText(this, R.string.rename_empty_error, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    showMaterialDialog(
                        AlertDialog.Builder(this)
                            .setTitle(R.string.confirm_rename_title)
                            .setMessage(
                                LanguageUtils.getString(
                                    this@PlaylistPage, R.string.confirm_rename_message,
                                    playlist.name, newName
                                )
                            )
                            .setPositiveButton(R.string.btn_ok) { _, _ ->
                                PlaylistManager.renamePlaylist(this, playlist.id, newName)
                                loadPlaylists()
                                adapter.notifyDataSetChanged()
                                Toast.makeText(this, R.string.rename_success, Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(R.string.btn_cancel, null)
                    )
                }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }

    private fun showDeletePlaylistConfirm(playlist: PlaylistBean) {
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.delete_playlist_title)
                .setMessage(
                    LanguageUtils.getString(
                        this@PlaylistPage, R.string.delete_playlist_message, playlist.name
                    )
                )
                .setPositiveButton(R.string.delete) { _, _ ->
                    PlaylistManager.deletePlaylist(this, playlist.id)
                    loadPlaylists()
                    adapter.notifyDataSetChanged()
                    Toast.makeText(this, R.string.playlist_deleted, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_SELECT_MUSIC && resultCode == android.app.Activity.RESULT_OK && data != null) {
            val selectedMusic = SelectMusicActivity.readSelectedMusic(data)
            val targetPlaylist = pendingPlaylistId
            if (selectedMusic.isNotEmpty() && targetPlaylist != null) {
                for (music in selectedMusic) {
                    PlaylistManager.addMusicToPlaylist(this, targetPlaylist, music)
                }
                loadPlaylists()
                adapter.notifyDataSetChanged()
                Toast.makeText(
                    this,
                    LanguageUtils.getString(
                        this@PlaylistPage, R.string.songs_added_format, selectedMusic.size
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

}
