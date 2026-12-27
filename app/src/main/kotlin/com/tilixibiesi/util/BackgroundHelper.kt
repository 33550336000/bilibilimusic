package com.tilixibiesi.util
import com.tilixibiesi.R
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import com.tilixibiesi.ui.widget.LiquidGlassLayout

import java.io.File
import java.lang.ref.WeakReference
import java.util.WeakHashMap

object BackgroundHelper {
    private const val TAG_BG_VIDEO = "bg_video"

    private const val BG_SAMPLE = 1

    private val activeRoots = WeakHashMap<View, Boolean>()

    private var cacheKey: String? = null
    private var cacheRef: WeakReference<Bitmap>? = null

    fun setActive(rootView: View, isActive: Boolean) {
        activeRoots[rootView] = isActive
        val video = (rootView as? ViewGroup)?.findViewWithTag<View>(TAG_BG_VIDEO)
        (video as? BackgroundVideoView)?.isActive = isActive
    }

    fun release(rootView: View) {
        activeRoots.remove(rootView)
        val video = (rootView as? ViewGroup)?.findViewWithTag<View>(TAG_BG_VIDEO) ?: return
        (video as? BackgroundVideoView)?.release()
        rootView.removeView(video)
    }

    /**
     * 按当前屏幕方向取默认背景路径：优先对应方向的背景，未单独设置时回落到旧的单张默认背景。
     */
    fun resolveDefaultBackgroundPath(context: Context, landscape: Boolean): String {
        val dir = AppPaths.defaultBackgroundDir()
        if (!dir.isDirectory) return ""
        val primaryName = if (landscape) SpUtils.getDefaultBackgroundLandscapePath(context)
        else SpUtils.getDefaultBackgroundPortraitPath(context)
        val primaryPrefix = if (landscape) AppPaths.DEFAULT_BG_LANDSCAPE_PREFIX else AppPaths.DEFAULT_BG_PORTRAIT_PREFIX
        val primary = findBackgroundFile(dir, primaryName, primaryPrefix)
        val legacy = findBackgroundFile(dir, SpUtils.getDefaultBackgroundPath(context), AppPaths.DEFAULT_BG_LEGACY_PREFIX)
        return (primary ?: legacy)?.absolutePath ?: ""
    }

    /**
     * 把某个方向的背景复制到另一个方向，返回新文件名；来源不存在时返回 null。
     * 目标方向的偏好在这里一并保存，调用方只需刷新界面。
     */
    fun unifyDefaultBackground(context: Context, usePortraitForBoth: Boolean): String? {
        val sourcePath = resolveDefaultBackgroundPath(context, landscape = !usePortraitForBoth)
        val sourceFile = sourcePath.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.isFile }
            ?: return null
        val targetPrefix = if (usePortraitForBoth) AppPaths.DEFAULT_BG_LANDSCAPE_PREFIX
        else AppPaths.DEFAULT_BG_PORTRAIT_PREFIX
        val newName = SettingsStore.copyDefaultBackgroundFile(context, sourceFile, targetPrefix)
            ?: return null
        if (usePortraitForBoth) SpUtils.saveDefaultBackgroundLandscapePath(context, newName)
        else SpUtils.saveDefaultBackgroundPortraitPath(context, newName)
        return newName
    }

    private fun findBackgroundFile(dir: File, preferredName: String, prefix: String): File? {
        if (preferredName.isNotEmpty()) {
            val preferred = File(dir, preferredName)
            if (preferred.isFile) return preferred
        }
        return dir.listFiles()?.firstOrNull { it.isFile && (it.name == prefix || it.name.startsWith("$prefix.")) }
    }

    /** 配置变更回调里的方向 → 横屏标记；未指定方向时返回 null，交给窗口实际尺寸判断。 */
    fun isLandscapeFromOrientation(orientation: Int): Boolean? = when (orientation) {
        Configuration.ORIENTATION_LANDSCAPE -> true
        Configuration.ORIENTATION_PORTRAIT -> false
        else -> null
    }

    private fun isLandscape(context: Context): Boolean {
        // BaseActivity 的 LocalizedResources 只捕获创建时的 configuration，旋转后可能过期；
        // 窗口的实际宽高才是当前方向。currentWindowMetrics 是 API 30+；低版本退回
        // DisplayMetrics（应用级 resources 的宽高同样反映当前方向）。
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= 30 && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() > bounds.height()
        }
        val cfg = context.applicationContext.resources.configuration
        if (cfg.orientation == Configuration.ORIENTATION_LANDSCAPE) return true
        if (cfg.orientation == Configuration.ORIENTATION_PORTRAIT) return false
        val dm = context.resources.displayMetrics
        return dm.widthPixels > dm.heightPixels
    }

    fun applyBackground(
        context: Context,
        rootView: View,
        alphaPercent: Int,
        landscape: Boolean? = null
    ) {
        val existing = (rootView as? ViewGroup)
            ?.findViewWithTag<View>(TAG_BG_VIDEO) as? BackgroundVideoView

        // 背景图只按"当前存储根下的 default_bg 目录"解析，不直接信任设置里存的值：
        // 存储根可以被用户搬走，任何缓存下来的绝对路径都会随之失效。
        val finalBgPath = resolveDefaultBackgroundPath(context, landscape ?: isLandscape(context))

        if (finalBgPath.isEmpty() || !File(finalBgPath).exists() || !isVideoFile(finalBgPath)) {
            removeExisting(rootView, existing)
            if (applyStillBackground(context, rootView, finalBgPath, alphaPercent)) {
                LiquidGlassLayout.notifyBackgroundChanged()
            }
            return
        }

        val host = rootView as? FrameLayout
        if (host == null) {
            removeExisting(rootView, existing)
            rootView.background = ColorDrawable(0xFF0B0D12.toInt())
            LiquidGlassLayout.notifyBackgroundChanged()
            return
        }

        host.background = ColorDrawable(0xFF0B0D12.toInt())

        if (existing != null && existing.sourcePath == finalBgPath) {
            if (existing.alpha != alphaPercent / 100f) {
                existing.alpha = alphaPercent / 100f
                LiquidGlassLayout.notifyBackgroundChanged()
            }
            return
        }
        removeExisting(host, existing)

        val videoView = BackgroundVideoView(context).apply {
            tag = TAG_BG_VIDEO
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            alpha = alphaPercent / 100f
            bind(finalBgPath)
            isActive = activeRoots[rootView] == true
        }
        host.addView(videoView, 0)
        LiquidGlassLayout.notifyBackgroundChanged()
    }

    /**
     * 卸下旧的视频背景：先 release 播放/抓帧资源，再从父容器移除。
     * 顺序不能反——release 期间仍需要 view 处于挂载状态；existing 为 null 时什么也不做。
     */
    private fun removeExisting(rootView: View, existing: View?) {
        if (existing == null) return
        (existing as? BackgroundVideoView)?.release()
        // existing 只可能来自 `rootView as? ViewGroup` 的查找结果，此时宿主必为 ViewGroup；
        // 这里显式转换，避免 helper 参数按 View 声明后丢失原调用点的智能转换。
        (rootView as? ViewGroup)?.removeView(existing)
    }

    private fun applyStillBackground(
        context: Context,
        rootView: View,
        path: String,
        alphaPercent: Int
    ): Boolean {
        val bmp = if (path.isEmpty() || !File(path).exists()) null else obtainBackgroundBitmap(path)
        val alpha = (alphaPercent / 100f * 255).toInt().coerceIn(0, 255)
        // 图片背景是静态的：只有图片本身或透明度真的变了才需要让玻璃重采，
        // 避免 onResume / 切屏等重复 applyBackground 白白触发全量软件重绘。
        val previous = rootView.background
        if (previous is BitmapDrawable && previous.bitmap === bmp && previous.alpha == alpha) {
            return false
        }
        if (bmp == null) {
            val fallbackColor = if (Build.VERSION.SDK_INT >= 23) {
                context.getColor(R.color.activity_bg)
            } else {
                @Suppress("DEPRECATION")
                context.resources.getColor(R.color.activity_bg)
            }
            if (previous is ColorDrawable && previous.color == fallbackColor) return false
            rootView.background = ColorDrawable(fallbackColor)
            return true
        }
        val drawable = BitmapDrawable(context.resources, bmp)
        drawable.alpha = alpha
        rootView.background = drawable
        return true
    }

    private fun obtainBackgroundBitmap(path: String): Bitmap? {
        val file = File(path)
        val key = "$path:${file.lastModified()}"

        cacheRef?.get()?.let { cached ->
            if (cacheKey == key && !cached.isRecycled) return cached
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = BG_SAMPLE
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val bmp = BitmapFactory.decodeFile(path, options) ?: return null

        cacheKey = key
        cacheRef = WeakReference(bmp)
        return bmp
    }

    private fun isVideoFile(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in listOf("mp4", "avi", "mkv", "mov", "webm", "3gp", "flv", "wmv")
    }
}
