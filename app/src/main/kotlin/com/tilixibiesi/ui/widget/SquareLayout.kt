package com.tilixibiesi.ui.widget

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 按比例约束子 View 尺寸的容器：最终边长 = `宽 × sizeRatio`，
 * 且不超过 `可用高 × maxHeightFraction`。
 *
 * 用于封面图这类「希望是正方形但要在小屏上自动缩小」的场景。
 * 测量时把宽高两个 MeasureSpec 都强制成同一个 EXACTLY 值，因此子 View 一定是正方形。
 */
class SquareLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var sizeRatio: Float = 1f

    var maxHeightFraction: Float = 1f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availableHeight = MeasureSpec.getSize(heightMeasureSpec)

        var side = (availableWidth * sizeRatio).toInt()
        if (availableHeight > 0) {
            val heightLimit = (availableHeight * maxHeightFraction).toInt()
            if (side > heightLimit) side = heightLimit
        }
        if (side <= 0) side = availableWidth

        val spec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
        super.onMeasure(spec, spec)
    }
}
