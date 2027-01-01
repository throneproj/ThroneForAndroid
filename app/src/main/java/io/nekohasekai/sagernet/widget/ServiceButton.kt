package io.nekohasekai.sagernet.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.util.AttributeSet
import android.view.PointerIcon
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.LinearInterpolator
import android.widget.Button
import androidx.annotation.ColorInt
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.animation.PathInterpolatorCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.ktx.dp2pxf
import io.nekohasekai.sagernet.ktx.getColorAttr
import kotlin.math.roundToInt

/**
 * The start button: a ring round a disc with a play triangle that turns into a stop square, all in the state's colour.
 * The ring is faint at rest, full while the connection is up, and an arc goes round it while it starts or stops.
 */
class ServiceButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private companion object {
        const val CHANGE_MS = 320L
        const val LAP_MS = 1100L
        const val ARC = 110f
        val EASE = PathInterpolatorCompat.create(0.65f, 0f, 0.35f, 1f)

        /** The corners of the triangle and of the square, in the same order, in units of the glyph's half size. */
        val PLAY = floatArrayOf(-0.68f, -0.95f, 1.02f, 0f, 1.02f, 0f, -0.68f, 0.95f)
        val STOP = floatArrayOf(-0.8f, -0.8f, 0.8f, -0.8f, 0.8f, 0.8f, -0.8f, 0.8f)
    }

    /** What is drawn: [sweep] degrees of the ring in [ring], the glyph [square] of the way to the stop square. */
    private class Look(var square: Float, var sweep: Float, @ColorInt var ring: Int, @ColorInt var glyph: Int)

    private val ink = context.getColorAttr(R.attr.onBarColor)
    private val play = context.getColorAttr(R.attr.barTintGreen)
    private val toned = context.getColorAttr(R.attr.barTintBlue) != ink
    private val on = if (toned) ContextCompat.getColor(context, R.color.light_on) else ink
    private val working = if (toned) ContextCompat.getColor(context, R.color.light_working) else ink

    private val radius = dp2pxf(25)
    private val half = dp2pxf(9)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp2pxf(2)
    }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    private var look = lookOf(BaseService.State.Idle)
    private var turning = false
    private var angle = 0f
    private var change: ValueAnimator? = null
    private var onScreen = false
    private var shrunk = false
    private val spin = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = LAP_MS
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            angle = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        isFocusable = true
        // onDraw shows the focus as a ring.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) defaultFocusHighlightEnabled = false
        isClickable = true
    }

    private fun lookOf(state: BaseService.State): Look {
        fun faded(@ColorInt color: Int) = ColorUtils.setAlphaComponent(color, 115)
        return when (state) {
            BaseService.State.Connected -> Look(1f, 360f, on, on)
            BaseService.State.Connecting -> Look(1f, ARC, working, if (state.canStop) working else faded(working))
            BaseService.State.Stopping -> Look(1f, ARC, working, faded(working))
            BaseService.State.Stopped -> Look(0f, 0f, on, play)
            BaseService.State.Idle -> Look(0f, 0f, on, faded(play))
        }
    }

    fun changeState(state: BaseService.State, animate: Boolean) {
        val from = look
        val to = lookOf(state)
        turning = to.sweep == ARC
        change?.cancel()
        // An arc that opens takes the new colour at once; one that closes keeps its colour, so nothing flashes.
        val ringFrom = if (from.sweep == 0f) to.ring else from.ring
        val ringTo = if (to.sweep == 0f) from.ring else to.ring
        if (animate && isLaidOut) {
            change = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CHANGE_MS
                interpolator = EASE
                addUpdateListener {
                    val t = it.animatedFraction
                    look = Look(
                        from.square + (to.square - from.square) * t,
                        from.sweep + (to.sweep - from.sweep) * t,
                        ColorUtils.blendARGB(ringFrom, ringTo, t),
                        ColorUtils.blendARGB(from.glyph, to.glyph, t),
                    )
                    invalidate()
                }
                start()
            }
        } else {
            look = to
            invalidate()
        }
        updateSpin()

        val description = context.getText(if (state.canStop) R.string.disconnect else R.string.connect)
        contentDescription = description
        TooltipCompat.setTooltipText(this, description)
        isEnabled = state.canStop || state == BaseService.State.Stopped
        pointerIcon = PointerIcon.getSystemIcon(context, if (isEnabled) PointerIcon.TYPE_HAND else PointerIcon.TYPE_WAIT)
    }

    private fun updateSpin() {
        if (turning && onScreen) {
            if (!spin.isStarted) spin.start()
        } else if (spin.isStarted) {
            spin.cancel()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        onScreen = isVisible
        updateSpin()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        onScreen = false
        spin.cancel()
        change?.end()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (isPressed != shrunk) {
            shrunk = isPressed
            val scale = if (shrunk) 0.93f else 1f
            animate().scaleX(scale).scaleY(scale).setDuration(if (shrunk) 110 else 160).start()
        }
        invalidate()
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Button::class.java.name
    }

    @ColorInt
    private fun Int.faint(part: Float) = ColorUtils.setAlphaComponent(this, (Color.alpha(this) * part).roundToInt())

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val x = width / 2f
        val y = height / 2f
        val look = look
        disc.color = look.glyph.faint(0.16f)
        canvas.drawCircle(x, y, radius - dp2pxf(5), disc)

        stroke.strokeWidth = dp2pxf(4)
        if (look.sweep < 360f) {
            stroke.color = look.glyph.faint(0.4f)
            canvas.drawCircle(x, y, radius, stroke)
        }
        if (look.sweep > 0f) {
            stroke.color = look.ring
            if (look.sweep >= 360f) {
                canvas.drawCircle(x, y, radius, stroke)
            } else {
                canvas.drawArc(x - radius, y - radius, x + radius, y + radius, angle - 90f, look.sweep, false, stroke)
            }
        }

        path.rewind()
        for (i in 0 until 4) {
            val px = x + half * (PLAY[2 * i] + (STOP[2 * i] - PLAY[2 * i]) * look.square)
            val py = y + half * (PLAY[2 * i + 1] + (STOP[2 * i + 1] - PLAY[2 * i + 1]) * look.square)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        fill.color = look.glyph
        if (fill.alpha == 255) {
            canvas.drawPath(path, fill)
        } else {
            // The fill and its rounding stroke overlap: a see-through colour would show the seam.
            val layer = canvas.saveLayerAlpha(x - radius, y - radius, x + radius, y + radius, fill.alpha)
            fill.alpha = 255
            canvas.drawPath(path, fill)
            canvas.restoreToCount(layer)
        }

        if (isFocused) {
            stroke.strokeWidth = dp2pxf(2)
            stroke.color = ink
            canvas.drawCircle(x, y, radius + dp2pxf(6), stroke)
        }
    }
}
