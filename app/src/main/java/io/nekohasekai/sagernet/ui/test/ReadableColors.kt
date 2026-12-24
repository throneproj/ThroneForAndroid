package io.nekohasekai.sagernet.ui.test

import android.content.Context
import android.graphics.Color
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import io.nekohasekai.sagernet.database.ProxyEntity
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** ThemeManager.cpp's contrast repair: WCAG luminance and ratio, and the lightness walk that keeps hue and saturation. */
internal object ReadableColors {

    /** The ratio text needs. */
    const val TEXT = 4.5

    /** The ratio bars, swatches and badges need. */
    const val GRAPHIC = 3.0

    private const val STEP = 10f / 255f
    private const val MAX_STEPS = 24

    fun relLuminance(@ColorInt color: Int): Double {
        fun channel(value: Int): Double {
            val v = value / 255.0
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) + 0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }

    fun contrastRatio(@ColorInt a: Int, @ColorInt b: Int): Double {
        val la = relLuminance(a)
        val lb = relLuminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    /** [keep] of [from], the rest [to]; opaque. */
    @ColorInt
    fun blendToward(@ColorInt from: Int, @ColorInt to: Int, keep: Float): Int =
        ColorUtils.setAlphaComponent(ColorUtils.blendARGB(to, from, keep), 0xFF)

    /** Walks [color]'s HSL lightness away from [background] until [target] is met, at most 24 steps of 10/255. */
    @ColorInt
    fun separate(@ColorInt color: Int, @ColorInt background: Int, target: Double): Int {
        val step = if (relLuminance(background) > 0.5) -STEP else STEP
        val hsl = FloatArray(3)
        var c = color
        repeat(MAX_STEPS) {
            if (contrastRatio(c, background) >= target) return c
            ColorUtils.colorToHSL(c, hsl)
            val next = (hsl[2] + step).coerceIn(0f, 1f)
            if (next == hsl[2]) return c
            hsl[2] = next
            c = ColorUtils.setAlphaComponent(ColorUtils.HSLToColor(hsl), Color.alpha(color))
        }
        return c
    }
}

/**
 * ThemeManager's RowTextColors: the semantic colours of latency results, each walked to one ratio against every
 * background they are drawn on in turn (readableOn). Resolve once per screen, not per bind.
 */
internal class LatencyColors private constructor(
    @ColorInt val success: Int,
    @ColorInt val warning: Int,
    @ColorInt val danger: Int,
    @ColorInt val muted: Int,
    @ColorInt val info: Int,
) {

    /** ProfilesTableModel latencyColor: failed and inconclusive are muted; 0 (no colour) while untested. */
    @ColorInt
    fun of(latency: Int): Int = when {
        latency == ProxyEntity.LATENCY_CONNECT_ONLY -> info
        latency == ProxyEntity.LATENCY_STALLED -> danger
        latency < 0 -> muted
        latency == 0 -> 0
        latency <= 100 -> success
        latency <= 300 -> warning
        else -> danger
    }

    companion object {
        @ColorInt private const val SUCCESS = 0xFF2E7D32.toInt()
        @ColorInt private const val WARNING = 0xFFE09B1A.toInt()
        @ColorInt private const val DANGER = 0xFFC62828.toInt()
        @ColorInt private const val INFO = 0xFF3299FF.toInt()
        private const val MUTED_KEEP = 0.62f

        /** Text on each of [backgrounds] (opaque); the first is the surface the muted colour is mixed toward. */
        fun text(context: Context, @ColorInt vararg backgrounds: Int) =
            resolve(context, ReadableColors.TEXT, backgrounds)

        /** Bars, swatches and badges on [background] (opaque). */
        fun graphic(context: Context, @ColorInt background: Int) =
            resolve(context, ReadableColors.GRAPHIC, intArrayOf(background))

        private fun resolve(context: Context, target: Double, backgrounds: IntArray): LatencyColors {
            val surface = backgrounds.first()
            val onSurface = ColorUtils.compositeColors(
                TestFormat.themeColor(context, android.R.attr.textColorPrimary, Color.BLACK), surface
            )
            fun walk(@ColorInt base: Int) =
                backgrounds.fold(base) { color, background -> ReadableColors.separate(color, background, target) }
            return LatencyColors(
                success = walk(SUCCESS),
                warning = walk(WARNING),
                danger = walk(DANGER),
                muted = walk(ReadableColors.blendToward(onSurface, surface, MUTED_KEEP)),
                info = walk(INFO),
            )
        }
    }
}
