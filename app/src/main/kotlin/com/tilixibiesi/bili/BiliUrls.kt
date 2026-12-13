package com.tilixibiesi.bili

/**
 * B 站接口返回的图片/音频地址规整。
 *
 * B 站 CDN 有三种历史遗留写法，散落在搜索结果、播放地址、封面、字幕、歌词等接口里：
 * - `//i0.hdslb.com/...`   协议相对地址，必须补 `https:`
 * - `http://...`           明文地址，统一升级成 https，避免被 Android 9+ 的明文策略拦截
 * - `https://...`          正常地址，原样返回
 *
 * 另外封面地址可能带 `@480w.webp` 这样的缩放后缀，需要能单独取"去掉后缀的原图地址"。
 *
 * 这些规则以前在 6 个文件里各写了一遍，改一处容易漏掉其余几处，因此集中到这里。
 */
internal object BiliUrls {

    /** 补全协议并升级到 https；空串原样返回。 */
    fun normalize(url: String): String = when {
        url.isEmpty() -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("http://") -> "https://" + url.removePrefix("http://")
        else -> url
    }

    /** 空串返回 null，便于直接给 `String?` 字段赋值。 */
    fun normalizeOrNull(url: String?): String? =
        if (url.isNullOrEmpty()) null else normalize(url)

    /** 去掉 `@480w.webp` 之类的缩放后缀，得到原图地址。 */
    fun stripScaleSuffix(url: String): String = scaleSuffixStart(url)?.let { url.substring(0, it) } ?: url

    /** 是否已经带缩放后缀。 */
    fun hasScaleSuffix(url: String): Boolean = scaleSuffixStart(url) != null

    /** 返回 `@` 起点下标；不构成缩放后缀时返回 null。 */
    private fun scaleSuffixStart(url: String): Int? {
        val at = url.lastIndexOf('@')
        // `@` 不能出现在域名或路径里，否则说明它是路径的一部分而不是后缀
        if (at <= 0 || at < url.lastIndexOf('/')) return null
        val suffix = url.substring(at + 1)
        return if (suffix.isNotEmpty() && SCALE_SUFFIX.matches(suffix)) at else null
    }

    /**
     * B 站 CDN 的缩放后缀形态（都在 `@` 之后）：
     *
     * ```
     * @480w                     只限宽
     * @480w_480h                限宽+限高
     * @976w_976h_1e_1c.webp     再加上质量与裁剪段，是封面接口最常见的形态
     * @1e_1c                    只有质量/裁剪段
     * @.webp                    只换格式
     * ```
     *
     * 匹配规则刻意**宽松**：每个 `_` 分隔段都接受"数字+单位字母"。漏判的代价是给
     * 已经带后缀的地址再拼一次（`..._1e_1c.webp@320w.webp`，CDN 直接 404、封面永远
     * 出不来）；误判的代价只是少加一个缩放参数、走原图，功能仍然正常。
     */
    private val SCALE_SUFFIX = Regex(
        "^(?:\\d+[a-z]+(?:_\\d+[a-z]+)*)?(?:\\.(?:webp|avif|jpg|jpeg|png|gif))?$",
        RegexOption.IGNORE_CASE
    )
}
