package com.tilixibiesi.ui

import com.tilixibiesi.R
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.ProtectedWords
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.ToastUtils

import android.app.AlertDialog
import android.content.Context
import android.widget.EditText

/**
 * 歌曲重命名流程（确认 → 输入新名 → 校验 → 保存）的共享实现。
 *
 * 主「歌曲」页与歌单详情页原先各有一份同构的 `showRenameDialog` /
 * `showRenameInputDialog`，只有弹窗工厂（主题与标题样式）、提示色/内边距、
 * 受限文案与重命名后的刷新动作不同，这些差异全部通过参数与回调传入。
 *
 * **命名语义（AGENTS.md）**：`bean.musicName` 是磁盘上的原始文件名，
 * 屏蔽词校验、写 `DataFileUtils.saveRenameEntry` 都必须用原始名；
 * 展示给用户的当前名称一律用 `DataFileUtils.getDisplayName(原始名)`。
 */
object SongRenameDialogs {

    /**
     * 展示重命名歌曲的弹窗流程。
     *
     * @param context 页面或 Activity 上下文（用于取本地化文案与构造 EditText）
     * @param bean 目标歌曲；只用其 `musicName`（原始名）
     * @param restrictedMessage 命中屏蔽词时展示的完整拒绝文案（两个调用点的
     *   资源与是否带歌曲名不同，由调用方自行拼好）
     * @param showDialog 实际创建并展示弹窗的工厂（各页的 `showMaterialDialog`）
     * @param onRenamed 重命名表写入成功后的刷新动作
     * @param builderThemeResId 传给 `AlertDialog.Builder` 的主题；null 用默认主题
     * @param inputHintColor 新名称输入框的 hint 颜色；null 表示按主题
     *   （[FontUtils.dimmed]）在输入框真正弹出时取色
     * @param inputPaddingPx 输入框四边的内边距（px），0 表示不改原默认值
     */
    fun showSongRenameDialog(
        context: Context,
        bean: MusicBean,
        restrictedMessage: () -> String,
        showDialog: (AlertDialog.Builder) -> AlertDialog,
        onRenamed: () -> Unit,
        builderThemeResId: Int? = null,
        inputHintColor: Int? = null,
        inputPaddingPx: Int = 0
    ) {
        // 原始名用于校验/写表；展示名只用于界面文案。
        val originalName = bean.musicName
        val displayName = DataFileUtils.getDisplayName(originalName)
        showDialog(
            newBuilder(context, builderThemeResId)
                .setTitle(LanguageUtils.getString(context, R.string.rename_song_title))
                .setMessage(
                    LanguageUtils.getString(context, R.string.rename_current_name, displayName)
                )
                .setPositiveButton(LanguageUtils.getString(context, R.string.rename_button)) { _, _ ->
                    showRenameInputDialog(
                        context = context,
                        originalName = originalName,
                        restrictedMessage = restrictedMessage,
                        showDialog = showDialog,
                        onRenamed = onRenamed,
                        builderThemeResId = builderThemeResId,
                        inputHintColor = inputHintColor,
                        inputPaddingPx = inputPaddingPx
                    )
                }
                .setNegativeButton(LanguageUtils.getString(context, R.string.btn_cancel), null)
        )
    }

    private fun showRenameInputDialog(
        context: Context,
        originalName: String,
        restrictedMessage: () -> String,
        showDialog: (AlertDialog.Builder) -> AlertDialog,
        onRenamed: () -> Unit,
        builderThemeResId: Int?,
        inputHintColor: Int?,
        inputPaddingPx: Int
    ) {
        val fontColor = FontUtils.color(context)
        val input = EditText(context).apply {
            setText(DataFileUtils.getDisplayName(originalName))
            setSelection(text.length)
            background = resources.getDrawable(R.drawable.edittext_bg, null)
            setTextColor(fontColor)
            setHintTextColor(inputHintColor ?: FontUtils.dimmed(context))
            if (inputPaddingPx > 0) {
                setPadding(inputPaddingPx, inputPaddingPx, inputPaddingPx, inputPaddingPx)
            }
        }
        showDialog(
            newBuilder(context, builderThemeResId)
                .setTitle(LanguageUtils.getString(context, R.string.rename_input_title))
                .setView(input)
                .setPositiveButton(LanguageUtils.getString(context, R.string.btn_ok)) { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isEmpty()) {
                        ToastUtils.show(
                            context,
                            LanguageUtils.getString(context, R.string.rename_empty_error)
                        )
                        return@setPositiveButton
                    }
                    // 屏蔽词按原始名判断，避免用户靠重命名绕过对受限曲目的保护。
                    if (ProtectedWords.KEYWORDS.any { originalName.contains(it) }) {
                        showDialog(
                            newBuilder(context, builderThemeResId)
                                .setTitle(
                                    LanguageUtils.getString(context, R.string.delete_restricted_title)
                                )
                                .setMessage(restrictedMessage())
                                .setPositiveButton(
                                    LanguageUtils.getString(context, R.string.btn_ok),
                                    null
                                )
                        )
                        return@setPositiveButton
                    }
                    // 写表用原始名作为 key，不用展示名。
                    DataFileUtils.saveRenameEntry(originalName, newName)
                    onRenamed()
                    ToastUtils.show(
                        context,
                        LanguageUtils.getString(context, R.string.rename_success)
                    )
                }
                .setNegativeButton(LanguageUtils.getString(context, R.string.btn_cancel), null)
        )
    }

    private fun newBuilder(context: Context, themeResId: Int?): AlertDialog.Builder =
        if (themeResId != null) AlertDialog.Builder(context, themeResId)
        else AlertDialog.Builder(context)
}
