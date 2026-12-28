package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.annotation.MenuRes
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import com.simplecityapps.recyclerview_fastscroll.views.FastScrollRecyclerView
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.databinding.LayoutAppsBinding
import io.nekohasekai.sagernet.databinding.LayoutAppsItemBinding
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.crossFadeFrom
import io.nekohasekai.sagernet.ktx.hideKeyboardOnDrag
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.utils.PackageCache
import io.nekohasekai.sagernet.widget.applyListInsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The installed apps, each with a switch. The selection is a set of package names, known before the list has loaded;
 * names the listing lacks (hidden, without INTERNET, not installed, restored from a backup) get rows of their own.
 */
abstract class AppPickerActivity(
    @param:StringRes private val titleRes: Int,
    @param:DrawableRes private val homeIcon: Int,
    @param:MenuRes private val menuRes: Int,
) : ThemedActivity() {

    /** [byName] rows are not in the listing of installed apps. */
    protected class Row(val packageName: String, val info: ApplicationInfo?, val label: String, val byName: Boolean) {
        val uid get() = info?.uid
        val system get() = info != null && (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val unknown get() = packageName == RouteRule.UNKNOWN_PACKAGE
    }

    private inner class RowHolder(val item: LayoutAppsItemBinding) : RecyclerView.ViewHolder(item.root) {
        private lateinit var row: Row

        init {
            item.root.setOnClickListener { toggle(row) }
        }

        fun bind(row: Row) {
            this.row = row
            item.title.text = row.label
            if (row.unknown) {
                item.itemicon.setImageResource(R.drawable.ic_navigation_apps)
                item.desc.setText(R.string.route_rule_unknown_apps_desc)
            } else {
                item.itemicon.setImageDrawable(row.info?.loadIcon(packageManager) ?: packageManager.defaultActivityIcon)
                item.desc.text = if (row.info != null) {
                    "${row.packageName} (${row.uid})"
                } else {
                    getString(R.string.app_not_installed, row.packageName)
                }
            }
            bindSwitch()
        }

        fun bindSwitch() {
            item.itemcheck.isChecked = row.packageName in selected
        }
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowHolder>(), FastScrollRecyclerView.SectionedAdapter {
        override fun getItemCount() = shown.size

        override fun getSectionName(position: Int) = shown[position].label.take(1)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            RowHolder(LayoutAppsItemBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: RowHolder, position: Int) = holder.bind(shown[position])

        override fun onBindViewHolder(holder: RowHolder, position: Int, payloads: List<Any>) =
            if (payloads.isEmpty()) holder.bind(shown[position]) else holder.bindSwitch()
    }

    protected lateinit var binding: LayoutAppsBinding
        private set
    protected val selected = LinkedHashSet<String>()
    protected var rows = emptyList<Row>()
        private set
    private var shown = emptyList<Row>()
    private val adapter = RowAdapter()
    private var loader: Job? = null

    /** Lists [RouteRule.UNKNOWN_PACKAGE] first, as the row for connections without a known app. */
    protected open val unknownEntry get() = false

    protected abstract fun initialSelection(savedInstanceState: Bundle?): List<String>

    protected abstract fun onSelectionChanged()

    /** The rows a tap on [row] switches. */
    protected open fun switchedWith(row: Row) = listOf(row)

    protected open fun exportText() = selected.joinToString("\n")

    /** Takes the bypass flag that heads the export of Apps VPN mode; false when there is no mode to set. */
    protected open fun importMode(bypass: Boolean) = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = LayoutAppsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply {
            setTitle(titleRes)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(homeIcon)
        }
        binding.appPlaceholder.openSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        // the app bar pads the status bar and the sides itself (applyTopInset); the list pads the navigation bar and the sides
        binding.list.applyListInsets(ime = true, horizontal = true)
        binding.list.hideKeyboardOnDrag()
        binding.search.addTextChangedListener { filter() }
        binding.showSystemApps.setOnCheckedChangeListener { _, _ -> filter() }

        initialSelection(savedInstanceState).map { it.trim() }.filterTo(selected) { it.isNotEmpty() }
        loadApps()
    }

    private fun loadApps() {
        loader?.cancel()
        binding.appPlaceholder.root.isVisible = false
        loader = lifecycleScope.launch {
            binding.loading.crossFadeFrom(binding.list)
            val names = selected.toList()
            rows = withContext(Dispatchers.IO) { readRows(names) }
            rows.filter { it.packageName in selected }.flatMap(::switchedWith).mapTo(selected) { it.packageName }
            sort()
            // The row for unknown apps alone is no app list: the permission hint still shows.
            if (rows.all { it.unknown }) {
                binding.list.visibility = View.GONE
                binding.appPlaceholder.root.crossFadeFrom(binding.loading)
            } else {
                binding.list.crossFadeFrom(binding.loading)
            }
        }
    }

    private fun CoroutineScope.readRows(names: List<String>): List<Row> {
        val cache = PackageCache.reload()
        val apps = cache.installedPackages.filterKeys { it != BuildConfig.APPLICATION_ID }
        val rows = ArrayList<Row>()
        for ((name, app) in apps) {
            ensureActive()
            app.applicationInfo?.let { rows.add(Row(name, it, it.loadLabel(packageManager).toString(), byName = false)) }
        }
        if (unknownEntry) {
            rows.add(Row(RouteRule.UNKNOWN_PACKAGE, null, getString(R.string.route_rule_unknown_apps), byName = true))
        }
        for (name in names) {
            if (name in apps || unknownEntry && name == RouteRule.UNKNOWN_PACKAGE) continue
            val info = cache.installedApps[name]
            rows.add(Row(name, info, info?.loadLabel(packageManager)?.toString() ?: name, byName = true))
        }
        return rows
    }

    /** Changes that need the whole list wait for it. */
    protected fun whenLoaded(action: () -> Unit) {
        lifecycleScope.launch {
            loader?.join()
            action()
        }
    }

    /** The selected rows go first; a tap leaves its row where it is. */
    protected fun sort() {
        rows = rows.sortedWith(compareBy({ !it.unknown }, { it.packageName !in selected }, { it.label }))
        filter()
    }

    private fun filter() {
        val text = binding.search.text?.toString().orEmpty()
        shown = rows.filter {
            (binding.showSystemApps.isChecked || !it.system || it.packageName in selected) &&
                (it.label.contains(text, true) || it.packageName.contains(text, true) || it.uid?.toString()?.contains(text) == true)
        }
        adapter.notifyDataSetChanged()
    }

    private fun toggle(row: Row) {
        val names = switchedWith(row).map { it.packageName }
        if (row.packageName in selected) selected.removeAll(names.toSet()) else selected.addAll(names)
        onSelectionChanged()
        adapter.notifyItemRangeChanged(0, shown.size, Unit)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(menuRes, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_invert_selections -> whenLoaded {
                val (on, off) = rows.filter { !it.byName }.map { it.packageName }.partition { it in selected }
                selected.removeAll(on.toSet())
                selected.addAll(off)
                onSelectionChanged()
                sort()
            }

            R.id.action_clear_selections -> {
                selected.clear()
                onSelectionChanged()
                sort()
            }

            R.id.action_add_package -> PackageNameInput.show(this) { select(selected + it) }
            R.id.action_export_clipboard -> snackbar(
                if (SagerNet.trySetPrimaryClip(exportText())) R.string.action_export_msg else R.string.action_export_err
            ).show()

            R.id.action_import_clipboard -> importFromClipboard()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun select(names: Collection<String>) {
        selected.clear()
        selected.addAll(names)
        onSelectionChanged()
        loadApps()
    }

    /** One package per line, after a line with the bypass flag when Apps VPN mode exported them. */
    private fun importFromClipboard() {
        val lines = SagerNet.getClipboardText().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val bypass = lines.firstOrNull()?.toBooleanStrictOrNull()
        val names = if (bypass == null) lines else lines.drop(1)
        if (PackageNameInput.rejectInvalid(this, names)) return
        val usable = names.filter { unknownEntry || it != RouteRule.UNKNOWN_PACKAGE }
        val modeSet = bypass != null && importMode(bypass)
        if (usable.isEmpty() && !modeSet) return snackbar(R.string.action_import_err).show()
        select(usable)
        snackbar(R.string.action_import_msg).show()
    }

    override fun snackbarInternal(text: CharSequence) = Snackbar.make(binding.list, text, Snackbar.LENGTH_LONG)

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?) = if (keyCode == KeyEvent.KEYCODE_MENU) {
        if (binding.toolbar.isOverflowMenuShowing) binding.toolbar.hideOverflowMenu() else binding.toolbar.showOverflowMenu()
    } else super.onKeyUp(keyCode, event)
}
