package io.nekohasekai.sagernet.ui.profiles

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isInvisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.ProxyGroup
import kotlin.math.roundToInt

/**
 * The groups dropdown at the end of the tab strip (the desktop's GroupJumpPopup, mainwindow_groups.cpp:37-258): every
 * group in tab order under a filter field that stays pinned while the list scrolls; picking one shows its tab.
 */
class GroupListPopup(
    private val anchor: View,
    groups: List<ProxyGroup>,
    private val currentId: Long,
    private val label: (ProxyGroup) -> CharSequence,
    private val onPick: (Long) -> Unit,
) {
    private companion object {
        const val MAX_ROWS = 16
        const val MIN_WIDTH_DP = 200
        const val MAX_WIDTH_DP = 360
    }

    private val context = anchor.context
    private val density = context.resources.displayMetrics.density
    private val all = groups.toList()
    private var shown = all
    private val inflater = LayoutInflater.from(context)
    private val root: View = inflater.inflate(R.layout.layout_group_list_popup, null)
    private val filter: EditText = root.findViewById(R.id.group_list_filter)
    private val clear: View = root.findViewById(R.id.group_list_clear)
    private val list: RecyclerView = root.findViewById(R.id.group_list_items)
    private val adapter = Adapter()
    private val rowHeight = (48 * density).roundToInt()
    private var chromeHeight = 0
    private var maxRows = 1
    private val popup = PopupWindow(root, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)

    val isShowing: Boolean get() = popup.isShowing

    init {
        list.layoutManager = LinearLayoutManager(context)
        list.adapter = adapter
        filter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = applyFilter(s?.toString().orEmpty())
        })
        filter.setOnEditorActionListener { _, actionId, event ->
            val enter = actionId == EditorInfo.IME_ACTION_GO ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (enter) shown.firstOrNull()?.let(::pick)
            enter
        }
        clear.setOnClickListener { filter.setText("") }
        popup.apply {
            setBackgroundDrawable(ContextCompat.getDrawable(context, R.drawable.bg_popup_menu))
            elevation = 8 * density
            animationStyle = R.style.PopupMenuAnimation
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            // the search row is on top, so the keyboard may move the dropdown up rather than cover its rows
            @Suppress("DEPRECATION")
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            isOutsideTouchable = true
        }
    }

    fun show() {
        popup.width = popupWidth()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        chromeHeight = root.measuredHeight
        maxRows = ((popup.getMaxAvailableHeight(anchor) - chromeHeight) / rowHeight).coerceIn(1, MAX_ROWS)
        fit()
        popup.showAsDropDown(anchor, 0, 0, Gravity.END)
        val index = shown.indexOfFirst { it.id == currentId }
        if (index >= 0) {
            val listHeight = list.layoutParams.height
            (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, (listHeight - rowHeight) / 2)
        }
    }

    fun dismiss() = popup.dismiss()

    private fun popupWidth(): Int {
        val row = inflater.inflate(R.layout.layout_group_list_popup_row, list, false) as TextView
        val text = all.maxOfOrNull { row.paint.measureText(label(it).toString()) } ?: 0f
        val wanted = (text + row.paddingStart + row.paddingEnd + 8 * density).roundToInt()
        val max = minOf((MAX_WIDTH_DP * density).roundToInt(), anchor.rootView.width - (16 * density).roundToInt())
        return wanted.coerceIn(minOf((MIN_WIDTH_DP * density).roundToInt(), max), max)
    }

    private fun applyFilter(text: String) {
        val query = text.trim()
        shown = if (query.isEmpty()) all else all.filter { it.displayName().contains(query, ignoreCase = true) }
        clear.isInvisible = text.isEmpty()
        @Suppress("NotifyDataSetChanged")
        adapter.notifyDataSetChanged()
        list.scrollToPosition(0)
        if (popup.isShowing) fit()
    }

    /** As tall as the rows shown, at most [maxRows] (fit(), mainwindow_groups.cpp:216-240). */
    private fun fit() {
        val listHeight = shown.size.coerceIn(1, maxRows) * rowHeight
        list.updateLayoutParams { height = listHeight }
        val height = chromeHeight + listHeight
        if (popup.isShowing) popup.update(popup.width, height) else popup.height = height
    }

    private fun pick(group: ProxyGroup) {
        popup.dismiss()
        onPick(group.id)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(inflater.inflate(R.layout.layout_group_list_popup_row, parent, false) as TextView)

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(shown[position])
    }

    private inner class Holder(private val text: TextView) : RecyclerView.ViewHolder(text) {
        private val normalColors: ColorStateList = text.textColors
        private val currentColor = MaterialColors.getColor(text, R.attr.primaryOrTextPrimary)
        private var group: ProxyGroup? = null

        init {
            text.setOnClickListener { group?.let(::pick) }
        }

        fun bind(group: ProxyGroup) {
            this.group = group
            val current = group.id == currentId
            text.text = label(group)
            text.isSelected = current
            text.setTypeface(null, if (current) Typeface.BOLD else Typeface.NORMAL)
            if (current) text.setTextColor(currentColor) else text.setTextColor(normalColors)
        }
    }
}
