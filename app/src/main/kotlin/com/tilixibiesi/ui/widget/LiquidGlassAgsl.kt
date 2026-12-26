package com.tilixibiesi.ui.widget

import android.graphics.Path

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * 超椭圆（squircle）轮廓，与 AGSL 里的 `sdSquircle` 对齐。
 *
 * 普通 `addRoundRect` 的曲率在圆角与直边交界处是断开的，玻璃边缘的折射高光
 * 会出现一条明显的"折线"；超椭圆让曲率连续过渡，这是 iOS 26 液态玻璃的
 * 关键观感之一。
 */
internal fun buildSquirclePath(path: Path, w: Float, h: Float, corner: Float) {
    path.reset()
    if (w <= 0f || h <= 0f) return
    val hw = w * 0.5f
    val hh = h * 0.5f
    val r = corner.coerceIn(0f, minOf(hw, hh))
    if (r <= 0.01f) {
        path.addRect(0f, 0f, w, h, Path.Direction.CW)
        return
    }
    val n = 4.5f
    val exp = 2f / n
    val steps = 8
    val lx = hw - (hw - r)      // 左侧圆角圆心 x
    val rx = hw + (hw - r)      // 右侧圆角圆心 x
    val ty = hh - (hh - r)      // 上侧圆角圆心 y
    val by = hh + (hh - r)      // 下侧圆角圆心 y

    fun u(theta: Double) = r * cos(theta).toFloat().coerceAtLeast(0f).pow(exp)
    fun v(theta: Double) = r * sin(theta).toFloat().coerceAtLeast(0f).pow(exp)

    path.moveTo(lx, ty - r)
    path.lineTo(rx, ty - r)
    // 右上角：顶边 → 右边
    for (i in 1..steps) {
        val t = PI * 0.5 * i / steps
        path.lineTo(rx + v(t), ty - u(t))
    }
    path.lineTo(rx + r, by)
    // 右下角：右边 → 底边
    for (i in 1..steps) {
        val t = PI * 0.5 * i / steps
        path.lineTo(rx + u(t), by + v(t))
    }
    path.lineTo(lx, by + r)
    // 左下角：底边 → 左边
    for (i in 1..steps) {
        val t = PI * 0.5 * i / steps
        path.lineTo(lx - v(t), by + u(t))
    }
    path.lineTo(lx - r, ty)
    // 左上角：左边 → 顶边
    for (i in 1..steps) {
        val t = PI * 0.5 * i / steps
        path.lineTo(lx - u(t), ty - v(t))
    }
    path.close()
}

/**
 * 液态玻璃的 AGSL 着色器源码。
 *
 * 从 [LiquidGlassLayout] 抽出的纯常量：uniform 名、`main` 签名与 `sdSquircle`
 * 的几何约定不能改，源码保持逐字节不变（不做 trimIndent/重排缩进），否则可能导致
 * 着色器创建失败并退化到纯色绘制。
 */
internal const val GLASS_AGSL: String = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float2 uOffset;
uniform float uCorner;
uniform float uBevel;
uniform float2 uTilt;
uniform float uPress;
uniform float uAdapt;
uniform float2 uTouch;
uniform float uTouchAmt;

float sdSquircle(float2 p, float2 b, float r) {
    float n = 4.5;
    float2 q = abs(p) - b + r;
    float2 qp = max(q, float2(0.0, 0.0));
    float norm = pow(pow(qp.x, n) + pow(qp.y, n), 1.0 / n);
    return min(max(q.x, q.y), 0.0) + norm - r;
}

float2 clampSample(float2 viewPos) {
    float2 lo = float2(0.5, 0.5) - uOffset;
    float2 hi = uSize + uOffset - float2(0.5, 0.5);
    return clamp(viewPos, lo, hi) + uOffset;
}

half4 main(float2 fragCoord) {
    float2 p = fragCoord - uOffset;
    float2 halfSize = uSize * 0.5;
    float2 center = p - halfSize;
    float r = clamp(uCorner, 0.0, min(halfSize.x, halfSize.y));

    float d = sdSquircle(center, halfSize, r);
    float e = 1.25;
    float2 g = float2(
        sdSquircle(center + float2(e, 0.0), halfSize, r) - d,
        sdSquircle(center + float2(0.0, e), halfSize, r) - d
    );
    float glen = length(g);
    float2 n = glen > 0.000001 ? g / glen : float2(0.0, 0.0);

    float bevel = max(uBevel, 1.0) * mix(1.0, 0.86, uPress);
    float inward = clamp((-d) / bevel, 0.0, 1.0);
    float edge = 1.0 - inward;
    float h = sqrt(max(0.0, 1.0 - edge * edge));

    float3 N = normalize(float3(n * edge * 1.10, h + 0.32));
    float3 I = float3(0.0, 0.0, -1.0);
    float eta = 1.0 / 1.46;
    float cosi = -dot(N, I);
    float k = 1.0 - eta * eta * (1.0 - cosi * cosi);
    float3 T = k < 0.0 ? reflect(I, N) : eta * I + (eta * cosi - sqrt(k)) * N;
    float2 dir = T.xy / max(abs(T.z), 0.25);

    float shrinkBase = bevel * mix(0.050, 0.080, uPress);
    float2 centered = center / float2(max(halfSize.x, 1.0), max(halfSize.y, 1.0));
    float2 shrinkVec = -centered * shrinkBase;

    float strength = bevel * mix(0.28, 0.46, uPress) * edge * edge * edge;
    float2 basePos = p + shrinkVec + dir * strength;
    float disp = strength * mix(0.06, 0.14, uPress);
    half4 sR = uBackdrop.eval(clampSample(basePos + dir * disp));
    half4 sG = uBackdrop.eval(clampSample(basePos));
    half4 sB = uBackdrop.eval(clampSample(basePos - dir * disp));

    float3 fallback = mix(
        float3(0.06, 0.07, 0.09),
        float3(0.93, 0.94, 0.97),
        clamp(uAdapt, 0.0, 1.0)
    );
    float a = clamp(float(sG.a), 0.0, 1.0);
    float3 col = float3(float(sR.r), float(sG.g), float(sB.b)) + (1.0 - a) * fallback;

    half4 m = uBackdrop.eval(clampSample(p - n * (bevel * 1.15) * edge));
    float ma = clamp(float(m.a), 0.0, 1.0);
    float3 echo = float3(float(m.r), float(m.g), float(m.b)) + (1.0 - ma) * fallback;
    col = mix(col, echo, smoothstep(0.78, 1.0, edge) * 0.14);

    float luma = dot(col, float3(0.2126, 0.7152, 0.0722));
    col = luma + (col - luma) * 1.06;
    col = (col - 0.5) * 1.01 + 0.5;

    float darkAmt = 1.0 - smoothstep(0.05, 0.55, uAdapt);
    float lightAmt = smoothstep(0.45, 0.95, uAdapt);
    col = mix(col, col * float3(0.86, 0.88, 0.92), darkAmt * 0.35);
    col = mix(col, col * 0.96 + float3(0.04, 0.04, 0.045), lightAmt * 0.35);

    float film = smoothstep(0.78, 1.0, edge) * mix(0.015, 0.045, clamp(uAdapt, 0.0, 1.0));
    film *= mix(1.0, 1.25, uPress);
    col = mix(col, float3(1.0), clamp(film, 0.0, 1.0));

    float rimW = clamp(1.8 / max(bevel, 1.0), 0.02, 0.16);
    float rim = smoothstep(1.0 - rimW * 2.0, 1.0, edge);
    float fres = pow(1.0 - clamp(dot(N, float3(0.0, 0.0, 1.0)), 0.0, 1.0), 3.0);

    float2 lightDir = normalize(float2(-0.55, -0.83));
    float facing = clamp(dot(n, lightDir), -1.0, 1.0);
    float dirWeight = mix(0.22, 1.0, (facing + 1.0) * 0.5);
    float topBias = mix(0.85, 1.12, 1.0 - clamp(p.y / max(uSize.y, 1.0), 0.0, 1.0));
    float rimScale = mix(1.0, 0.82, clamp(uAdapt, 0.0, 1.0))
        * mix(1.0, 1.25, uPress) * topBias * dirWeight;
    col += float3(fres * 0.085 * rimScale);
    col += float3(rim * 0.15 * rimScale);
    float shadowSide = clamp(-facing, 0.0, 1.0);
    col -= float3(rim * 0.05 * shadowSide * mix(0.35, 1.0, lightAmt));

    float2 hlDefault = float2(
        uSize.x * (0.5 + uTilt.x * 0.28),
        uSize.y * (0.28 + uTilt.y * 0.20)
    );
    float2 hlTouch = float2(uTouch.x * uSize.x, uTouch.y * uSize.y);
    float2 hl = mix(hlDefault, hlTouch, clamp(uTouchAmt, 0.0, 1.0) * 0.85);
    float2 hd = (p - hl) / float2(uSize.x * 0.55, uSize.y * 1.10);
    float highlight = 1.0 - smoothstep(0.0, 0.9, length(hd));
    col += float3(highlight * mix(0.028, 0.050, uTouchAmt));

    float2 td = (p - hlTouch) / float2(
        max(uSize.x * 0.12, 1.0),
        max(uSize.y * 0.12, 1.0)
    );
    float touchCore = (1.0 - smoothstep(0.0, 1.0, length(td))) * uTouchAmt;
    col += float3(touchCore * 0.06);

    float2 c = centered;
    float core = 1.0 - smoothstep(0.0, 1.25, length(c));
    float glowGain = mix(0.06, 0.03, clamp(uAdapt, 0.0, 1.0)) * uPress;
    col += float3(core * glowGain);
    float edgeGlow = smoothstep(0.55, 1.0, edge) * uPress;
    col += float3(edgeGlow * 0.06 * mix(1.0, 0.8, clamp(uAdapt, 0.0, 1.0)));

    float topRim = (1.0 - smoothstep(0.0, 0.045, p.y / max(uSize.y, 1.0)))
        * smoothstep(0.0, 0.30, inward);
    col += float3(topRim * 0.04);

    float2 gp = p * 1.35;
    float grain = fract(sin(dot(gp, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    col += float3(grain * 0.003 * mix(1.0, 0.6, uPress));

    float mask = 1.0 - smoothstep(-1.5, 0.5, d);
    return half4(half3(clamp(col, 0.0, 1.0) * mask), mask);
}
"""
