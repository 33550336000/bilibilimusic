package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.util.PlatformCompat
import com.tilixibiesi.util.ToastUtils

import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout

import kotlin.random.Random

internal fun SettingsPage.showSendNotificationDialog() {
    val page = this
    val layout = LinearLayout(page).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(32, 16, 32, 0)
        background = null
    }
    val etTitle = EditText(page).apply {
        hint = LanguageUtils.getString(page, R.string.hint_notification_title)
        setTextColor(page.userFontColor)
        setHintTextColor(Color.GRAY)
        background = page.resources.getDrawable(R.drawable.edittext_bg, null)
        setPadding(12, 12, 12, 12)
    }
    val etContent = EditText(page).apply {
        hint = LanguageUtils.getString(page, R.string.hint_notification_content)
        setTextColor(page.userFontColor)
        setHintTextColor(Color.GRAY)
        minLines = 3
        gravity = Gravity.TOP
        background = page.resources.getDrawable(R.drawable.edittext_bg, null)
        setPadding(12, 12, 12, 12)
    }
    layout.addView(etTitle)
    layout.addView(etContent)

    page.showMaterialDialog(
        AlertDialog.Builder(page)
            .setTitle(LanguageUtils.getString(page, R.string.btn_send_notification))
            .setView(layout)
            .setPositiveButton(LanguageUtils.getString(page, R.string.btn_ok)) { _, _ ->
                val title = etTitle.text.toString().trim()
                    .ifEmpty { LanguageUtils.getString(page, R.string.notification_default_title) }
                val content = etContent.text.toString().trim()
                if (content.isEmpty()) {
                    ToastUtils.show(page, LanguageUtils.getString(page, R.string.toast_content_empty))
                } else {
                    page.sendCustomNotification(title, content)
                }
            }
            .setNegativeButton(LanguageUtils.getString(page, R.string.btn_cancel), null)
    )
}

internal fun SettingsPage.sendCustomNotification(title: String, content: String) {
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    // API 26 以下没有通知渠道，createChannel 内部直接跳过
    PlatformCompat.createChannel(
        context = this,
        channelId = CUSTOM_CHANNEL_ID,
        name = LanguageUtils.getString(this, R.string.notification_default_title),
        description = null,
        importance = PlatformCompat.IMPORTANCE_DEFAULT,
        silent = false
    )
    val builder: Notification.Builder =
        PlatformCompat.newNotificationBuilder(this, CUSTOM_CHANNEL_ID)
    var id: Int
    do {
        id = Random.nextInt(Int.MAX_VALUE)
    } while (id == 1001)
    builder
        .setContentTitle(title)
        .setContentText(content)
        .setSmallIcon(R.drawable.ic_stat_info)
        .setAutoCancel(true)
    nm.notify(id, builder.build())
    ToastUtils.show(this, LanguageUtils.getString(this, R.string.toast_notification_sent))
}

/** 用户手动发送通知所用的渠道 id。 */
private const val CUSTOM_CHANNEL_ID = "custom_user_channel"
