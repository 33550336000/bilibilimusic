package com.tilixibiesi.ui.widget

import com.tilixibiesi.R

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView

/**
 * 把「直接画在玻璃上」的文字/图标颜色按背景明暗做映射。
 *
 * 只处理**没有不透明底色**的控件：
 * - 有实色背景的按钮、输入框、胶囊（[hasSolidBackground]）保持原样，避免黑字白底被翻成白字白底；
 * - Ripple 的 mask 层不算实色，否则所有 `selectableItemBackground` 按钮都会被误判成实底；
 * - 没有显式 tint 的 ImageView（专辑封面等）保持原样，避免把封面染白；
 * - 每次映射都记住「原始色 + 上次写入的映射色」。如果外部代码（例如用户字体色设置、
 *   悬浮标签的状态切换）把颜色改成了别的值，就把它当成新的原始色重新映射，
 *   而不是拿最初缓存的旧颜色覆盖回去。
 *
 * 亮背景 → 深色文字；暗背景 → 浅色文字。状态色（错误红、成功绿、强调蓝）只做明度校正，
 * 保持色相：暗底时提亮，亮底时压暗，保证可读性。
 */
object GlassContentTint {

    private const val LIGHT_TEXT = 0xFFF5F7FA.toInt()
    private const val DARK_TEXT = 0xFF16181D.toInt()

    // View 只有 getTag()/getTag(int) 与 setTag(Object)/setTag(int, Object)，
    // 没有字符串 key 的重载；原色/映射色必须用资源 id 作 tag key。
    private val TAG_TEXT_ORIG = R.id.glass_tint_text_orig
    private val TAG_TEXT_MAPPED = R.id.glass_tint_text_mapped
    private val TAG_HINT_ORIG = R.id.glass_tint_hint_orig
    private val TAG_HINT_MAPPED = R.id.glass_tint_hint_mapped
    private val TAG_ICON_ORIG = R.id.glass_tint_icon_orig
    private val TAG_ICON_MAPPED = R.id.glass_tint_icon_mapped

    /** 亮度阈值：低于它按暗背景处理（文字用浅色）。 */
    const val DARK_LUMA_THRESHOLD = 0.48f

    fun apply(root: View, luma: Float) {
        val dark = luma < DARK_LUMA_THRESHOLD
        tintView(root, root, dark)
    }

    /** 关闭自适应时把被映射过的颜色恢复成原始色。 */
    fun reset(root: View) {
        resetView(root, root)
    }

    private fun resetView(root: View, view: View) {
        if (view is LiquidGlassLayout && view !== root) return
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) resetView(root, view.getChildAt(i))
        }
        if (view is TextView) {
            restoreColor(
                view.currentTextColor,
                view.getTag(TAG_TEXT_ORIG) as? Int,
                view.getTag(TAG_TEXT_MAPPED) as? Int
            )?.let { if (view.currentTextColor != it) view.setTextColor(it) }
            restoreColor(
                view.currentHintTextColor,
                view.getTag(TAG_HINT_ORIG) as? Int,
                view.getTag(TAG_HINT_MAPPED) as? Int
            )?.let { if (view.currentHintTextColor != it) view.setHintTextColor(it) }
            view.setTag(TAG_TEXT_ORIG, null)
            view.setTag(TAG_TEXT_MAPPED, null)
            view.setTag(TAG_HINT_ORIG, null)
            view.setTag(TAG_HINT_MAPPED, null)
        }
        if (view is ImageView) {
            val current = view.imageTintList?.defaultColor
            val orig = view.getTag(TAG_ICON_ORIG) as? Int
            val mapped = view.getTag(TAG_ICON_MAPPED) as? Int
            if (current != null && orig != null && (mapped == null || current == mapped)) {
                view.imageTintList = ColorStateList.valueOf(orig)
            }
            view.setTag(TAG_ICON_ORIG, null)
            view.setTag(TAG_ICON_MAPPED, null)
        }
    }

    private fun restoreColor(current: Int, orig: Int?, mapped: Int?): Int? {
        if (orig == null) return null
        return if (mapped == null || current == mapped) orig else null
    }

    private fun tintView(root: View, view: View, dark: Boolean) {
        // 嵌套玻璃自己会处理自己的子 View，这里跳过整棵子树，避免同一控件被映射两次。
        if (view is LiquidGlassLayout && view !== root) return
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) tintView(root, view.getChildAt(i), dark)
        }

        val solid = hasSolidBackground(view)
        if (view is TextView && !solid) {
            val current = view.currentTextColor
            val orig = resolveOriginal(
                current,
                view.getTag(TAG_TEXT_ORIG) as? Int,
                view.getTag(TAG_TEXT_MAPPED) as? Int
            )
            val mapped = tintColor(orig, dark)
            if (current != mapped) view.setTextColor(mapped)
            view.setTag(TAG_TEXT_ORIG, orig)
            view.setTag(TAG_TEXT_MAPPED, mapped)
        }
        if (view is EditText && !solid) {
            val current = view.currentHintTextColor
            val orig = resolveOriginal(
                current,
                view.getTag(TAG_HINT_ORIG) as? Int,
                view.getTag(TAG_HINT_MAPPED) as? Int
            )
            val mapped = tintColor(orig, dark)
            if (current != mapped) view.setHintTextColor(mapped)
            view.setTag(TAG_HINT_ORIG, orig)
            view.setTag(TAG_HINT_MAPPED, mapped)
        }
        if (view is ImageView && !solid) {
            val tintList = view.imageTintList ?: return
            val current = tintList.defaultColor
            val orig = resolveOriginal(
                current,
                view.getTag(TAG_ICON_ORIG) as? Int,
                view.getTag(TAG_ICON_MAPPED) as? Int
            )
            val mapped = tintColor(orig, dark)
            if (current != mapped) view.imageTintList = ColorStateList.valueOf(mapped)
            view.setTag(TAG_ICON_ORIG, orig)
            view.setTag(TAG_ICON_MAPPED, mapped)
        }
    }

    private fun resolveOriginal(current: Int, storedOrig: Int?, storedMapped: Int?): Int =
        when {
            storedOrig == null -> current
            storedMapped != null && current != storedMapped -> current
            else -> storedOrig
        }

    /**
     * 颜色映射：保留色相与 alpha，只调明度到目标方向。
     *
     * - 纯中性色（黑/白/灰）→ 直接用对应的深/浅色，保留原 alpha；
     * - 有彩色 → 暗背景提亮、亮背景压暗，保持可辨识的色相。
     */
    fun tintColor(color: Int, dark: Boolean): Int {
        val alpha = Color.alpha(color)
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val sat = if (max <= 0f) 0f else (max - min) / max
        if (sat < 0.08f) {
            val target = if (dark) LIGHT_TEXT else DARK_TEXT
            return Color.argb(alpha, Color.red(target), Color.green(target), Color.blue(target))
        }
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[2] = if (dark) hsv[2].coerceAtLeast(0.78f) else hsv[2].coerceAtMost(0.72f)
        hsv[1] = if (dark) hsv[1].coerceAtMost(0.78f) else hsv[1].coerceAtLeast(0.50f)
        val mapped = Color.HSVToColor(hsv)
        return Color.argb(alpha, Color.red(mapped), Color.green(mapped), Color.blue(mapped))
    }

    /** 判断 View 是否有不透明实色底：有则不该翻转其文字颜色。 */
    private fun hasSolidBackground(view: View): Boolean {
        val bg = view.background ?: return false
        return backgroundIsOpaque(bg, 0)
    }

    private fun backgroundIsOpaque(drawable: Drawable?, depth: Int): Boolean {
        if (drawable == null || depth > 6) return false
        if (drawable is ColorDrawable) {
            return Color.alpha(drawable.color) >= 200
        }
        if (drawable is GradientDrawable) {
            // GradientDrawable.getColor() 是 API 24+；低版本没有可靠的纯色读取方式，
            // 按"非实色"处理，保持原先 runCatching 失败时返回 false 的行为。
            if (Build.VERSION.SDK_INT < 24) return false
            val solid = runCatching { drawable.color }.getOrNull() ?: return false
            return Color.alpha(solid.defaultColor) >= 200
        }
        if (drawable is RippleDrawable) {
            // Ripple 的 mask 层是纯白遮罩，不是可见底色，必须跳过；
            // 否则所有带 selectableItemBackground 的控件都会被误判成实底。
            for (i in 0 until drawable.numberOfLayers) {
                if (drawable.getId(i) == android.R.id.mask) continue
                if (backgroundIsOpaque(drawable.getDrawable(i), depth + 1)) return true
            }
            return false
        }
        if (drawable is LayerDrawable) {
            for (i in 0 until drawable.numberOfLayers) {
                if (backgroundIsOpaque(drawable.getDrawable(i), depth + 1)) return true
            }
            return false
        }
        if (drawable is StateListDrawable) {
            val current = drawable.current
            return backgroundIsOpaque(current, depth + 1)
        }
        if (drawable is InsetDrawable) {
            return backgroundIsOpaque(drawable.drawable, depth + 1)
        }
        return false
    }
}
