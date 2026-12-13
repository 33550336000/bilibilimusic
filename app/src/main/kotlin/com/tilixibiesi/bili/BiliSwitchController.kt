package com.tilixibiesi.bili

import com.tilixibiesi.model.BiliVideo

import android.os.Handler
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

import kotlin.math.abs

class BiliSwitchController(
    private val handler: Handler,
    private val container: () -> FrameLayout,
    private val videoView: () -> View,
    private val danmakuView: () -> View?,
    private val neighborProvider: (direction: Int) -> BiliVideo?,
    private val onSwitch: (direction: Int) -> Unit
) {

    companion object {
        private const val COMMIT_RATIO = 0.15f

        private const val EDGE_RESISTANCE = 0.12f

        private const val ANIM_MS = 180L

        private const val SETTLE_TIMEOUT_MS = 1200L
    }

    var previewLayout: FrameLayout? = null
    var previewCover: ImageView? = null
    var previewTitle: TextView? = null
    var previewAuthor: TextView? = null
    var previewInfo: View? = null

    private var direction = 0
    private var offsetY = 0f
    private var committed = false
    private var commitDirection = 0
    private var pendingSettle = false

    private val settleTimeout = Runnable {
        if (pendingSettle) {
            pendingSettle = false
            reset(force = true, animate = false)
        }
    }

    fun attach(
        layout: FrameLayout?,
        cover: ImageView?,
        title: TextView?,
        author: TextView?,
        info: View?
    ) {
        previewLayout = layout
        previewCover = cover
        previewTitle = title
        previewAuthor = author
        previewInfo = info
    }

    fun onDrag(dy: Float) {
        if (committed) return
        val h = container().height
        if (h <= 0) return

        val dir = if (dy > 0) -1 else 1
        if (dir != direction) {
            direction = dir
            showPreview(dir)
        }
        val hasNeighbor = neighborProvider(dir) != null
        offsetY = if (hasNeighbor) dy else dy * EDGE_RESISTANCE
        applyTransform()
    }

    fun onRelease(dy: Float) {
        if (committed) return
        val h = container().height
        val dir = direction
        if (h <= 0 || dir == 0) {
            reset()
            return
        }
        val threshold = h * COMMIT_RATIO
        if (neighborProvider(dir) != null && abs(dy) >= threshold) {
            committed = true
            commitDirection = dir
            offsetY = if (dy > 0) h.toFloat() else -h.toFloat()
            direction = 0
            animateTo(offsetY, dir)
            onSwitch(dir)
            return
        }
        reset()
    }

    fun onCancel() = reset()

    fun onSwitched(firstFrameReady: Boolean = false) {
        if (!committed) {
            reset(force = true, animate = false)
            return
        }
        if (!firstFrameReady) {
            pendingSettle = true
            handler.removeCallbacks(settleTimeout)
            handler.postDelayed(settleTimeout, SETTLE_TIMEOUT_MS)
            return
        }
        pendingSettle = false
        handler.removeCallbacks(settleTimeout)
        reset(force = true, animate = false)
    }

    fun onFirstFrame() {
        if (!pendingSettle) return
        pendingSettle = false
        if (committed) reset(force = true, animate = false)
    }

    fun reset(force: Boolean = false, animate: Boolean = true) {
        if (committed && !force) return

        val dir = if (commitDirection != 0) commitDirection else direction
        val hadPreview = previewLayout?.visibility == View.VISIBLE
        val hadOffset = offsetY != 0f

        offsetY = 0f
        direction = 0
        committed = false
        commitDirection = 0
        pendingSettle = false
        handler.removeCallbacks(settleTimeout)

        if (!hadOffset && !hadPreview) return

        if (!animate) {
            cancelAnims()
            videoView().translationY = 0f
            danmakuView()?.translationY = 0f
            previewLayout?.translationY = 0f
            previewLayout?.visibility = View.GONE
            return
        }
        if (hadPreview) {
            animateTo(0f, dir) {
                if (!committed) previewLayout?.visibility = View.GONE
            }
        } else {
            animateTo(0f, dir)
        }
    }

    fun release() {
        handler.removeCallbacks(settleTimeout)
        pendingSettle = false
        committed = false
        direction = 0
        commitDirection = 0
        offsetY = 0f
        cancelAnims()
        // 必须把位移复位：退出全屏（close）走的是这里，如果这里只管预览层，
        // 上滑切歌到一半退出全屏后，TextureView 会停留在半屏偏移的位置，
        // 下次打开视频画面就错位了。旧实现在 close() 里手工复位过这三处。
        videoView().translationY = 0f
        danmakuView()?.translationY = 0f
        previewLayout?.translationY = 0f
        previewLayout?.visibility = View.GONE
    }

    private fun showPreview(dir: Int) {
        val video = neighborProvider(dir)
        if (video == null) {
            previewLayout?.visibility = View.GONE
            return
        }
        val preview = previewLayout ?: return
        preview.visibility = View.VISIBLE
        previewTitle?.text = video.title
        previewAuthor?.text = video.author
        previewCover?.let { BiliCoverLoader.load(it, video.coverUrl) }
        val params = previewInfo?.layoutParams as? FrameLayout.LayoutParams
        if (params != null) {
            params.gravity = if (dir > 0) Gravity.BOTTOM else Gravity.TOP
            previewInfo?.layoutParams = params
        }
    }

    private fun animateTo(targetY: Float, dir: Int = 0, onEnd: (() -> Unit)? = null) {
        val previewTarget = previewOffsetFor(targetY, dir)
        videoView().animate()
            .translationY(targetY)
            .setDuration(ANIM_MS)
            .withEndAction { onEnd?.invoke() }
            .start()
        danmakuView()?.animate()
            ?.translationY(targetY)
            ?.setDuration(ANIM_MS)
            ?.start()
        previewLayout?.animate()
            ?.translationY(previewTarget)
            ?.setDuration(ANIM_MS)
            ?.start()
    }

    private fun applyTransform() {
        cancelAnims()
        videoView().translationY = offsetY
        danmakuView()?.translationY = offsetY
        previewLayout?.translationY = previewOffsetFor(offsetY)
    }

    private fun previewOffsetFor(offsetY: Float, dir: Int = 0): Float {
        val h = container().height.toFloat()
        if (h <= 0) return 0f
        val d = if (dir != 0) dir else if (offsetY < 0) 1 else -1
        return if (d > 0) h + offsetY else -h + offsetY
    }

    private fun cancelAnims() {
        videoView().animate().cancel()
        danmakuView()?.animate()?.cancel()
        previewLayout?.animate()?.cancel()
    }
}
