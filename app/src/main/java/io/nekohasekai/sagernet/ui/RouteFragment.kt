package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.database.RouteRepo
import io.nekohasekai.sagernet.databinding.LayoutProgressListBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteProfileItemBinding
import io.nekohasekai.sagernet.group.RemoteRouteUpdater
import io.nekohasekai.sagernet.ktx.FixedLinearLayoutManager
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.runOnLifecycleDispatcher
import io.nekohasekai.sagernet.ktx.showAllowingStateLoss
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteShare
import io.nekohasekai.sagernet.route.RuleType
import io.nekohasekai.sagernet.ui.iplist.IpListsActivity
import io.nekohasekai.sagernet.ui.route.RouteImports
import io.nekohasekai.sagernet.ui.route.RouteJson
import io.nekohasekai.sagernet.ui.route.RouteProfileActivity
import io.nekohasekai.sagernet.ui.route.RouteQuickSwitch
import io.nekohasekai.sagernet.ui.route.RouteTesterActivity
import io.nekohasekai.sagernet.ui.route.RouteTexts
import io.nekohasekai.sagernet.ui.settings.RoutingSettingsFragment
import io.nekohasekai.sagernet.ui.settings.SettingsScreenActivity
import io.nekohasekai.sagernet.ui.settings.XrayGeoSettingsFragment
import io.nekohasekai.sagernet.widget.QRCodeDialog
import io.nekohasekai.sagernet.widget.applyListInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The route profiles (the desktop Routes dialog): tap to make one current, long press and drag to reorder,
 * per-profile edit / clone / share / update / delete. The toolbar's Add holds every way to get a profile, Update the
 * remote profiles and rule-sets; the overflow leads to the routing tools and settings.
 */
class RouteFragment : ToolbarFragment(R.layout.layout_route), Toolbar.OnMenuItemClickListener {

    private lateinit var list: RecyclerView
    private val adapter = ProfileAdapter()
    private val dragger = ItemTouchHelper(DragCallback())
    private val onRoutesChanged: () -> Unit = { reload() }
    private var progressDialog: AlertDialog? = null
    private var remoteUpdateJob: Job? = null
    private var ruleSetUpdateBusy = false

    /** Remote profiles whose update is running. */
    private val updating = HashSet<Long>()

    private val editor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val id = result.data?.getLongExtra(RouteProfileActivity.EXTRA_SAVED_ID, 0L) ?: 0L
        // D15: editing the profile in effect prompts a reload like other config-affecting settings.
        if (id != 0L && id == RouteManager.activeRouteId()) needReload()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar?.setTitle(R.string.menu_route)
        toolbar?.inflateMenu(R.menu.route_menu)
        toolbar?.menu?.findItem(R.id.action_route_scan)?.isVisible =
            requireContext().packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        toolbar?.setOnMenuItemClickListener(this)
        list = view.findViewById(R.id.route_list)
        list.applyListInsets()
        list.layoutManager = FixedLinearLayoutManager(list)
        list.adapter = adapter
        dragger.attachToRecyclerView(list)
        onServiceStateChanged()
        RouteManager.addListener(onRoutesChanged)
        reload()
    }

    override fun onDestroyView() {
        RouteManager.removeListener(onRoutesChanged)
        progressDialog?.dismiss()
        progressDialog = null
        super.onDestroyView()
    }

    /** "Update rule-sets" greys out only while it runs; tapped while stopped, it says the service must be running. */
    fun onServiceStateChanged() {
        toolbar?.menu?.findItem(R.id.action_route_update_rule_sets)?.isEnabled = !ruleSetUpdateBusy
    }

    private fun reload() {
        runOnLifecycleDispatcher {
            val profiles = RouteManager.all()
            val currentId = RouteManager.current().id
            // dialog_manage_routes.cpp: a profile counts as the subscription's while its group still imports it.
            val owners = GroupRepo.all().filter { it.importSubRoute }.associate { it.id to it.displayName() }
            onMainDispatcher {
                if (view != null) adapter.submit(profiles, currentId, owners)
            }
        }
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_route_new_structured -> newProfile(remote = false)
            R.id.action_route_new_remote -> newProfile(remote = true)
            R.id.action_route_import -> importFromClipboard()
            // The scanner hands route links to MainActivity, which prompts and comes back here.
            R.id.action_route_scan -> startActivity(Intent(requireContext(), ScannerActivity::class.java))
            R.id.action_route_download -> downloadProfiles()
            R.id.action_route_update_all -> updateAll()
            R.id.action_route_update_rule_sets -> updateRuleSets()
            R.id.action_route_tester -> startActivity(Intent(requireContext(), RouteTesterActivity::class.java))
            R.id.action_route_ip_lists -> startActivity(Intent(requireContext(), IpListsActivity::class.java))
            R.id.action_route_geo_assets -> openSettings(XrayGeoSettingsFragment::class.java.name, R.string.xray_geo_assets)
            R.id.action_routing_settings -> openSettings(RoutingSettingsFragment::class.java.name, R.string.route_settings)

            else -> return false
        }
        return true
    }

    private fun openSettings(fragmentClass: String, title: Int) {
        startActivity(SettingsScreenActivity.intent(requireContext(), fragmentClass, getString(title)))
    }

    private fun message(title: Int, text: String) {
        val context = context ?: return
        RouteImports.showMessage(context, title, text)
    }

    private fun newProfile(remote: Boolean) {
        editor.launch(Intent(requireContext(), RouteProfileActivity::class.java).putExtra(RouteProfileActivity.EXTRA_REMOTE, remote))
    }

    private fun edit(id: Long) {
        editor.launch(Intent(requireContext(), RouteProfileActivity::class.java).putExtra(RouteProfileActivity.EXTRA_PROFILE_ID, id))
    }

    private fun select(profile: RouteProfile) {
        if (profile.is_raw) {
            snackbar(R.string.route_raw_not_usable).show()
            return
        }
        if (profile.id == adapter.currentId) return
        adapter.setCurrent(profile.id)
        viewLifecycleOwner.lifecycleScope.launch {
            val kept = RouteQuickSwitch.switchTo(profile.id)
            snackbar(RouteQuickSwitch.switchedMessage(this@RouteFragment, profile.name, kept)).show()
        }
    }

    private fun clone(id: Long) = runOnLifecycleDispatcher {
        val profile = RouteManager.get(id) ?: return@runOnLifecycleDispatcher
        val copy = profile.copy().apply {
            this.id = 0L
            name = profile.name + " clone"
            // an update replaces a remote profile's rules, so the clone is the local copy that keeps edits
            is_remote = false
            remote_url = ""
            auto_update = false
            remote_last_update = 0L
            // the subscription keeps updating only the original
            source_gid = -1L
        }
        RouteManager.save(copy)
        onMainDispatcher {
            if (isAdded) snackbar(getString(R.string.route_cloned, copy.name)).show()
        }
    }

    /**
     * ToShareLink; rules whose server is gone are left out, and rules on apps, network type or metered network are
     * Android-only (the desktop skips or never matches them), so both are pointed out.
     */
    private fun share(id: Long, qr: Boolean) = runOnLifecycleDispatcher {
        val profile = RouteManager.get(id) ?: return@runOnLifecycleDispatcher
        val names = HashMap<Long, String?>()
        val nameOf: (Long) -> String? = { server -> names.getOrPut(server) { RouteManager.profileName(server) } }
        val link = RouteShare.toShareLink(profile, nameOf)
        val shared = profile.rules.filter { rule ->
            val type = RuleType.ofId(rule.type)
            type != RuleType.ENDPOINT_PREFERRED_BY && !(type != RuleType.CUSTOM && rule.isEmpty())
        }
        val dropped = shared.count { it.toRuleJson(true, null, nameOf).isEmpty() }
        val androidOnly = shared.any { rule ->
            val androidCondition = rule.package_name.any { it.isNotBlank() } || rule.package_name_regex.any { it.isNotBlank() } ||
                rule.network_type.any { it.isNotBlank() } || rule.network_is_expensive
            androidCondition && rule.toRuleJson(true, null, nameOf).isNotEmpty()
        }
        onMainDispatcher {
            if (!isAdded) return@onMainDispatcher
            val warnings = ArrayList<String>()
            if (dropped > 0) warnings.add(resources.getQuantityString(R.plurals.route_export_dropped, dropped, dropped))
            if (androidOnly) warnings.add(getString(R.string.route_export_package_note))
            if (qr) {
                QRCodeDialog(link, profile.name).showAllowingStateLoss(parentFragmentManager)
                if (warnings.isNotEmpty()) snackbar(warnings.joinToString("\n")).show()
                return@onMainDispatcher
            }
            if (!SagerNet.trySetPrimaryClip(link)) {
                snackbar(R.string.action_export_err).show()
            } else if (warnings.isEmpty()) {
                snackbar(R.string.route_link_copied).show()
            } else {
                message(R.string.route_export_warnings_title, getString(R.string.route_link_copied) + "\n\n" + warnings.joinToString("\n\n"))
            }
        }
    }

    private fun delete(profile: RouteProfile) {
        if (adapter.itemCount <= 1) {
            lastProfileError()
            return
        }
        fun doDelete() = runOnLifecycleDispatcher {
            val wasActive = RouteManager.activeRouteId() == profile.id
            val deleted = RouteManager.delete(profile.id)
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                if (!deleted) lastProfileError() else if (wasActive) needReload()
            }
        }
        if (DataStore.skipDeleteConfirmation) {
            doDelete()
            return
        }
        val owner = adapter.ownerOf(profile)
        val message = if (owner == null) profile.name else profile.name + "\n\n" + getString(R.string.route_from_subscription_info, owner)
        requireContext().confirmAction(getString(R.string.confirm_remove_route_profile), message, R.string.delete) {
            doDelete()
        }
    }

    private fun lastProfileError() = message(R.string.route_profile_invalid_title, getString(R.string.route_delete_last))

    // ------------------------------------------------------------------------------------------------ import

    /** The desktop Routes dialog's Import: the clipboard first, then a paste dialog (dialog_manage_routes.cpp:687-737). */
    private fun importFromClipboard() {
        val activity = requireActivity() as AppCompatActivity
        val clip = SagerNet.getClipboardText().trim()
        if (RouteImports.isRemoteRouteLink(clip)) {
            RouteImports.remoteEntries(activity, clip)?.let { RouteImports.promptRemote(activity, it) }
            return
        }
        if (clip.isEmpty()) {
            pasteDialog()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val imported = RouteImports.parse(clip)
            val profile = imported.profile
            if (profile == null) {
                pasteDialog()
                return@launch
            }
            val what = if (imported.legacyArray) {
                getString(R.string.route_import_clipboard_rules)
            } else {
                getString(R.string.route_import_clipboard_profile, RouteImports.nameOf(activity, profile))
            }
            val prompt = RouteImports.withDnsNote(activity, what, profile)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.route_import_clipboard_title)
                .setMessage(RouteImports.withNotes(activity, prompt, imported.warnings))
                .setPositiveButton(R.string.yes) { _, _ -> applyImported(profile, imported.legacyArray) }
                .setNegativeButton(R.string.no) { _, _ -> pasteDialog() }
                .show()
        }
    }

    private fun pasteDialog() {
        val activity = activity as? AppCompatActivity ?: return
        val layout = TextInputLayout(activity).apply { hint = getString(R.string.route_import_paste_hint) }
        val input = TextInputEditText(layout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
        }
        layout.addView(input)
        val container = FrameLayout(activity).apply {
            setPadding(dp2px(20), dp2px(12), dp2px(20), 0)
            addView(layout)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.route_import_paste_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = input.text?.toString()?.trim().orEmpty()
            if (RouteImports.isRemoteRouteLink(text)) {
                val entries = RouteImports.remoteEntries(activity, text) ?: return@setOnClickListener
                dialog.dismiss()
                RouteImports.promptRemote(activity, entries)
                return@setOnClickListener
            }
            activity.lifecycleScope.launch {
                val imported = RouteImports.parse(text)
                val profile = imported.profile
                if (profile == null) {
                    RouteImports.showMessage(activity, R.string.route_import_invalid_title, getString(R.string.route_import_invalid, imported.fatal))
                    return@launch
                }
                dialog.dismiss()
                val notes = listOfNotNull(RouteImports.dnsNote(activity, profile), imported.warnings.joinToString("\n").ifEmpty { null })
                if (notes.isNotEmpty()) {
                    RouteImports.showMessage(activity, R.string.route_import_warnings_title, notes.joinToString("\n\n"))
                }
                applyImported(profile, imported.legacyArray)
            }
        }
    }

    /** A legacy rule array has no name or default outbound, so it opens in the editor as a new profile. */
    private fun applyImported(profile: RouteProfile, legacyArray: Boolean) {
        val context = context ?: return
        if (legacyArray) {
            editor.launch(Intent(context, RouteProfileActivity::class.java).putExtra(
                RouteProfileActivity.EXTRA_PROFILE_JSON, RouteJson.profileToJson(profile)
            ))
            return
        }
        profile.name = RouteImports.nameOf(context, profile)
        runOnLifecycleDispatcher {
            RouteManager.save(profile)
            onMainDispatcher {
                if (isAdded) snackbar(getString(R.string.route_imported, profile.name)).show()
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ remote

    /**
     * The built-in profiles of the routeprofiles repository, by country (the desktop's "Download routing profile");
     * Refresh downloads the repository list first, as does an empty list.
     */
    private fun downloadProfiles() {
        viewLifecycleOwner.lifecycleScope.launch {
            val bundles = withContext(Dispatchers.IO) { RouteRepo.bundles() }
            val activity = activity as? AppCompatActivity ?: return@launch
            if (bundles.isEmpty()) {
                refreshRepository()
                return@launch
            }
            val countries = Array<CharSequence>(bundles.size) { countryName(bundles[it].country) }
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.route_download_profiles)
                .setItems(countries) { _, which -> RouteImports.promptRemote(activity, bundles[which].entries) }
                .setNeutralButton(R.string.route_refresh_list) { _, _ -> refreshRepository() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun countryName(country: String): String = when (country.lowercase()) {
        "china" -> getString(R.string.route_country_china)
        "iran" -> getString(R.string.route_country_iran)
        "russia" -> getString(R.string.route_country_russia)
        else -> country
    }

    private fun updateAll() {
        viewLifecycleOwner.lifecycleScope.launch {
            val remotes = withContext(Dispatchers.IO) {
                RouteManager.all().filter { it.is_remote && it.remote_url.isNotBlank() }.map { it.id }
            }
            if (remotes.isEmpty()) {
                message(R.string.route_update_none_title, getString(R.string.route_update_none))
            } else {
                runRemoteUpdates(remotes)
            }
        }
    }

    /**
     * updateRemoteProfiles (dialog_manage_routes.cpp:825-872): one profile at a time with "Updating (i / n)",
     * cancellable between profiles, then the desktop's result texts. Every listed profile is fetched, auto update or not.
     */
    private fun runRemoteUpdates(ids: List<Long>) {
        if (remoteUpdateJob?.isActive == true) return
        val binding = LayoutProgressListBinding.inflate(layoutInflater)
        binding.progressCircular.isGone = true
        binding.progressLinear.isVisible = true
        binding.progressLinear.max = ids.size
        val cancelled = AtomicBoolean(false)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.route_update_title)
            .setView(binding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setCancelable(false)
            .show()
        progressDialog = dialog
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            cancelled.set(true)
            it.isEnabled = false
            binding.progress.setText(R.string.route_update_cancelling)
        }
        val total = ids.size
        remoteUpdateJob = viewLifecycleOwner.lifecycleScope.launch {
            var updated = 0
            val failures = ArrayList<String>()
            var currentChanged = false
            for ((i, id) in ids.withIndex()) {
                if (cancelled.get()) break
                binding.progress.text = if (total <= 1) getString(R.string.route_updating) else getString(R.string.route_updating_n, i + 1, total)
                binding.progressLinear.setProgressCompat(i, true)
                updating.add(id)
                adapter.notifyProfileChanged(id)
                val result = withContext(Dispatchers.IO) {
                    val profile = RouteManager.get(id) ?: return@withContext null
                    profile.name to RemoteRouteUpdater.update(profile)
                }
                updating.remove(id)
                adapter.notifyProfileChanged(id)
                if (result == null) continue
                val error = result.second
                if (error == null) {
                    updated++
                    if (id == RouteManager.activeRouteId()) currentChanged = true
                } else {
                    failures.add(result.first + ": " + error)
                }
            }
            dialog.dismiss()
            progressDialog = null
            when {
                cancelled.get() -> message(
                    R.string.route_update_cancelled_title, getString(R.string.route_update_cancelled, updated, total, failures.size)
                )

                failures.isEmpty() -> message(
                    R.string.route_update_complete_title, resources.getQuantityString(R.plurals.route_update_complete, updated, updated)
                )

                else -> message(
                    R.string.route_update_errors_title,
                    getString(R.string.route_update_errors, updated, failures.size, failures.joinToString("\n"))
                )
            }
            if (currentChanged) needReload()
        }
    }

    /** The core's UpdateRuleSets through the service (a {"updated":n,"error":"…"} JSON), off the main thread. */
    private fun updateRuleSets() {
        val service = (activity as? MainActivity)?.connection?.service
        if (!DataStore.serviceState.started || service == null) {
            snackbar(R.string.route_rule_sets_not_running).show()
            return
        }
        if (ruleSetUpdateBusy) return
        ruleSetUpdateBusy = true
        onServiceStateChanged()
        val binding = LayoutProgressListBinding.inflate(layoutInflater)
        binding.progress.setText(R.string.route_rule_sets_running)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.route_rule_sets_title)
            .setView(binding.root)
            .setCancelable(false)
            .show()
        progressDialog = dialog
        viewLifecycleOwner.lifecycleScope.launch {
            val (updated, error) = withContext(Dispatchers.IO) {
                try {
                    val result = JSONObject(service.updateRuleSets())
                    result.optInt("updated") to result.optString("error")
                } catch (e: Exception) {
                    0 to e.readableMessage
                }
            }
            ruleSetUpdateBusy = false
            dialog.dismiss()
            progressDialog = null
            onServiceStateChanged()
            val summary = resources.getQuantityString(R.plurals.route_rule_sets_refreshed, updated, updated)
            message(R.string.route_rule_sets_title, if (error.isEmpty()) summary else summary + "\n\n" + error)
        }
    }

    /** Downloads the repository list (rule-sets and profile bundles), then shows the built-in profiles again. */
    private fun refreshRepository() {
        val binding = LayoutProgressListBinding.inflate(layoutInflater)
        binding.progress.setText(R.string.route_repo_running)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.route_refresh_repo)
            .setView(binding.root)
            .setCancelable(false)
            .show()
        progressDialog = dialog
        viewLifecycleOwner.lifecycleScope.launch {
            val (error, bundles) = withContext(Dispatchers.IO) { RouteRepo.refresh() to RouteRepo.bundles().size }
            dialog.dismiss()
            progressDialog = null
            when {
                error != null -> message(R.string.route_refresh_repo, getString(R.string.route_repo_failed, error))
                bundles == 0 -> message(R.string.route_download_profiles, getString(R.string.route_download_empty))
                else -> downloadProfiles()
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ list

    /**
     * A touch long press picks a row up (dialog_manage_routes.cpp's drag and drop): moved, it reorders the profiles;
     * released in place, a subscription's profile says which group keeps it updated.
     */
    private inner class DragCallback : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {

        override fun isLongPressDragEnabled() = false

        override fun onMove(
            recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
        ): Boolean {
            val from = viewHolder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            adapter.move(from, to)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) adapter.dragging = true
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            if (!adapter.dragging) return
            adapter.dragging = false
            if (!adapter.commitMove()) (viewHolder as? ProfileHolder)?.showOwner()
        }
    }

    private inner class ProfileAdapter : RecyclerView.Adapter<ProfileHolder>() {
        val profiles = ArrayList<RouteProfile>()
        var currentId = 0L
        var dragging = false
        private var moved = false
        private var reloadAfterDrag = false

        /** The names of the groups importing their subscription's routing profile, by id. */
        private var owners: Map<Long, String> = emptyMap()

        init {
            setHasStableIds(true)
        }

        @SuppressLint("NotifyDataSetChanged")
        fun submit(profiles: List<RouteProfile>, currentId: Long, owners: Map<Long, String>) {
            if (dragging) {
                reloadAfterDrag = true
                return
            }
            this.profiles.clear()
            this.profiles.addAll(profiles)
            this.currentId = currentId
            this.owners = owners
            notifyDataSetChanged()
        }

        fun move(from: Int, to: Int) {
            if (from !in profiles.indices || to !in profiles.indices) return
            profiles.add(to, profiles.removeAt(from))
            moved = true
            notifyItemMoved(from, to)
        }

        /** Saves the order a drag left (RoutesRepo::SetRouteProfilesOrder); false when no row moved. */
        fun commitMove(): Boolean {
            val changed = moved
            if (moved) {
                moved = false
                val ids = profiles.map { it.id }
                runOnDefaultDispatcher { RouteManager.setOrder(ids) }
            }
            if (reloadAfterDrag) {
                reloadAfterDrag = false
                reload()
            }
            return changed
        }

        /** "Move up" / "Move down" for keyboards and D-pads. */
        fun step(id: Long, delta: Int) {
            val from = profiles.indexOfFirst { it.id == id }
            val to = from + delta
            if (from < 0 || to !in profiles.indices) return
            move(from, to)
            commitMove()
        }

        /** The name of the group whose subscription keeps [profile] updated, null when none does. */
        fun ownerOf(profile: RouteProfile): String? = owners[profile.source_gid]

        fun setCurrent(id: Long) {
            val old = profiles.indexOfFirst { it.id == currentId }
            currentId = id
            if (old >= 0) notifyItemChanged(old)
            notifyProfileChanged(id)
        }

        fun notifyProfileChanged(id: Long) {
            val index = profiles.indexOfFirst { it.id == id }
            if (index >= 0) notifyItemChanged(index)
        }

        override fun getItemCount() = profiles.size

        override fun getItemId(position: Int) = profiles[position].id

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ProfileHolder(LayoutRouteProfileItemBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: ProfileHolder, position: Int) {
            val profile = profiles[position]
            holder.bind(profile, profile.id == currentId)
        }
    }

    private inner class ProfileHolder(val binding: LayoutRouteProfileItemBinding) : RecyclerView.ViewHolder(binding.root) {

        /** The group keeping the bound profile updated, null when none does. */
        private var owner: String? = null

        fun showOwner() {
            val owner = owner ?: return
            if (isAdded && view != null) snackbar(getString(R.string.route_from_subscription_info, owner)).show()
        }

        fun bind(profile: RouteProfile, current: Boolean) {
            val context = itemView.context
            binding.profileName.text = profile.name
            binding.profileName.setTypeface(null, if (current) Typeface.BOLD else Typeface.NORMAL)
            binding.activeMark.isVisible = current
            binding.profileSummary.text = if (profile.is_raw) getString(R.string.route_raw_summary) else getString(
                R.string.route_item_default_outbound, RouteTexts.outboundName(context, profile.default_outbound_id, emptyMap())
            ) + " · " + resources.getQuantityString(R.plurals.route_item_rules, profile.rules.size, profile.rules.size)
            val owner = adapter.ownerOf(profile)
            this.owner = owner
            val notes = ArrayList<String>()
            if (profile.is_remote) {
                val updated = if (profile.remote_last_update > 0) {
                    getString(R.string.route_item_remote_updated, RouteTexts.dateTime(context, profile.remote_last_update))
                } else {
                    getString(R.string.route_item_remote_never)
                }
                val auto = getString(if (profile.auto_update) R.string.route_item_auto_update_on else R.string.route_item_auto_update_off)
                notes.add("$updated · $auto")
            }
            if (owner != null) notes.add(getString(R.string.route_item_from_subscription, owner))
            binding.profileRemote.isVisible = notes.isNotEmpty()
            binding.profileRemote.text = notes.joinToString("\n")
            binding.updateProgress.isVisible = profile.id in updating
            itemView.setOnClickListener { select(profile) }
            // D-pad long presses cannot drag: the menu's Move up / Move down reorder there.
            itemView.setOnLongClickListener {
                when {
                    it.isInTouchMode -> dragger.startDrag(this)
                    owner != null -> showOwner()
                    else -> return@setOnLongClickListener false
                }
                true
            }
            binding.edit.setOnClickListener { edit(profile.id) }
            binding.options.setOnClickListener { showMenu(it, profile) }
        }

        private fun showMenu(anchor: View, profile: RouteProfile) {
            val popup = PopupMenu(requireContext(), anchor)
            popup.menuInflater.inflate(R.menu.route_item_menu, popup.menu)
            if (!profile.is_remote) popup.menu.removeItem(R.id.action_route_update)
            if (profile.is_raw) {
                popup.menu.findItem(R.id.action_route_edit)?.setTitle(R.string.route_raw_view)
                popup.menu.removeItem(R.id.action_route_clone)
                popup.menu.removeItem(R.id.action_route_share)
                // Android never builds a config from a raw profile.
                popup.menu.removeItem(R.id.action_route_tester)
            }
            if (SagerNet.isTv) {
                // Before Delete, as in the group menu.
                val index = adapter.profiles.indexOfFirst { it.id == profile.id }
                popup.menu.removeItem(R.id.action_route_delete)
                if (index > 0) popup.menu.add(Menu.NONE, R.id.action_move_up, Menu.NONE, R.string.grp_move_up)
                if (index in 0 until adapter.itemCount - 1) {
                    popup.menu.add(Menu.NONE, R.id.action_move_down, Menu.NONE, R.string.grp_move_down)
                }
                popup.menu.add(Menu.NONE, R.id.action_route_delete, Menu.NONE, R.string.delete)
            }
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_route_edit -> edit(profile.id)
                    R.id.action_route_clone -> clone(profile.id)
                    R.id.action_route_share_clipboard -> share(profile.id, qr = false)
                    R.id.action_route_share_qr -> share(profile.id, qr = true)
                    R.id.action_route_update -> runRemoteUpdates(listOf(profile.id))
                    R.id.action_route_tester -> startActivity(
                        Intent(requireContext(), RouteTesterActivity::class.java).putExtra(RouteTesterActivity.EXTRA_ROUTE_ID, profile.id)
                    )

                    R.id.action_move_up -> adapter.step(profile.id, -1)
                    R.id.action_move_down -> adapter.step(profile.id, 1)
                    R.id.action_route_delete -> delete(profile)
                    else -> return@setOnMenuItemClickListener false
                }
                true
            }
            popup.show()
        }
    }
}
