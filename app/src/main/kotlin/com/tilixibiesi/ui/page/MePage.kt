package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliAuthApi
import com.tilixibiesi.bili.BiliCoverLoader
import com.tilixibiesi.bili.BiliLoginHelper
import com.tilixibiesi.bili.BiliRateLimit
import com.tilixibiesi.data.BiliProfileStore
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.service.DownloadService
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.ApkInstaller
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.DownloadNotifier
import com.tilixibiesi.util.DownloadProgress
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.ToastUtils
import com.tilixibiesi.util.UpdateChecker

import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView


/**
 * 主页面 4「我的」：B 站账号（扫码登录 / 头像 / 昵称）、播放足迹、缓存管理等入口。
 *
 * 登录态用 Cookie 存在 `Appdata/cookie/bilibili.txt`（见 [BiliCookieStore]），
 * 本页只负责展示与触发登录流程，实际网络交互在 [BiliLoginHelper]。
 */
class MePage(base: Context) : BasePage(base) {
    private companion object {
        private const val TAG = "MePage"

        const val CODE_OK = 0
        const val CODE_NOT_LOGIN = BiliLoginHelper.CODE_NOT_LOGIN
        const val CODE_RATE_LIMITED = -412
        const val CODE_FORBIDDEN = -799
        const val CODE_NETWORK_ERROR = -1

        const val DEDUP_INTERVAL_MS = 2_000L

        val COLOR_OK = 0xFF2E7D32.toInt()
        val COLOR_WARN = 0xFFEF6C00.toInt()
        val COLOR_ERROR = 0xFFE53935.toInt()
        val COLOR_NEUTRAL = 0xFF888888.toInt()

        val CARD_IDS = intArrayOf(
            R.id.card_me_profile,
            R.id.card_me_status,
            R.id.card_me_actions
        )
    }

    private var tvName: TextView? = null
    private var tvUid: TextView? = null
    private var tvStatus: TextView? = null
    private var tvSyncStatus: TextView? = null
    private var tvStatusDetail: TextView? = null
    private var ivAvatar: ImageView? = null
    private var btnLogin: Button? = null
    private var btnLogout: Button? = null
    private var btnMainSource: Button? = null

    /** 已在后台查过一次更新，避免同一次页面存活期内重复请求。 */
    private var updateCheckStarted = false

    /** 正在检查/下载中，防止用户连点导致并发下载。 */
    private var updateBusy = false

    /** 已下载好、等待用户装上的 APK。 */
    private var pendingApk: java.io.File? = null

    /** 授权引导弹窗是否已经弹过，避免用户拒绝后每次 resume 反复弹。 */
    private var installPromptShown = false

    private var statusChecked = false
    private var statusLoading = false
    private var lastCheckAt = 0L

    private var expired = false

    private var cachedProfile: BiliProfileStore.Profile? = null

    private var shownAvatarUrl: String? = null
    private lateinit var rootView: View

    override fun onCreate(savedInstanceState: Bundle?) {
        setContentView(R.layout.activity_me)
        rootView = pageView ?: return
        tvName = findViewById(R.id.tv_me_name)
        tvUid = findViewById(R.id.tv_me_uid)
        tvStatus = findViewById(R.id.tv_me_status)
        tvSyncStatus = findViewById(R.id.tv_me_sync_status)
        tvStatusDetail = findViewById(R.id.tv_me_status_detail)
        ivAvatar = findViewById(R.id.iv_me_avatar)
        // API31 才支持 XML 里的 android:clipToOutline，这里用 API21 可用的 View 方法
        // 保留头像按 bg_me_avatar 圆形轮廓裁剪的效果。
        ivAvatar?.clipToOutline = true
        btnLogin = findViewById(R.id.btn_me_login)
        btnLogout = findViewById(R.id.btn_me_logout)

        findViewById<TextView>(R.id.title_me_page)?.text =
            LanguageUtils.getString(this, R.string.me_title)

        btnLogin?.setOnClickListener { startLogin() }
        btnLogout?.setOnClickListener { confirmLogout() }
        findViewById<Button>(R.id.btn_me_reauth)?.setOnClickListener { startReauth() }
        findViewById<Button>(R.id.btn_me_settings)?.setOnClickListener { openSettings() }
        btnMainSource = findViewById(R.id.btn_me_main_source)
        updateMainSourceLabel()
        btnMainSource?.setOnClickListener { showMainSourceDialog() }

        findViewById<Button>(R.id.btn_me_check_update)?.setOnClickListener { onCheckUpdateClicked() }

        applyCardGlass()
        if (SpUtils.getRawBiliCookie(this).isEmpty()) {
            renderLoggedOut()
        } else {

            bindFromCache()
            showStatusChecking(clearDetail = true)
        }
    }

    private fun bindFromCache() {
        val profile = BiliProfileStore.load()
        cachedProfile = profile
        if (profile == null || !profile.isComplete) {
            tvName?.visibility = View.INVISIBLE
            tvUid?.visibility = View.GONE
            btnLogin?.visibility = View.GONE
            btnLogout?.visibility = View.GONE
            return
        }
        renderLoggedIn(profile.uname, profile.face, profile.mid)
    }

    override fun onPageShow() {
        refreshAccount(force = false)
        updateMainSourceLabel()
        // 设置页可能刚改过「液态玻璃卡片」开关，回到本页要按新配置重新应用。
        applyCardGlass()
        // 从设置页返回时 onResume 还会调 refreshAccount；这里不重复通知，
        // renderLoggedIn/renderLoggedOut 内部已经通知过。
    }

    override fun onResume() {
        refreshAccount(force = false)
        // 从「安装未知应用」设置页返回时没有 result 回调（那是 Settings 的入口），
        // 只能在 resumed 时重新判定权限。加 installPromptShown 守卫：用户若在设置页
        // 拒绝授权，这里每次 resume 都会再弹一次同一个对话框，变成甩不掉的弹窗。
        if (pendingApk != null && !installPromptShown) {
            post { if (pageView != null) continueInstall() }
        } else if (pendingApk == null) {
            autoCheckUpdateIfDue()
        }
    }

    private fun refreshAccount(force: Boolean) {
        val cookie = SpUtils.getRawBiliCookie(this)
        if (cookie.isEmpty()) {
            statusChecked = true
            expired = false
            renderLoggedOut()
            return
        }
        if (statusLoading) return
        val fresh = statusChecked && System.currentTimeMillis() - lastCheckAt < DEDUP_INTERVAL_MS
        if (!force && fresh) return
        statusChecked = true
        statusLoading = true
        if (tvStatus?.text.isNullOrEmpty() || tvStatus?.text ==
            LanguageUtils.getString(this, R.string.me_status_checking)
        ) {
            showStatusChecking(clearDetail = false)
        }

        AppExecutors.io.execute {
            val nav = BiliAuthApi.nav(cookie)

            val sameAsCache = nav.code == CODE_OK && !nav.uname.isNullOrEmpty() &&
                cachedProfile?.let {
                    it.isComplete && it.mid == nav.mid &&
                        it.uname == nav.uname && it.face == nav.face.orEmpty()
                } == true
            if (nav.code == CODE_OK && !nav.uname.isNullOrEmpty() && !sameAsCache) {
                BiliProfileStore.saveIdentity(nav.mid, nav.uname, nav.face.orEmpty())
                cachedProfile = BiliProfileStore.load()
            }
            runOnUiThread {
                statusLoading = false
                lastCheckAt = System.currentTimeMillis()
                if (pageView == null) return@runOnUiThread

                renderNav(nav, forceAvatar = !sameAsCache)
            }
        }
    }

    private fun showStatusChecking(clearDetail: Boolean) {
        bindSyncStatus()

        if (BiliRateLimit.isLimited()) {
            tvStatus?.text = LanguageUtils.getString(this, R.string.me_status_limited)
            tvStatus?.setTextColor(COLOR_WARN)
            if (clearDetail) {
                tvStatusDetail?.text =
                    LanguageUtils.getString(this, R.string.me_status_limited_search_detail)
            }
            return
        }
        tvStatus?.text = LanguageUtils.getString(this, R.string.me_status_checking)
        tvStatus?.setTextColor(COLOR_NEUTRAL)
        if (clearDetail) tvStatusDetail?.text = ""
    }

    private fun renderNav(nav: BiliAuthApi.NavResult, forceAvatar: Boolean) {
        val name = nav.uname
        when {
            nav.code == CODE_OK && !name.isNullOrEmpty() -> {
                expired = false
                renderLoggedIn(name, nav.face, nav.mid, forceAvatar)
            }

            nav.code == CODE_NOT_LOGIN -> {
                expired = true
                renderLoggedOut()
            }
            else -> keepCachedIdentity()
        }
        bindStatus(nav.code)
    }

    private fun keepCachedIdentity() {
        val cached = cachedProfile
        if (cached != null && cached.isComplete) {
            renderLoggedIn(cached.uname, cached.face, cached.mid)
        } else {
            renderLoggedOut()
        }
    }

    private fun renderLoggedIn(
        name: String,
        face: String?,
        mid: Long,
        forceAvatar: Boolean = false
    ) {
        tvName?.text = name
        tvName?.visibility = View.VISIBLE
        tvName?.setTextColor(FontUtils.color(this))
        if (mid > 0L) {
            tvUid?.text = LanguageUtils.getString(this, R.string.me_uid_format, mid.toString())
            tvUid?.visibility = View.VISIBLE
        } else {
            tvUid?.visibility = View.GONE
        }
        btnLogin?.visibility = View.GONE
        btnLogout?.visibility = View.VISIBLE
        findViewById<Button>(R.id.btn_me_reauth)?.visibility = View.VISIBLE
        showAvatar(face, forceAvatar)
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun renderLoggedOut() {
        tvName?.text = LanguageUtils.getString(this, R.string.me_not_logged_in)
        tvName?.visibility = View.VISIBLE
        tvName?.setTextColor(FontUtils.color(this))
        tvUid?.visibility = View.GONE
        btnLogin?.visibility = View.VISIBLE
        btnLogin?.text = LanguageUtils.getString(
            this,
            if (expired) R.string.me_relogin else R.string.me_login
        )
        btnLogout?.visibility = View.GONE
        findViewById<Button>(R.id.btn_me_reauth)?.visibility = View.GONE
        ivAvatar?.setImageResource(R.drawable.ic_me_avatar)
        shownAvatarUrl = null
        bindStatus(null)
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun bindStatus(code: Int?) {
        val status = tvStatus ?: return
        val detail = tvStatusDetail
        bindSyncStatus()

        val navAllowsRateLimitOverride = code == CODE_OK ||
            code == CODE_RATE_LIMITED || code == CODE_FORBIDDEN
        if (navAllowsRateLimitOverride && BiliRateLimit.isLimited()) {
            status.text = LanguageUtils.getString(this, R.string.me_status_limited)
            status.setTextColor(COLOR_WARN)
            detail?.text = LanguageUtils.getString(this, R.string.me_status_limited_search_detail)
            LiquidGlassLayout.notifyContentChanged()
            return
        }
        when (code) {
            null -> {
                status.text = LanguageUtils.getString(this, R.string.me_not_logged_in)
                status.setTextColor(COLOR_NEUTRAL)
                detail?.text =
                    LanguageUtils.getString(this, R.string.me_status_not_logged_in_detail)
            }
            CODE_OK -> {
                status.text = LanguageUtils.getString(this, R.string.me_status_ok)
                status.setTextColor(COLOR_OK)
                detail?.text = LanguageUtils.getString(this, R.string.me_status_ok_detail)
            }
            CODE_NOT_LOGIN -> {
                status.text = LanguageUtils.getString(this, R.string.me_status_expired)
                status.setTextColor(COLOR_ERROR)
                detail?.text = LanguageUtils.getString(this, R.string.me_status_expired_detail)
            }
            CODE_RATE_LIMITED, CODE_FORBIDDEN -> {
                status.text = LanguageUtils.getString(this, R.string.me_status_limited)
                status.setTextColor(COLOR_WARN)
                detail?.text = LanguageUtils.getString(this, R.string.me_status_limited_detail)
            }
            CODE_NETWORK_ERROR -> {
                status.text = LanguageUtils.getString(this, R.string.me_status_offline)
                status.setTextColor(COLOR_NEUTRAL)
                detail?.text = LanguageUtils.getString(this, R.string.me_status_offline_detail)
            }
            else -> {
                status.text = LanguageUtils.getString(this, R.string.me_status_unknown, code)
                status.setTextColor(COLOR_NEUTRAL)
                detail?.text =
                    LanguageUtils.getString(this, R.string.me_status_unknown_detail, code)
            }
        }
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun bindSyncStatus() {
        val tv = tvSyncStatus ?: return
        if (SpUtils.getRawBiliCookie(this).isEmpty()) {
            tv.visibility = View.GONE
            LiquidGlassLayout.notifyContentChanged()
            return
        }
        tv.visibility = View.VISIBLE
        val loginAt = BiliProfileStore.loginTime()
        if (loginAt <= 0L) {
            tv.text = LanguageUtils.getString(this, R.string.bili_sync_idle)
            tv.setTextColor(COLOR_NEUTRAL)
            LiquidGlassLayout.notifyContentChanged()
            return
        }
        val time = DateUtils.formatDateTime(
            this,
            loginAt,
            DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE
        )
        tv.text = LanguageUtils.getString(this, R.string.bili_sync_ok, time)
        tv.setTextColor(COLOR_OK)
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun showAvatar(face: String?, forceDownload: Boolean) {
        val view = ivAvatar ?: return
        val url = face.orEmpty()
        if (url.isEmpty()) {
            view.setImageResource(R.drawable.ic_me_avatar)
            shownAvatarUrl = null
            LiquidGlassLayout.notifyContentChanged()
            return
        }
        if (!forceDownload && url == shownAvatarUrl) return
        if (!forceDownload && url == cachedProfile?.face) {
            val local = BiliProfileStore.loadAvatar()
            if (local != null) {
                view.setImageBitmap(local)
                shownAvatarUrl = url
                LiquidGlassLayout.notifyContentChanged()
                return
            }
        }
        view.setImageResource(R.drawable.ic_me_avatar)
        LiquidGlassLayout.notifyContentChanged()
        BiliCoverLoader.fetch(url) { bitmap ->
            if (pageView == null) return@fetch
            if (bitmap == null) return@fetch
            ivAvatar?.setImageBitmap(bitmap)
            shownAvatarUrl = url
            LiquidGlassLayout.notifyContentChanged()
            AppExecutors.io.execute { BiliProfileStore.saveAvatar(bitmap) }
        }
    }

    private fun startLogin() {

        if (expired) SpUtils.saveBiliCookie(this, "")
        BiliLoginHelper.ensureLoggedIn(activity) {
            runOnUiThread {
                statusChecked = false
                refreshAccount(force = true)
            }
        }
    }

    private fun startReauth() {
        BiliLoginHelper.reauthenticate(activity) {
            runOnUiThread {
                statusChecked = false
                refreshAccount(force = true)
            }
        }
    }

    private fun confirmLogout() {
        DialogHelper.createStyledDialog(
            activity,
            AlertDialog.Builder(this)
                .setTitle(LanguageUtils.getString(this, R.string.me_logout))
                .setMessage(LanguageUtils.getString(this, R.string.me_logout_message))
                .setPositiveButton(LanguageUtils.getString(this, R.string.btn_ok)) { _, _ ->
                    SpUtils.saveBiliCookie(this, "")
                    BiliProfileStore.clear()
                    cachedProfile = null
                    statusChecked = true
                    expired = false
                    renderLoggedOut()
                    ToastUtils.show(this, LanguageUtils.getString(this, R.string.me_logout_done))
                }
                .setNegativeButton(LanguageUtils.getString(this, R.string.btn_cancel), null)
        )
    }

    private fun openSettings() {
        (activity as? MainPagerActivity)?.openSettingsPage()
    }

    private fun updateMainSourceLabel() {
        val biliZone = SpUtils.isMainSourceBiliZone(this)
        btnMainSource?.text = LanguageUtils.getString(
            this,
            if (biliZone) R.string.btn_me_main_source_zone else R.string.btn_me_main_source_builtin
        )
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun showMainSourceDialog() {
        val biliZone = SpUtils.isMainSourceBiliZone(this)
        DialogHelper.createStyledDialog(
            activity,
            AlertDialog.Builder(this)
                .setTitle(LanguageUtils.getString(this, R.string.dialog_title_me_main_source))
                .setMessage(
                    LanguageUtils.getString(
                        this,
                        if (biliZone) R.string.dialog_msg_me_main_source_to_builtin
                        else R.string.dialog_msg_me_main_source_to_zone
                    )
                )
                .setPositiveButton(LanguageUtils.getString(this, R.string.btn_ok)) { _, _ ->
                    val target = !biliZone
                    SpUtils.setMainSourceBiliZone(this, target)
                    updateMainSourceLabel()
                    (activity as? MainPagerActivity)?.onMainSourceChanged()
                    ToastUtils.show(
                        this,
                        LanguageUtils.getString(
                            this,
                            if (target) R.string.toast_me_main_source_zone
                            else R.string.toast_me_main_source_builtin
                        )
                    )
                }
                .setNegativeButton(LanguageUtils.getString(this, R.string.btn_cancel), null)
        )
    }

    // ------------------------------------------------------------------
    // 检查更新
    // ------------------------------------------------------------------

    /**
     * 点击「检查更新」：弹出选项弹窗（不是确认弹窗）。
     *
     * 三项各自负责一件事，每项右侧直接显示其**当前状态**，
     * 不必点进去才知道是开还是关：
     * 1. 立即检查更新
     * 2. 接受预发布版更新（显示 已启用 / 未启用）
     * 3. 自动检查更新（显示 已启用 / 未启用）
     *
     * 第 2、3 项点开后再问一次"是否启用/关闭"，确认后回到本弹窗并刷新状态，
     * 方便连续调整两项。
     */
    private fun onCheckUpdateClicked() {
        if (updateBusy) {
            ToastUtils.show(this, LanguageUtils.getString(this, R.string.update_checking))
            return
        }
        showUpdateOptionsDialog()
    }

    /**
     * 展示选项弹窗。可重复调用——二次确认里改完状态后会再弹一次，
     * 让用户看到更新后的「已启用 / 未启用」。
     */
    private fun showUpdateOptionsDialog() {
        if (pageView == null) return
        val fontColor = FontUtils.color(this)
        lateinit var dialogRef: AlertDialog
        val dialog = DialogHelper.createStyledDialog(
            activity,
            AlertDialog.Builder(this)
                .setTitle(LanguageUtils.getString(this, R.string.btn_check_update))
                .setView(
                    DialogHelper.buildOptionRowsView(
                        this,
                        fontColor,
                        listOf(
                            DialogHelper.OptionRow(R.string.update_option_check_now) {
                                dialogRef.dismiss()
                                SpUtils.setLastUpdateCheckAt(this, System.currentTimeMillis())
                                updateCheckStarted = true
                                checkUpdate(showNoUpdateToast = true)
                            },
                            DialogHelper.OptionRow(
                                R.string.update_option_accept_pre_release,
                                if (SpUtils.isAcceptPreReleaseUpdate(this)) R.string.update_state_enabled
                                else R.string.update_state_disabled
                            ) {
                                dialogRef.dismiss()
                                confirmToggle(
                                    titleRes = R.string.update_option_accept_pre_release,
                                    enabled = SpUtils.isAcceptPreReleaseUpdate(this),
                                    enableMsg = R.string.dialog_msg_pre_release_enable,
                                    disableMsg = R.string.dialog_msg_pre_release_disable
                                ) { target ->
                                    SpUtils.setAcceptPreReleaseUpdate(this, target)
                                    ToastUtils.show(
                                        this,
                                        LanguageUtils.getString(
                                            this,
                                            if (target) R.string.toast_pre_release_enabled
                                            else R.string.toast_pre_release_disabled
                                        )
                                    )
                                }
                            },
                            DialogHelper.OptionRow(
                                R.string.update_option_auto_check,
                                if (SpUtils.isAutoCheckUpdateEnabled(this)) R.string.update_state_enabled
                                else R.string.update_state_disabled
                            ) {
                                dialogRef.dismiss()
                                confirmToggle(
                                    titleRes = R.string.update_option_auto_check,
                                    enabled = SpUtils.isAutoCheckUpdateEnabled(this),
                                    enableMsg = R.string.dialog_msg_check_update_enable,
                                    disableMsg = R.string.dialog_msg_check_update_disable
                                ) { target ->
                                    SpUtils.setAutoCheckUpdateEnabled(this, target)
                                    ToastUtils.show(
                                        this,
                                        LanguageUtils.getString(
                                            this,
                                            if (target) R.string.toast_check_update_enabled
                                            else R.string.toast_check_update_disabled
                                        )
                                    )
                                    // 刚打开开关就立刻查一次，否则用户要等到下次"满 3 小时"才可能看到效果
                                    if (target) autoCheckUpdateIfDue(force = true)
                                }
                            }
                        )
                    )
                )
                .setPositiveButton(LanguageUtils.getString(this, R.string.btn_close), null)
        )
        dialogRef = dialog
    }

    /**
     * 二次确认：询问是否启用/关闭某项。
     *
     * 确认后重新弹一次选项弹窗（见 [showUpdateOptionsDialog]），
     * 这样用户能立刻看到状态文字变成「已启用 / 未启用」，也方便接着调另一项。
     *
     * @param enabled 当前状态；决定文案是"是否关闭"还是"是否启用"
     */
    private fun confirmToggle(
        titleRes: Int,
        enabled: Boolean,
        enableMsg: Int,
        disableMsg: Int,
        onToggle: (Boolean) -> Unit
    ) {
        DialogHelper.createStyledDialog(
            activity,
            AlertDialog.Builder(this)
                .setTitle(LanguageUtils.getString(this, titleRes))
                .setMessage(LanguageUtils.getString(this, if (enabled) disableMsg else enableMsg))
                .setPositiveButton(LanguageUtils.getString(this, R.string.btn_ok)) { _, _ ->
                    onToggle(!enabled)
                    showUpdateOptionsDialog()
                }
                .setNegativeButton(LanguageUtils.getString(this, R.string.btn_cancel)) { _, _ ->
                    // 取消也回到选项弹窗，别让用户从头再点一次
                    showUpdateOptionsDialog()
                }
        )
    }

    /**
     * 启动时按 3 小时间隔检查更新。
     *
     * @param force 忽略时间间隔（刚打开开关时用）
     *
     * 记账时间点在**发起请求之前**：否则网络失败时时间戳不前进，
     * 每次进页面都会重新打 GitHub API，反而更容易被限流。
     */
    private fun autoCheckUpdateIfDue(force: Boolean = false) {
        if (!SpUtils.isAutoCheckUpdateEnabled(this)) return
        if (updateCheckStarted && !force) return
        if (updateBusy) return
        val last = SpUtils.getLastUpdateCheckAt(this)
        if (!force && System.currentTimeMillis() - last < UpdateChecker.CHECK_INTERVAL_MS) return

        updateCheckStarted = true
        SpUtils.setLastUpdateCheckAt(this, System.currentTimeMillis())
        checkUpdate(showNoUpdateToast = false)
    }

    /**
     * 查询并提示更新。
     *
     * @param showNoUpdateToast 手动检查时给"已是最新"的正反馈；自动检查时静默，
     *   否则每次启动都可能弹一条没有信息量的 toast。
     */
    private fun checkUpdate(showNoUpdateToast: Boolean) {
        if (updateBusy) return
        updateBusy = true
        val current = UpdateChecker.currentVersionName(this)
        // 用户显式开启「接受预发布版更新」后，app_Pre-release-* 才会参与比对
        val includePreRelease = SpUtils.isAcceptPreReleaseUpdate(this)

        AppExecutors.io.execute {
            val result = runCatching {
                UpdateChecker.fetchLatest(current, includePreRelease)
            }
            runOnUiThread {
                if (pageView == null) return@runOnUiThread
                updateBusy = false
                result.onSuccess { update ->
                    if (update == null) {
                        if (showNoUpdateToast) {
                            ToastUtils.show(
                                this,
                                LanguageUtils.getString(this, R.string.update_none)
                            )
                        }
                    } else {
                        showUpdateFoundDialog(update, current)
                    }
                }.onFailure { e ->
                    AppLog.d(TAG, "检查更新失败: ${e.message}")
                    if (showNoUpdateToast) {
                        ToastUtils.show(
                            this,
                            LanguageUtils.getString(this, R.string.update_failed)
                        )
                    }
                }
            }
        }
    }

    private fun showUpdateFoundDialog(update: UpdateChecker.Update, current: String) {
        DialogHelper.createStyledDialog(
            activity,
            AlertDialog.Builder(this)
                .setTitle(LanguageUtils.getString(this, R.string.dialog_title_update_found))
                .setMessage(
                    LanguageUtils.getString(
                        this,
                        R.string.dialog_msg_update_found,
                        update.stamp,
                        current.ifEmpty { "-" }
                    )
                )
                .setPositiveButton(LanguageUtils.getString(this, R.string.btn_update_download_install)) { _, _ ->
                    downloadAndInstall(update)
                }
                .setNegativeButton(LanguageUtils.getString(this, R.string.btn_cancel), null)
        )
    }

    /** 下载（从链接池测速选出最快的一条）→ 有安装权限就装，没有就引导授权，回来再装。 */
    private fun downloadAndInstall(update: UpdateChecker.Update) {
        if (updateBusy) return
        updateBusy = true
        ToastUtils.show(this, LanguageUtils.getString(this, R.string.update_downloading))

        val notifyKey = "update-${update.stamp}"
        val notifyId = DownloadNotifier.notifyId(notifyKey)
        val title = LanguageUtils.getString(this, R.string.update_downloading)
        val appName = getString(R.string.download_channel)
        DownloadNotifier.ensureChannel(this)
        DownloadService.begin(this)
        DownloadNotifier.showProgress(this, notifyId, title, appName, 0)
        var lastPercent = 0
        var lastEmitAt = 0L

        AppExecutors.io.execute {
            val result = runCatching {
                UpdateChecker.download(update) { raw ->
                    val pct = if (raw < 0) -1 else raw
                    val now = System.currentTimeMillis()
                    if (pct >= 0 && DownloadProgress.shouldEmit(pct, lastPercent, now, lastEmitAt)) {
                        lastPercent = pct
                        lastEmitAt = now
                        DownloadNotifier.showProgress(this, notifyId, title, "$appName $pct%", pct)
                    }
                }
            }
            if (result.isSuccess) {
                DownloadNotifier.finish(
                    this,
                    notifyKey,
                    LanguageUtils.getString(this, R.string.download_complete),
                    LanguageUtils.getString(this, R.string.update_download_complete)
                )
            } else {
                DownloadNotifier.cancel(this, notifyId)
            }
            DownloadService.end(this)
            runOnUiThread {
                if (pageView == null) return@runOnUiThread
                updateBusy = false
                result.onSuccess { apk ->
                    pendingApk = apk
                    // 新下载的包要重新走一次授权引导（上一轮用户点过取消不影响这一轮）
                    installPromptShown = false
                    continueInstall()
                }.onFailure { e ->
                    AppLog.d(TAG, "下载更新失败: ${e.message}")
                    ToastUtils.show(
                        this,
                        LanguageUtils.getString(this, R.string.update_download_failed)
                    )
                }
            }
        }
    }

    /**
     * 有安装权限就直接拉起安装器；没有就弹窗引导去设置。
     *
     * 从设置页返回本页时 [onResume] 会再次调用它，所以用户授权完不必再点一次。
     */
    private fun continueInstall() {
        val apk = pendingApk ?: return
        if (ApkInstaller.canInstall(this)) {
            val ok = ApkInstaller.install(this, apk)
            if (ok) {
                pendingApk = null
            } else {
                ToastUtils.show(
                    this,
                    LanguageUtils.getString(this, R.string.update_install_failed)
                )
            }
            return
        }
        DialogHelper.createStyledDialog(
            activity,
            AlertDialog.Builder(this)
                .setTitle(LanguageUtils.getString(this, R.string.dialog_title_install_permission))
                .setMessage(LanguageUtils.getString(this, R.string.dialog_msg_install_permission))
                .setPositiveButton(LanguageUtils.getString(this, R.string.perm_go_settings)) { _, _ ->
                    ApkInstaller.openInstallSettings(this)
                }
                .setNegativeButton(LanguageUtils.getString(this, R.string.btn_cancel)) { _, _ ->
                    // 用户明确拒绝：记下来，别在每次 resume 时重弹同一个对话框
                    installPromptShown = true
                }
        )
    }

    private fun applyCardGlass() {
        val host = activity as? MainPagerActivity ?: return
        val enabled = SpUtils.getLiquidGlassCardsEnabled(this) && LiquidGlassLayout.isAvailable()
        applyCardsGlass(
            host = host,
            ids = CARD_IDS,
            overlay = rootView,
            enabled = enabled,
            findCard = { id -> findViewById<LiquidGlassLayout>(id) }
        )
    }
}
