package io.nekohasekai.sagernet.widget

import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView

/** Brings the rows of [block], in its order, next to its member [anchor], which stays; [moved] hears of each step. */
fun <T> gatherRows(rows: MutableList<T>, block: List<T>, anchor: T, moved: (from: Int, to: Int) -> Unit) {
    fun put(row: T, beside: T, above: Boolean) {
        val from = rows.indexOf(row)
        val target = rows.indexOf(beside)
        val to = if (above) target else target + 1
        // Taking a row out from above its new place shifts that place up.
        val at = if (from < target) to - 1 else to
        if (from == at) return
        rows.add(at, rows.removeAt(from))
        moved(from, at)
    }
    val middle = block.indexOf(anchor)
    for (i in middle - 1 downTo 0) put(block[i], beside = block[i + 1], above = true)
    for (i in middle + 1 until block.size) put(block[i], beside = block[i - 1], above = false)
}

/** Sorts [rows] by hand, dragged or step by step; [store] gets the ids in their new order after the drop. */
open class RowOrder<T>(
    private val adapter: RecyclerView.Adapter<*>,
    private val rows: MutableList<T>,
    private val idOf: (T) -> Long,
    private val store: (ids: List<Long>) -> Unit,
    private val reload: () -> Unit,
) : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {

    private var dragging = false
    private var moved = false
    private var reloadAfterDrag = false

    /** Whether fresh rows may come in; during a drag they may not, and the list is reloaded after it. */
    fun takesRows(): Boolean {
        if (dragging) reloadAfterDrag = true
        return !dragging
    }

    /** "Move up" / "Move down" for keyboards and D-pads. */
    fun step(id: Long, delta: Int) {
        val from = rows.indexOfFirst { idOf(it) == id }
        if (move(from, from + delta)) commit()
    }

    private fun move(from: Int, to: Int): Boolean {
        if (from !in rows.indices || to !in rows.indices) return false
        rows.add(to, rows.removeAt(from))
        moved = true
        adapter.notifyItemMoved(from, to)
        return true
    }

    private fun commit() {
        if (moved) store(rows.map(idOf))
        moved = false
        if (reloadAfterDrag) reload()
        reloadAfterDrag = false
    }

    /** The row was picked up and released in place. */
    protected open fun onReleasedInPlace(holder: RecyclerView.ViewHolder) = Unit

    override fun onMove(list: RecyclerView, holder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) =
        move(holder.bindingAdapterPosition, target.bindingAdapterPosition)

    override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit

    override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) {
        super.onSelectedChanged(holder, actionState)
        if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) dragging = true
    }

    override fun clearView(list: RecyclerView, holder: RecyclerView.ViewHolder) {
        super.clearView(list, holder)
        if (!dragging) return
        dragging = false
        if (!moved) onReleasedInPlace(holder)
        commit()
    }
}
