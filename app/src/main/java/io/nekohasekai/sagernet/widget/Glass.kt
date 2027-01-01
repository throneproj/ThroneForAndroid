package io.nekohasekai.sagernet.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.ColorInt
import androidx.annotation.RequiresApi
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withClip
import androidx.core.view.children
import androidx.core.view.isGone
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.dp2pxf
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.utils.Theme
import kotlin.math.max

/** The content that passes under the glass bars: drawn through a layer of its own, which they draw again, blurred. */
class GlassSource @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : CoordinatorLayout(context, attrs) {

    internal val layer = if (Theme.glass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) GlassLayer() else null

    override fun dispatchDraw(canvas: Canvas) {
        val layer = layer
        if (layer == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canvas.isHardwareAccelerated || width == 0 || height == 0) {
            super.dispatchDraw(canvas)
        } else {
            layer.draw(canvas, width, height) { super.dispatchDraw(it) }
        }
    }
}

/** Apart from the view, whose class every Android version loads: the old ones have no RenderNode. */
@RequiresApi(Build.VERSION_CODES.S)
internal class GlassLayer {

    private val node = RenderNode("glass source")

    fun draw(canvas: Canvas, width: Int, height: Int, content: (Canvas) -> Unit) {
        node.setPosition(0, 0, width, height)
        val recording = node.beginRecording()
        try {
            content(recording)
        } finally {
            node.endRecording()
        }
        canvas.drawRenderNode(node)
    }

    fun drawAgain(canvas: Canvas) = canvas.drawRenderNode(node)
}

/**
 * One pane of glass over [source]: what lies behind it, blurred, under a [tint]. A floating one has the corner [radius]
 * and a rim, which bends the content like a thick edge would where the system can (Android 13). A header has none (null).
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class GlassPane(
    context: Context,
    private val source: GlassSource,
    @ColorInt private val tint: Int,
    private val radius: Float?,
) {

    private companion object {
        /** Samples the blurred content nearer to the middle the closer a point is to the rim, and lights the rim. */
        const val LENS = """
            uniform shader content;
            uniform float4 pane;
            uniform float radius;
            uniform float rim;

            half4 main(float2 p) {
                float2 middle = pane.xy + pane.zw / 2;
                float2 q = p - middle;
                float2 d = abs(q) - pane.zw / 2 + radius;
                float inside = radius - length(max(d, 0)) - min(max(d.x, d.y), 0);
                float edge = clamp(1 - inside / rim, 0, 1);
                float2 out2 = d.x > 0 && d.y > 0 ? normalize(d) : (d.x > d.y ? float2(1, 0) : float2(0, 1));
                return content.eval(p - sign(q) * out2 * edge * edge * rim);
            }
        """
    }

    private val margin = dp2px(24)
    private val back = context.getColorAttr(android.R.attr.colorBackground)
    private val node = RenderNode("glass").apply { clipToBounds = true }
    private val blur = RenderEffect.createBlurEffect(dp2pxf(14), dp2pxf(14), Shader.TileMode.CLAMP)
    private val outline = Path()
    private val rect = RectF()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp2pxf(1)
        color = ColorUtils.setAlphaComponent(if (Theme.usingNightMode()) 0xFFFFFF else 0x000000, if (Theme.usingNightMode()) 34 else 22)
    }
    private var width = 0
    private var height = 0

    init {
        node.setRenderEffect(blur)
    }

    private fun resize(width: Int, height: Int) {
        if (width == this.width && height == this.height) return
        this.width = width
        this.height = height
        node.setPosition(0, 0, width + 2 * margin, height + 2 * margin)
        if (radius != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val lens = RuntimeShader(LENS).apply {
                setFloatUniform("pane", margin.toFloat(), margin.toFloat(), width.toFloat(), height.toFloat())
                setFloatUniform("radius", radius)
                setFloatUniform("rim", dp2pxf(14))
            }
            node.setRenderEffect(RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(lens, "content"), blur))
        }
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        outline.rewind()
        outline.addRoundRect(rect, radius ?: 0f, radius ?: 0f, Path.Direction.CW)
    }

    /** Draws the pane of this size, whose top left corner is at [x], [y] of the source. */
    fun draw(canvas: Canvas, x: Int, y: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        resize(width, height)
        val recording = node.beginRecording()
        try {
            recording.drawColor(back)
            recording.translate((margin - x).toFloat(), (margin - y).toFloat())
            source.layer?.drawAgain(recording)
        } finally {
            node.endRecording()
        }
        canvas.withClip(outline) {
            translate(-margin.toFloat(), -margin.toFloat())
            drawRenderNode(node)
            translate(margin.toFloat(), margin.toFloat())
            drawColor(tint)
        }
        if (radius != null) {
            val half = line.strokeWidth / 2
            val inner = max(0f, radius - half)
            canvas.drawRoundRect(half, half, width - half, height - half, inner, inner, line)
        } else {
            val y = height - line.strokeWidth / 2
            canvas.drawLine(0f, y, width.toFloat(), y, line)
        }
    }
}

/**
 * The profiles screen: the header over the content. With glass bars the content takes the whole height and passes under
 * the header, whose height [onHeaderHeight] reports; else it starts below it.
 */
class ProfilesLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val glass = Theme.glass
    private val content: GlassSource by lazy { findViewById(R.id.profiles_content) }
    private var pane: GlassPane? = null

    var headerHeight = 0
        private set
    var onHeaderHeight: (() -> Unit)? = null

    init {
        isChildrenDrawingOrderEnabled = glass
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        if (glass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pane = GlassPane(context, content, ColorUtils.setAlphaComponent(context.getColorAttr(R.attr.barColor), Theme.GLASS_TINT), null)
        }
    }

    /** The content first, so the header lies over it and gets the touches. */
    override fun getChildDrawingOrder(childCount: Int, drawingPosition: Int): Int {
        val last = indexOfChild(content)
        return if (drawingPosition == 0) last else if (drawingPosition <= last) drawingPosition - 1 else drawingPosition
    }

    private fun measureHeader() = children.filter { it !== content && !it.isGone }.sumOf {
        val lp = it.layoutParams as LayoutParams
        it.measuredHeight + lp.topMargin + lp.bottomMargin
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (!glass) return
        val height = measureHeader()
        if (height != headerHeight) {
            headerHeight = height
            onHeaderHeight?.invoke()
        }
        content.measure(
            MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (glass) content.layout(0, 0, r - l, b - t)
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val more = super.drawChild(canvas, child, drawingTime)
        if (child === content && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canvas.isHardwareAccelerated) {
            pane?.draw(canvas, 0, 0, width, headerHeight)
        }
        return more
    }
}
