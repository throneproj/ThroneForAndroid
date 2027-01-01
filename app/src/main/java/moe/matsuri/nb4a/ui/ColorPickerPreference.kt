package moe.matsuri.nb4a.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.content.res.TypedArrayUtils
import androidx.core.content.res.use
import androidx.core.view.isVisible
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.utils.Theme
import kotlin.math.roundToInt

class ColorPickerPreference
@JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = TypedArrayUtils.getAttr(
        context,
        androidx.preference.R.attr.editTextPreferenceStyle,
        android.R.attr.editTextPreferenceStyle
    )
) : Preference(
    context, attrs, defStyle
) {

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val frame = holder.findViewById(android.R.id.widget_frame) as ViewGroup
        frame.removeAllViews()
        frame.addView(swatch(context.getColorAttr(R.attr.colorPrimary), 24, false))
        frame.isVisible = true
    }

    /** A dot of [color], ringed when [chosen]; the outline keeps white and black ones visible. */
    private fun swatch(color: Int, dotDp: Int, chosen: Boolean): View {
        val density = context.resources.displayMetrics.density
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(density.roundToInt(), ContextCompat.getColor(context, R.color.wash_field))
            setSize((dotDp * density).roundToInt(), (dotDp * density).roundToInt())
        }
        return ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(dot)
            if (chosen) background = InsetDrawable(GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke((2 * density).roundToInt(), color)
            }, (4 * density).roundToInt())
        }
    }

    override fun onClick() {
        super.onClick()
        val coloured = DataStore.barStyle == Theme.BARS_COLOURED
        val current = Theme.accent().id
        val size = (56 * context.resources.displayMetrics.density).roundToInt()
        val grid = GridLayout(context).apply { columnCount = 4 }
        val dialog = MaterialAlertDialogBuilder(context).setTitle(title)
            .setView(FrameLayout(context).apply {
                setPadding(0, (12 * context.resources.displayMetrics.density).roundToInt(), 0, 0)
                addView(grid, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            })
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        for (accent in Theme.accents) {
            val color = ContextCompat.getColor(context, if (coloured) accent.vivid else accent.readable)
            val view = swatch(color, 36, accent.id == current)
            view.isSelected = accent.id == current
            view.foreground = AppCompatResources.getDrawable(
                context, context.theme.obtainStyledAttributes(intArrayOf(R.attr.selectableItemBackgroundBorderless))
                    .use { it.getResourceId(0, 0) },
            )
            view.setOnClickListener {
                persistInt(accent.id)
                dialog.dismiss()
                callChangeListener(accent.id)
            }
            grid.addView(view, size, size)
        }
        dialog.show()
    }
}
