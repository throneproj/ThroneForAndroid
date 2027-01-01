package io.nekohasekai.sagernet.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
 * The start button: the on/off sign in a thin ring, grey at rest and green while the connection is up. An arc goes round
 * the ring while the connection starts or stops.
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
    }

    /** What is drawn: [sweep] degrees of the ring in [ring], the rest in the colour of the [sign]. */
    private class Look(val sweep: Float, @ColorInt val ring: Int, @ColorInt val sign: Int)

    private val ink = context.getColorAttr(R.attr.onBarColor)
    private val rest = context.getColorAttr(R.attr.onBarMutedColor)
    private val on = context.getColorAttr(R.attr.barTintGreen)
    private val working = if (on != ink) ContextCompat.getColor(context, R.color.light_working) else ink

    private val radius = dp2pxf(26)
    private val signUnit = dp2pxf(19) / 24
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)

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
            BaseService.State.Connected -> Look(360f, on, on)
            BaseService.State.Connecting -> Look(ARC, working, working)
            BaseService.State.Stopping -> Look(ARC, working, faded(working))
            BaseService.State.Stopped -> Look(0f, on, rest)
            BaseService.State.Idle -> Look(0f, on, faded(rest))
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
                        from.sweep + (to.sweep - from.sweep) * t,
                        ColorUtils.blendARGB(ringFrom, ringTo, t),
                        ColorUtils.blendARGB(from.sign, to.sign, t),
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
        disc.color = look.sign.faint(0.16f)
        canvas.drawCircle(x, y, radius, disc)

        stroke.strokeWidth = dp2pxf(5) / 2
        if (look.sweep < 360f) {
            stroke.color = look.sign.faint(0.5f)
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

        // Lucide "power", ISC License, lucide.dev
        stroke.color = look.sign
        canvas.drawLine(x, y - 10 * signUnit, x, y - signUnit / 2, stroke)
        val arc = 9 * signUnit
        canvas.drawArc(x - arc, y + signUnit - arc, x + arc, y + signUnit + arc, -45f, 270f, false, stroke)

        if (isFocused) {
            stroke.strokeWidth = dp2pxf(2)
            stroke.color = ink
            canvas.drawCircle(x, y, radius + dp2pxf(5), stroke)
        }
    }
}
