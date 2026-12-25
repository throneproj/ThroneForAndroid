package io.nekohasekai.sagernet.ui

import android.app.Dialog
import android.os.Bundle
import androidx.activity.addCallback
import androidx.annotation.LayoutRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R

/** A screen whose X and Back ask before unsaved changes are dropped. */
abstract class EditorActivity(@LayoutRes resId: Int = 0) : ThemedActivity(resId) {

    companion object {
        /** The tag PreferenceFragmentCompat shows the dialog of a row under. */
        const val ROW_DIALOG = "androidx.preference.PreferenceFragment.DIALOG"
        private const val STATE_ASKING = "askUnsaved"
    }

    private var question: Dialog? = null
    private var asked = false

    /** Set while a screen that was turned loads again: its changes are there, but cannot be stored yet. */
    protected var restoring = false

    protected abstract val unsaved: Boolean

    /** Stores the changes and closes the screen, or shows what is wrong with them. */
    protected abstract fun save()

    /** Call once the layout is set. */
    protected fun setUpToolbar(title: CharSequence?) {
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            this.title = title
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }
        onBackPressedDispatcher.addCallback(this) { close() }
    }

    /** For a screen whose rows come later than the dialog Android restores, which looks its row up at once. */
    protected fun closeRestoredDialog() {
        val dialog = supportFragmentManager.findFragmentByTag(ROW_DIALOG) ?: return
        supportFragmentManager.beginTransaction().remove(dialog).commitNow()
    }

    override fun onSupportNavigateUp(): Boolean {
        close()
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ASKING, asked || question?.isShowing == true)
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        asked = savedInstanceState?.getBoolean(STATE_ASKING) == true
        if (!restoring) askAgain()
    }

    /** Shows the question that was open before a rotation. A screen that was [restoring] calls it once it has loaded. */
    protected fun askAgain() {
        restoring = false
        if (asked && unsaved) close()
        asked = false
    }

    protected open fun close() {
        if (restoring && unsaved) asked = true else question = askUnsaved(::save, ::finish)
    }

    protected fun askUnsaved(save: () -> Unit, discard: () -> Unit): Dialog? {
        if (!unsaved) {
            discard()
            return null
        }
        return MaterialAlertDialogBuilder(this)
            .setTitle(R.string.unsaved_changes_prompt)
            .setPositiveButton(R.string.save) { _, _ -> save() }
            .setNegativeButton(R.string.discard) { _, _ -> discard() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }
}
