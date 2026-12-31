package io.nekohasekai.sagernet.ui.route

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.DnsServerHistory
import io.nekohasekai.sagernet.database.RouteDnsSettings
import io.nekohasekai.sagernet.database.RouteManager
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.databinding.LayoutRouteAddRuleBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteDnsBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteEndpointItemBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteEndpointsBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteProfileHeaderBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteRawBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteRuleItemBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteRulesTitleBinding
import io.nekohasekai.sagernet.group.RemoteRouteUpdater
import io.nekohasekai.sagernet.ktx.FixedLinearLayoutManager
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.linkSideways
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.pickedSurface
import io.nekohasekai.sagernet.outbound.config.DnsServers
import io.nekohasekai.sagernet.outbound.config.canBeRouteEndpoint
import io.nekohasekai.sagernet.outbound.config.routeEndpointInnerHops
import io.nekohasekai.sagernet.route.OutboundIds
import io.nekohasekai.sagernet.route.RouteDns
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RouteShare
import io.nekohasekai.sagernet.route.RuleEnv
import io.nekohasekai.sagernet.route.RuleIssue
import io.nekohasekai.sagernet.route.RuleSetCatalog
import io.nekohasekai.sagernet.route.RuleType
import io.nekohasekai.sagernet.route.innerHopOwner
import io.nekohasekai.sagernet.route.isEndpointRule
import io.nekohasekai.sagernet.route.nameEndpointRules
import io.nekohasekai.sagernet.route.syncEndpointRules
import io.nekohasekai.sagernet.ui.DnsServerListDialog
import io.nekohasekai.sagernet.ui.EditorActivity
import io.nekohasekai.sagernet.ui.FormIssue
import io.nekohasekai.sagernet.ui.ProfileSelectActivity
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.utils.PackageCache
import io.nekohasekai.sagernet.validation.Empty
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.widget.UndoSnackbarManager
import io.nekohasekai.sagernet.widget.applyListInsets
import io.nekohasekai.sagernet.widget.gatherRows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap
import io.nekohasekai.sagernet.ktx.scrollToPositionAnimated

/**
 * A route profile: name, default outbound, the remote source of a remote profile, its DNS, its endpoints, and the ordered
 * rule list (drag to reorder, swipe to delete, tap to edit in [RouteRuleActivity], tick to enable, long press to select
 * several). Edits stay in memory until Apply.
 */
class RouteProfileActivity : EditorActivity(R.layout.layout_route_profile) {

    companion object {
        const val EXTRA_PROFILE_ID = "id"
        const val EXTRA_REMOTE = "remote"

        /** A new, unsaved profile to start from (RouteJson), e.g. an imported rule list that still needs a name. */
        const val EXTRA_PROFILE_JSON = "profile"

        private const val DISABLED_ALPHA = 0.5f

        /** The payload of a change that rows show without a fade. */
        private val IN_PLACE = Any()
    }

    /** RouteRulesPage::addRule: "Rule N", with the smallest N no rule is named after. */
    private fun nextRuleName(rules: List<RouteRule>): String {
        val taken = rules.mapTo(HashSet()) { it.name }
        var n = 1
        while (getString(R.string.route_rule_default_name, n) in taken) n++
        return getString(R.string.route_rule_default_name, n)
    }

    class EditorModel : ViewModel() {
        var profile: RouteProfile? = null

        /** [profile] as it was stored when the editor read it; null for a new one. */
        var original: RouteProfile? = null
        var servers: Map<Long, String> = emptyMap()
        var appLabels: Map<String, String> = emptyMap()
        var warnings: List<String> = emptyList()
        var dirty = false
        var fetching = false
        var saving = false

        /** The rules picked by long press and taps, all of them in [profile]; the screen selects while there are any. */
        val selected = HashSet<RouteRule>()

        /** The rule-set list the rules' rule_set names are judged against. */
        var catalog: RuleSetCatalog? = null

        /** The problems the name and remote URL fields show now; "" for none. */
        var nameError = ""
        var urlError = ""

        /**
         * RouteDnsEditor: [dnsDraft] holds the custom values, kept while the global ones apply, and [dnsOpened] what
         * the editor opened with, so only servers typed here are remembered. [dnsGlobal] is shown while global applies.
         */
        var dnsCustom = false
        var dnsDraft: RouteDns? = null
        var dnsOpened: RouteDns? = null
        var dnsGlobal: RouteDns? = null
        var dnsObject = false
        var remoteRecent: List<String> = emptyList()
        var directRecent: List<String> = emptyList()
        var remoteDnsError = ""
        var directDnsError = ""

        /** What [fetch] brought, until the screen takes it. */
        val fetched = MutableStateFlow<RouteShare.Imported?>(null)

        fun fetch(url: String) {
            fetching = true
            viewModelScope.launch(Dispatchers.IO) {
                val result = RemoteRouteUpdater.fetch(url)
                // The fetch may have downloaded a newer rule-set list.
                catalog = RouteManager.catalog()
                fetched.value = result
            }
        }
    }

    private class Loaded(
        val profile: RouteProfile,
        val original: RouteProfile?,
        val servers: Map<Long, String>,
        val appLabels: Map<String, String>,
        val dnsGlobal: RouteDns,
        val dnsObject: Boolean,
        val remoteRecent: List<String>,
        val directRecent: List<String>,
    )

    private val model: EditorModel by viewModels()
    private lateinit var list: RecyclerView
    private val headerAdapter = HeaderAdapter()
    private val dnsAdapter = DnsAdapter()
    private val endpointsAdapter = EndpointsAdapter()
    private val titleAdapter = TitleAdapter()
    private val rulesAdapter = RulesAdapter()
    private val footerAdapter = FooterAdapter()
    private val rawAdapter = RawAdapter()
    private lateinit var touchHelper: ItemTouchHelper
    private lateinit var undoManager: UndoSnackbarManager<RouteRule>

    /** RouteItem's ruleMarks: each rule object's issues; an edited rule comes back as a new object. */
    private val issueCache = IdentityHashMap<RouteRule, List<RuleIssue>>()
    private var ruleEnv: RuleEnv? = null

    /** [rule] was picked up at [from]; [block] is the selection it brings along, in list order. */
    private class Drag(val holder: RecyclerView.ViewHolder, val rule: RouteRule, val from: Int, val block: List<RouteRule>) {
        var moved = false

        fun carries(other: RouteRule) = moved && other !== rule && other in block
    }

    private var drag: Drag? = null

    /** The profiles the endpoints and their rules name, as they were when first shown. */
    private var profiles = StoredProfiles()

    private val endpointPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val id = it.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (it.resultCode == RESULT_OK && id > 0L) addEndpoint(id)
    }

    private val ruleEditor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onRuleResult(it.resultCode, it.data)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setUpToolbar(getString(R.string.route_profile_title))
        list = findViewById(R.id.rule_list)
        list.layoutManager = FixedLinearLayoutManager(list)
        list.adapter = ConcatAdapter(
            headerAdapter, dnsAdapter, rawAdapter, endpointsAdapter, titleAdapter, rulesAdapter, footerAdapter
        )
        list.applyListInsets(ime = true)
        undoManager = UndoSnackbarManager(this, rulesAdapter)
        touchHelper = ItemTouchHelper(TouchCallback()).also { it.attachToRecyclerView(list) }
        if (model.profile == null) load()
        if (selecting) showSelection()
        lifecycleScope.launch {
            // Not before RESUMED: the rule editor's result names its rule by index, so it goes into the list first.
            repeatOnLifecycle(Lifecycle.State.RESUMED) { model.fetched.filterNotNull().collect { applyFetched(it) } }
        }
    }

    override val unsaved get() = model.dirty

    override fun snackbarInternal(text: CharSequence): Snackbar =
        Snackbar.make(findViewById(R.id.coordinator), text, Snackbar.LENGTH_LONG)

    override fun onDestroy() {
        // The rule editors this screen opens share the server list; it goes with the screen.
        if (isFinishing) RouteServers.release()
        super.onDestroy()
    }

    private fun load() {
        val id = intent.getLongExtra(EXTRA_PROFILE_ID, 0L)
        val json = intent.getStringExtra(EXTRA_PROFILE_JSON)
        val remote = intent.getBooleanExtra(EXTRA_REMOTE, false)
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                model.catalog = RouteManager.catalog()
                val p = when {
                    id > 0L -> RouteManager.get(id)
                    json != null -> RouteJson.profileFromJson(json).apply { this.id = 0L }
                    else -> RouteProfile().apply { is_remote = remote }
                } ?: return@withContext null
                val original = if (id > 0L) p.copy() else null
                p.syncEndpointRules(profiles)
                nameRules(p)
                Loaded(
                    p,
                    original,
                    RouteServers.names(p.rules.map { it.outbound_id }),
                    appLabels(labelledPackages(p.rules)),
                    RouteDnsSettings.global(),
                    DataStore.useDnsObject,
                    DataStore.remoteDnsHistory,
                    DataStore.directDnsHistory,
                )
            }
            if (loaded == null) {
                finish()
                return@launch
            }
            if (model.profile != null) return@launch
            val p = loaded.profile
            model.profile = p
            model.original = loaded.original
            model.servers = loaded.servers
            model.appLabels = loaded.appLabels
            model.dnsGlobal = loaded.dnsGlobal
            model.dnsObject = loaded.dnsObject
            model.remoteRecent = loaded.remoteRecent
            model.directRecent = loaded.directRecent
            model.dnsCustom = p.custom_dns
            model.dnsDraft = p.dns ?: loaded.dnsGlobal
            model.dnsOpened = model.dnsDraft
            model.dirty = json != null
            // A loaded or imported profile shows its problems at once, a new one as its fields are left.
            if (id > 0L || json != null) {
                markHeader()
                markDns()
            }
            refreshAll()
        }
    }

    private fun nameProblem(p: RouteProfile): String = Validation.required(p.name)

    private fun urlProblem(p: RouteProfile): String =
        if (p.is_remote) Validation.url(p.remote_url, listOf("http", "https"), Empty.Required) else ""

    /** Form::markAll for the header fields. */
    private fun markHeader() {
        val p = model.profile ?: return
        model.nameError = nameProblem(p)
        model.urlError = urlProblem(p)
        headerAdapter.holder?.bindErrors()
    }

    private fun dnsServerProblem(text: String): String = DnsServers.dnsAddressListProblem(text)

    /** RouteDnsEditor::bindTo: the server fields are checked only while custom DNS is chosen. */
    private fun markDns() {
        val draft = model.dnsDraft?.takeIf { model.dnsCustom }
        model.remoteDnsError = draft?.let { dnsServerProblem(it.remoteDns) }.orEmpty()
        model.directDnsError = draft?.let { dnsServerProblem(it.directDns) }.orEmpty()
        dnsAdapter.holder?.bindErrors()
    }

    private val selecting get() = model.selected.isNotEmpty()

    private fun selectedRules(): List<RouteRule> = model.profile?.rules.orEmpty().filter { it in model.selected }

    private fun toggleSelected(rule: RouteRule) {
        if (!model.selected.remove(rule)) model.selected.add(rule)
        selectionChanged()
    }

    private fun endSelection() {
        if (!selecting) return
        model.selected.clear()
        selectionChanged()
    }

    private fun selectionChanged() {
        rulesAdapter.rebind()
        showSelection()
    }

    /** The toolbar counts the selected rules and offers their actions, like the profile list's. */
    private fun showSelection() {
        val count = model.selected.size
        supportActionBar?.apply {
            title = if (selecting) resources.getQuantityString(R.plurals.route_rules_selected, count, count)
            else getString(R.string.route_profile_title)
            setHomeActionContentDescription(if (selecting) R.string.navigation_cancel_selection else 0)
        }
        invalidateOptionsMenu()
    }

    override fun close() {
        if (selecting) endSelection() else super.close()
    }

    private fun setSelectedDisabled(disabled: Boolean) {
        for (rule in selectedRules()) {
            if (rule.isEndpointRule) continue
            rule.disabled = disabled
            issueCache.remove(rule)
        }
        markDirty()
        selectionChanged()
    }

    /** MoveRows (RouteEditorCommon.cpp) to either end of the list. */
    private fun moveSelected(toTop: Boolean) {
        val rules = model.profile?.rules ?: return
        val edge = if (toTop) rules.first() else rules.last()
        val picked = selectedRules()
        val block = if (edge in model.selected) picked else if (toTop) picked + edge else listOf(edge) + picked
        gatherRows(rules, block, edge, rulesAdapter::notifyItemMoved)
        markDirty()
        showSelection()
        list.post { list.scrollToPositionAnimated(rulePosition(if (toTop) 0 else rules.lastIndex)) }
    }

    /** Endpoint rules stay: only removing the endpoint takes its rule away. */
    private fun deleteSelected() {
        val rules = model.profile?.rules ?: return
        val picked = rules.indices.filter { rules[it] in model.selected && !rules[it].isEndpointRule }
        endSelection()
        removeRules(picked)
    }

    private fun exportSelected() {
        val picked = selectedRules().filterNot { it.isEndpointRule }.map { it.copy() }
        lifecycleScope.launch {
            val export = withContext(Dispatchers.IO) { RuleClipboard.export(picked) }
            val count = export.rules.size
            val dropped = picked.size - count
            val notes = ArrayList<String>()
            if (count > 0) {
                if (!SagerNet.trySetPrimaryClip(export.text)) {
                    snackbar(R.string.action_export_err).show()
                    return@launch
                }
                RuleClipboard.setCopied(export)
                notes.add(resources.getQuantityString(R.plurals.profiles_copied, count, count))
            }
            if (dropped > 0) notes.add(resources.getQuantityString(R.plurals.route_export_dropped, dropped, dropped))
            snackbar(notes.joinToString("\n")).show()
        }
    }

    /** The clipboard's rules go after the selected ones, else last. */
    private fun importRules() {
        val after = selectedRules().lastOrNull()
        val text = SagerNet.getClipboardText()
        lifecycleScope.launch {
            val imported = withContext(Dispatchers.IO) { RuleClipboard.read(text) }
            val p = model.profile ?: return@launch
            val rules = imported.rules
            if (rules.isEmpty()) {
                message(R.string.action_import, imported.fatal.ifEmpty { getString(R.string.route_rules_clipboard_none) })
                return@launch
            }
            undoManager.flush()
            endSelection()
            for (rule in rules) {
                // A quick list's rule would start a second list of the same kind.
                rule.type = RuleType.CUSTOM.id
                rule.remote = false
                if (rule.name.isBlank()) rule.name = nextRuleName(p.rules)
            }
            RouteProfile.uniqueNames(rules, p.rules.mapTo(HashSet()) { it.name })
            val at = if (after == null) p.rules.size else p.rules.indexOf(after).let { if (it < 0) p.rules.size else it + 1 }
            p.rules.addAll(at, rules)
            rulesAdapter.notifyItemRangeInserted(at, rules.size)
            countChanged()
            markDirty()
            resolveNames(rules)
            list.post { list.scrollToPositionAnimated(rulePosition(at + rules.lastIndex)) }
            if (imported.warnings.isNotEmpty()) message(R.string.route_import_warnings_title, imported.warnings.joinToString("\n"))
        }
    }

    private fun removeRules(indices: List<Int>) {
        val rules = model.profile?.rules ?: return
        // From the last one on, so each is undone at the index it has now.
        val removed = indices.sortedDescending().map { index ->
            (index to rules.removeAt(index)).also { rulesAdapter.notifyItemRemoved(index) }
        }
        countChanged()
        markDirty()
        undoManager.remove(removed)
    }

    /** The drop of a selected rule brings the other selected ones to it, unless it is back where it started. */
    private fun endDrag(ended: Drag) {
        if (drag !== ended) return
        drag = null
        val rules = model.profile?.rules ?: return
        if (ended.rule in model.selected && rules.indexOf(ended.rule) != ended.from) {
            gatherRows(rules, ended.block.filter { it in model.selected }, ended.rule, rulesAdapter::notifyItemMoved)
        }
        if (ended.moved && (selecting || ended.block.isNotEmpty())) selectionChanged()
    }

    private fun ruleIssues(rule: RouteRule): List<RuleIssue> = issueCache.getOrPut(rule) {
        val env = ruleEnv ?: RuleEnv(model.catalog, StoredProfiles()).also { ruleEnv = it }
        try {
            rule.editorIssues(env)
        } catch (e: Exception) {
            Logs.w(e)
            emptyList()
        }
    }

    /** RouteItem::otherRuleIssues: every rule's issues as `Rule "x" › field`, a list item named by its line. */
    private fun ruleFormIssues(p: RouteProfile): List<FormIssue> = p.rules.flatMap { rule ->
        ruleIssues(rule).map { issue ->
            val label = getString(R.string.validation_route_rule_attr, rule.name, RouteRuleChecks.label(this, issue.attr))
            val line = if (issue.value.isEmpty()) -1 else rule.currentValues(issue.attr).indexOfFirst { it.trim() == issue.value }
            val message = if (line < 0) issue.message else getString(
                R.string.validation_form_line, (line + 1).toString(), RouteRuleChecks.elide(issue.value), issue.message
            )
            FormIssue(issue.severity, label, message)
        }
    }

    /** Scrolls to the first error: the header, the DNS fields, else the first rule that has one. */
    private fun revealFirstError(p: RouteProfile, inHeader: Boolean, inDns: Boolean) {
        val position = when {
            inHeader -> 0
            inDns -> headerAdapter.itemCount
            else -> {
                val index = p.rules.indexOfFirst { rule -> ruleIssues(rule).any { it.severity == Severity.Error } }
                if (index < 0) return
                rulePosition(index)
            }
        }
        list.scrollToPositionAnimated(position)
    }

    private fun rulePosition(index: Int) =
        headerAdapter.itemCount + dnsAdapter.itemCount + rawAdapter.itemCount + endpointsAdapter.itemCount + titleAdapter.itemCount + index

    /** routeItemNameRules(dedupe = true): unnamed custom rules become "Rule N", and a repeated name gets " (2)", " (3)". */
    private fun nameRules(p: RouteProfile) {
        p.nameEndpointRules(profiles)
        for (rule in p.rules) if (rule.type == RuleType.CUSTOM.id && rule.name.isBlank()) rule.name = nextRuleName(p.rules)
        // The remote rules first, to keep the names an update gives them: it finds the ones switched off by name.
        val (remote, local) = p.rules.partition { it.remote }
        val taken = HashSet<String>()
        RouteProfile.uniqueNames(remote, taken)
        RouteProfile.uniqueNames(local, taken)
    }

    private fun appLabels(packages: Collection<String>): Map<String, String> {
        if (packages.isEmpty()) return emptyMap()
        val cache = PackageCache.snapshot()
        return packages.distinct().associateWith { cache.loadLabel(it) }
    }

    /** The packages the rules' summaries name, without the unknown-app entry. */
    private fun labelledPackages(rules: List<RouteRule>): List<String> =
        rules.flatMap { rule -> rule.package_name.filter { it != RouteRule.UNKNOWN_PACKAGE } }

    @SuppressLint("NotifyDataSetChanged")
    private fun refreshAll() {
        headerAdapter.notifyDataSetChanged()
        dnsAdapter.notifyDataSetChanged()
        endpointsAdapter.notifyDataSetChanged()
        titleAdapter.notifyDataSetChanged()
        rulesAdapter.notifyDataSetChanged()
        footerAdapter.notifyDataSetChanged()
        rawAdapter.notifyDataSetChanged()
        invalidateOptionsMenu()
    }

    private fun markDirty() {
        model.dirty = true
    }

    private fun countChanged() = titleAdapter.notifyItemChanged(0)

    private fun editDns(change: (RouteDns) -> RouteDns) {
        val draft = model.dnsDraft ?: return
        model.dnsDraft = change(draft)
        markDirty()
    }

    /** RouteDnsEditor's radio pair: the typed custom values stay in the draft while the global ones apply. */
    private fun setCustomDns(custom: Boolean) {
        if (model.dnsCustom == custom) return
        model.dnsCustom = custom
        markDirty()
        markDns()
        dnsAdapter.holder?.bindMode()
    }

    /**
     * RouteDnsEditor::applyTo: custom_dns follows the choice and dns takes the values, except that an untouched seed
     * stays unstored, so a later switch to custom starts from the global settings of that time. Returns what it stored.
     */
    private fun applyDns(p: RouteProfile): RouteDns? {
        val draft = model.dnsDraft ?: return null
        p.custom_dns = model.dnsCustom
        val values = draft.copy(
            remoteDns = DnsServers.normalizeDnsAddressList(draft.remoteDns),
            directDns = DnsServers.normalizeDnsAddressList(draft.directDns),
        )
        if (!p.custom_dns && p.dns == null && values == model.dnsOpened) return null
        p.dns = values
        return values
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (selecting) {
            menuInflater.inflate(R.menu.route_rule_selection_menu, menu)
            bindSelectionActions(menu)
            return true
        }
        menuInflater.inflate(R.menu.route_profile_menu, menu)
        if (model.profile?.is_raw == true) {
            menu.removeItem(R.id.action_add_rule)
            menu.removeItem(R.id.action_import_rules)
            menu.removeItem(R.id.action_apply)
            menu.removeItem(R.id.action_route_tester)
        }
        return true
    }

    private fun bindSelectionActions(menu: Menu) {
        val rules = model.profile?.rules ?: return
        val picked = rules.indices.filter { rules[it] in model.selected }
        val switchable = picked.map { rules[it] }.filterNot { it.isEndpointRule }
        menu.findItem(R.id.action_selection_delete).isEnabled = switchable.isNotEmpty()
        menu.findItem(R.id.action_selection_enable).isEnabled = switchable.any { it.disabled }
        menu.findItem(R.id.action_selection_disable).isEnabled = switchable.any { !it.disabled }
        menu.findItem(R.id.action_selection_export).isEnabled = switchable.isNotEmpty()
        menu.findItem(R.id.action_selection_move_top).isEnabled = picked.last() >= picked.size
        menu.findItem(R.id.action_selection_move_bottom).isEnabled = picked.first() < rules.size - picked.size
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_add_rule -> addRule()
            R.id.action_apply -> save()
            R.id.action_route_tester -> openTester()
            R.id.action_import_rules -> importRules()
            R.id.action_selection_export -> exportSelected()
            R.id.action_selection_delete -> deleteSelected()
            R.id.action_selection_enable -> setSelectedDisabled(false)
            R.id.action_selection_disable -> setSelectedDisabled(true)
            R.id.action_selection_move_top -> moveSelected(toTop = true)
            R.id.action_selection_move_bottom -> moveSelected(toTop = false)
            R.id.action_selection_all -> {
                model.selected.addAll(model.profile?.rules.orEmpty())
                selectionChanged()
            }

            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    /** Unsaved edits travel along as a draft, so the test walks the rules on screen. */
    private fun openTester() {
        val p = model.profile ?: return
        val intent = Intent(this, RouteTesterActivity::class.java)
        if (model.dirty || p.id <= 0L) {
            val draft = p.copy().apply { name = name.trim() }
            applyDns(draft)
            intent.putExtra(RouteTesterActivity.EXTRA_ROUTE_DRAFT, RouteJson.profileToJson(draft))
        } else {
            intent.putExtra(RouteTesterActivity.EXTRA_ROUTE_ID, p.id)
        }
        startActivity(intent)
    }

    private fun message(title: Int, text: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * RouteItem::accept: the form's gate (name, remote URL, the custom DNS servers, every rule's errors; warnings
     * never block), then the empty-rule filter, and RouteDnsEditor::applyTo.
     */
    override fun save() {
        val p = model.profile ?: return
        if (p.is_raw) return
        if (model.saving) return
        undoManager.flush()
        markHeader()
        markDns()
        val header = ArrayList<FormIssue>()
        if (model.nameError.isNotEmpty()) header.add(FormIssue(Severity.Error, getString(R.string.route_profile_name), model.nameError))
        if (model.urlError.isNotEmpty()) header.add(FormIssue(Severity.Error, getString(R.string.route_profile_url), model.urlError))
        val dnsIssues = ArrayList<FormIssue>()
        if (model.remoteDnsError.isNotEmpty()) dnsIssues.add(FormIssue(Severity.Error, getString(R.string.remote_dns), model.remoteDnsError))
        if (model.directDnsError.isNotEmpty()) dnsIssues.add(FormIssue(Severity.Error, getString(R.string.direct_dns), model.directDnsError))
        val found = ruleFormIssues(p)
        val errors = header + dnsIssues + found.filter { it.severity == Severity.Error }
        if (errors.isNotEmpty()) {
            revealFirstError(p, header.isNotEmpty(), dnsIssues.isNotEmpty())
            ValidationForm.showSummary(this, errors, found.filter { it.severity == Severity.Warning })
            return
        }
        p.name = p.name.trim()
        if (p.is_remote) p.remote_url = p.remote_url.trim()
        // A turned-off custom rule is kept even without conditions; on, the form refused it as catching all traffic.
        val kept = p.rules.filterNot { it.isEmpty() && !(it.disabled && it.type == RuleType.CUSTOM.id) }
        val removed = p.rules.size - kept.size
        val stored = StoredProfiles()
        val gone = p.endpointIds.filter { stored.get(it) == null }
        val toSave = p.copy().apply {
            rules = kept.toMutableList()
            endpointIds = endpointIds - gone.toSet()
            innerHopEndpointIds = innerHopEndpointIds.filter { it in endpointIds }
            syncEndpointRules(stored)
        }
        val opened = model.dnsOpened
        val storedDns = applyDns(toSave)
        model.saving = true
        // Not in the scope of this screen, which a rotation cancels.
        model.viewModelScope.launch {
            try {
                val needsReload = withContext(Dispatchers.IO) {
                    val changed = RemoteRouteUpdater.saveEdited(toSave, model.original)
                    if (storedDns != null && opened != null) {
                        if (storedDns.remoteDns != opened.remoteDns) DnsServerHistory.rememberRemote(storedDns.remoteDns)
                        if (storedDns.directDns != opened.directDns) DnsServerHistory.rememberDirect(storedDns.directDns)
                    }
                    changed && toSave.id == RouteManager.activeRouteId()
                }
                val notes = ArrayList<String>()
                if (removed > 0) notes.add(resources.getQuantityString(R.plurals.route_profile_empty_rules_removed, removed, removed))
                if (gone.isNotEmpty()) notes.add(resources.getQuantityString(R.plurals.route_endpoints_dropped, gone.size, gone.size))
                if (notes.isNotEmpty()) Toast.makeText(this@RouteProfileActivity, notes.joinToString("\n"), Toast.LENGTH_SHORT).show()
                finish()
                if (needsReload) needReload()
            } finally {
                model.saving = false
            }
        }
    }

    private fun pickEndpoint() {
        val listed = model.profile?.endpointIds ?: return
        endpointPicker.launch(
            Intent(this, ProfileSelectActivity::class.java).putExtra(ProfileSelectActivity.EXTRA_ROUTE_ENDPOINTS, listed.toLongArray())
        )
    }

    private fun addEndpoint(id: Long) {
        // The picker may show a profile that was changed since this screen first read it.
        profiles = StoredProfiles()
        changeEndpoints { if (id !in endpointIds) endpointIds = endpointIds + id }
        endpointsAdapter.notifyItemChanged(0, IN_PLACE)
    }

    private fun removeEndpoint(id: Long) {
        changeEndpoints {
            endpointIds = endpointIds - id
            innerHopEndpointIds = innerHopEndpointIds - id
        }
        endpointsAdapter.notifyItemChanged(0, IN_PLACE)
    }

    /** RouteItem::syncEndpointRules: [change] to the endpoints, and the same to their rules in the list. */
    private fun changeEndpoints(change: RouteProfile.() -> Unit) {
        val p = model.profile ?: return
        undoManager.flush()
        endSelection()
        p.change()
        val before = p.rules
        p.syncEndpointRules(profiles)
        p.nameEndpointRules(profiles)
        val targets = p.rules.filter { it.isEndpointRule }.map { it.outbound_id }
        model.servers = model.servers + targets.mapNotNull { id -> profiles.get(id)?.let { id to it.displayName() } }
        val now = p.rules.toHashSet()
        for (i in before.indices.reversed()) if (before[i] !in now) rulesAdapter.notifyItemRemoved(i)
        val kept = before.count { it in now }
        if (p.rules.size > kept) rulesAdapter.notifyItemRangeInserted(kept, p.rules.size - kept)
        rulesAdapter.rebind()
        countChanged()
        markDirty()
    }

    /** RouteEndpointPanel.cpp: an endpoint rule has nothing to edit. */
    private fun showEndpointRule(rule: RouteRule) {
        val p = model.profile ?: return
        val owner = p.innerHopOwner(rule.outbound_id, profiles)
        val text = listOfNotNull(
            getString(R.string.route_endpoint_rule_message),
            owner?.let { getString(R.string.route_endpoint_rule_inner, RouteTexts.outboundName(this, it, model.servers)) },
            getString(R.string.route_endpoint_rule_note),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(rule.name)
            .setMessage(text.joinToString("\n\n"))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun addRule() {
        val p = model.profile ?: return
        undoManager.flush()
        endSelection()
        val rule = RouteRule().apply { name = nextRuleName(p.rules) }
        ruleEditor.launch(Intent(this, RouteRuleActivity::class.java).apply {
            putExtra(RouteRuleActivity.EXTRA_RULE, RouteJson.ruleToJson(rule))
            putExtra(RouteRuleActivity.EXTRA_INDEX, -1)
        })
    }

    private fun editRule(index: Int) {
        val rule = model.profile?.rules?.getOrNull(index) ?: return
        if (rule.isEndpointRule) return showEndpointRule(rule)
        undoManager.flush()
        ruleEditor.launch(Intent(this, RouteRuleActivity::class.java).apply {
            putExtra(RouteRuleActivity.EXTRA_RULE, RouteJson.ruleToJson(rule))
            putExtra(RouteRuleActivity.EXTRA_INDEX, index)
        })
    }

    private fun onRuleResult(code: Int, data: Intent?) {
        val p = model.profile ?: return
        if (data == null) return
        val index = data.getIntExtra(RouteRuleActivity.EXTRA_INDEX, -1)
        when (code) {
            RESULT_OK -> {
                val rule = RouteJson.ruleFromJson(data.getStringExtra(RouteRuleActivity.EXTRA_RULE))
                if (index in p.rules.indices) {
                    if (rule.name.isBlank()) rule.name = nextRuleName(p.rules)
                    p.rules[index] = rule
                    rulesAdapter.notifyItemChanged(index)
                } else {
                    if (rule.name.isBlank()) rule.name = nextRuleName(p.rules)
                    p.rules.add(rule)
                    rulesAdapter.notifyItemInserted(p.rules.size - 1)
                    countChanged()
                    list.post { list.scrollToPositionAnimated(list.adapter!!.itemCount - 1) }
                }
                markDirty()
                resolveNames(listOf(rule))
            }

            RouteRuleActivity.RESULT_DELETE -> if (index in p.rules.indices) removeRules(listOf(index))
        }
    }

    /** Loads the server and app names changed [rules] show but the editor does not know yet. */
    private fun resolveNames(rules: List<RouteRule>) {
        val unknown = rules.map { it.outbound_id }.filter { it > 0 && it !in model.servers }
        val packages = labelledPackages(rules).filter { it !in model.appLabels }
        if (unknown.isEmpty() && packages.isEmpty()) return
        lifecycleScope.launch {
            val (servers, labels) = withContext(Dispatchers.IO) { RouteServers.names(unknown) to appLabels(packages) }
            model.servers = model.servers + servers
            model.appLabels = model.appLabels + labels
            rulesAdapter.notifyItemRangeChanged(0, rulesAdapter.itemCount)
        }
    }

    private fun fetch() {
        val p = model.profile ?: return
        val problem = Validation.url(p.remote_url, listOf("http", "https"), Empty.Required)
        if (problem.isNotEmpty()) {
            model.urlError = problem
            headerAdapter.holder?.bindErrors()
            message(R.string.route_profile_invalid_url_title, getString(R.string.route_profile_invalid_url))
            return
        }
        if (p.rules.none { it.remote }) {
            doFetch()
            return
        }
        confirmAction(
            getString(R.string.confirm_replace_rules),
            getString(R.string.route_profile_fetch_confirm),
            R.string.confirm_replace,
        ) { doFetch() }
    }

    private fun doFetch() {
        model.fetch(model.profile?.remote_url ?: return)
        headerAdapter.holder?.bindRemoteState()
    }

    /** The editor's "Fetch" (RouteItem.cpp): the fetched rules replace the remote ones; local rules and the typed name stay. */
    private fun applyFetched(fetched: RouteShare.Imported) {
        val p = model.profile ?: return
        model.fetched.value = null
        model.fetching = false
        val remote = fetched.profile
        if (remote == null) {
            headerAdapter.holder?.bindRemoteState()
            message(R.string.route_profile_fetch_failed, fetched.fatal)
            return
        }
        undoManager.flush()
        endSelection()
        RemoteRouteUpdater.adopt(p, remote)
        nameRules(p)
        model.warnings = fetched.warnings
        ruleEnv = null
        issueCache.clear()
        markDirty()
        refreshAll()
        resolveNames(p.rules)
        val loaded = getString(R.string.route_profile_fetched, p.rules.count { it.remote })
        if (fetched.warnings.isEmpty()) message(R.string.route_profile_fetched_title, loaded)
        else message(R.string.route_profile_fetched_warnings_title, loaded + "\n\n" + fetched.warnings.joinToString("\n"))
    }

    private fun TextInputLayout.showError(message: String) {
        if (message.isEmpty()) isErrorEnabled = false else error = message
    }

    private inner class HeaderAdapter : RecyclerView.Adapter<HeaderHolder>() {
        var holder: HeaderHolder? = null

        override fun getItemCount() = if (model.profile == null) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            HeaderHolder(LayoutRouteProfileHeaderBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: HeaderHolder, position: Int) {
            this.holder = holder
            holder.bind()
        }
    }

    private inner class HeaderHolder(val binding: LayoutRouteProfileHeaderBinding) : RecyclerView.ViewHolder(binding.root) {
        private var updating = false

        private val chips = mapOf(
            R.id.outbound_proxy to OutboundIds.PROXY,
            R.id.outbound_direct to OutboundIds.DIRECT,
            R.id.outbound_block to OutboundIds.BLOCK,
            R.id.outbound_warp to OutboundIds.WARP_BYPASS,
        )

        init {
            binding.outboundProxy.text = OutboundIds.toName(OutboundIds.PROXY)
            binding.outboundDirect.text = OutboundIds.toName(OutboundIds.DIRECT)
            binding.outboundBlock.text = OutboundIds.toName(OutboundIds.BLOCK)
            binding.outboundWarp.text = getString(R.string.route_outbound_no_exit)
            TooltipCompat.setTooltipText(binding.outboundWarp, getString(R.string.route_outbound_no_exit_hint))
            // Validation::Form: typing clears a field's mark, leaving the field checks it again.
            binding.name.doAfterTextChanged {
                if (updating) return@doAfterTextChanged
                model.profile?.name = it?.toString().orEmpty()
                markDirty()
                model.nameError = ""
                bindErrors()
            }
            binding.url.doAfterTextChanged {
                if (updating) return@doAfterTextChanged
                model.profile?.remote_url = it?.toString().orEmpty()
                markDirty()
                model.urlError = ""
                bindErrors()
            }
            binding.name.setOnFocusChangeListener { _, focused ->
                val p = model.profile
                if (!focused && p != null) {
                    model.nameError = nameProblem(p)
                    bindErrors()
                }
            }
            binding.url.setOnFocusChangeListener { _, focused ->
                val p = model.profile
                if (!focused && p != null) {
                    model.urlError = urlProblem(p)
                    bindErrors()
                }
            }
            binding.autoUpdate.setOnCheckedChangeListener { _, checked ->
                if (updating) return@setOnCheckedChangeListener
                model.profile?.auto_update = checked
                markDirty()
            }
            binding.defaultOutbound.setOnCheckedStateChangeListener { _, ids ->
                if (updating) return@setOnCheckedStateChangeListener
                val outbound = ids.firstOrNull()?.let { chips[it] } ?: return@setOnCheckedStateChangeListener
                model.profile?.default_outbound_id = outbound
                markDirty()
            }
            binding.fetch.setOnClickListener { fetch() }
        }

        fun bind() {
            val p = model.profile ?: return
            updating = true
            if (binding.name.text?.toString() != p.name) binding.name.setText(p.name)
            val chip = chips.entries.firstOrNull { it.value == p.default_outbound_id }?.key ?: R.id.outbound_proxy
            binding.defaultOutbound.check(chip)
            binding.remoteGroup.isVisible = p.is_remote
            if (binding.url.text?.toString() != p.remote_url) binding.url.setText(p.remote_url)
            binding.autoUpdate.isChecked = p.auto_update
            updating = false
            // A shown mark follows a value set from code, e.g. the name a fetch filled in.
            if (model.nameError.isNotEmpty()) model.nameError = nameProblem(p)
            if (model.urlError.isNotEmpty()) model.urlError = urlProblem(p)
            bindErrors()
            bindRemoteState()
            bindReadOnly(p)
        }

        fun bindErrors() {
            binding.nameLayout.showError(model.nameError)
            binding.urlLayout.showError(model.urlError)
        }

        /** A desktop raw profile is shown, never edited. */
        private fun bindReadOnly(p: RouteProfile) {
            binding.name.isEnabled = !p.is_raw
            for (i in 0 until binding.defaultOutbound.childCount) binding.defaultOutbound.getChildAt(i).isEnabled = !p.is_raw
        }

        fun bindRemoteState() {
            val p = model.profile ?: return
            binding.lastUpdate.text = if (p.remote_last_update > 0) {
                getString(R.string.route_profile_last_update, RouteTexts.dateTime(this@RouteProfileActivity, p.remote_last_update))
            } else {
                getString(R.string.route_profile_never_updated)
            }
            binding.fetch.isEnabled = !model.fetching
            binding.fetch.setText(if (model.fetching) R.string.route_profile_fetching else R.string.route_profile_fetch)
            binding.warnings.isVisible = model.warnings.isNotEmpty()
            binding.warnings.text = model.warnings.joinToString("\n")
        }
    }

    /**
     * RouteDnsEditor (RouteDnsEditor.cpp), the desktop editor's DNS tab. While the global settings apply, the fields
     * give way to the global servers in one line instead of showing them disabled.
     */
    private inner class DnsAdapter : RecyclerView.Adapter<DnsHolder>() {
        var holder: DnsHolder? = null

        override fun getItemCount() = if (model.profile == null || model.profile?.is_raw == true) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            DnsHolder(LayoutRouteDnsBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: DnsHolder, position: Int) {
            this.holder = holder
            holder.bind()
        }
    }

    private inner class DnsHolder(val binding: LayoutRouteDnsBinding) : RecyclerView.ViewHolder(binding.root) {
        private var updating = false
        private val finalChips: Map<Int, String>

        init {
            val entries = resources.getStringArray(R.array.dns_final_out_entries)
            val values = resources.getStringArray(R.array.dns_final_out_values)
            binding.finalAuto.text = entries[0]
            binding.finalRemote.text = entries[1]
            binding.finalDirect.text = entries[2]
            finalChips = mapOf(R.id.final_auto to values[0], R.id.final_remote to values[1], R.id.final_direct to values[2])

            binding.mode.setOnCheckedChangeListener { _, id ->
                if (!updating) setCustomDns(id == R.id.mode_custom)
            }
            bindServer(binding.remoteDnsLayout, binding.remoteDns, remote = true)
            bindServer(binding.directDnsLayout, binding.directDns, remote = false)
            binding.remoteDnsDisableIpv6.onToggle { dns, on -> dns.copy(remoteDnsDisableIpv6 = on) }
            binding.directDnsDisableIpv6.onToggle { dns, on -> dns.copy(directDnsDisableIpv6 = on) }
            binding.enableDnsRouting.onToggle { dns, on -> dns.copy(enableDnsRouting = on) }
            binding.enableFakedns.onToggle { dns, on -> dns.copy(fakeDns = on) }
            binding.fakeipDisableIpv6.onToggle { dns, on -> dns.copy(fakeIpDisableIpv6 = on) }
            binding.finalOut.setOnCheckedStateChangeListener { _, ids ->
                if (updating) return@setOnCheckedStateChangeListener
                val value = ids.firstOrNull()?.let { finalChips[it] } ?: return@setOnCheckedStateChangeListener
                editDns { it.copy(dnsFinalOut = value) }
            }
            // The desktop's tooltips.
            TooltipCompat.setTooltipText(binding.remoteDnsDisableIpv6, getString(R.string.dns_disable_ipv6_sum))
            TooltipCompat.setTooltipText(binding.directDnsDisableIpv6, getString(R.string.dns_disable_ipv6_sum))
            TooltipCompat.setTooltipText(binding.finalAuto, getString(R.string.dns_final_auto_sum))
            TooltipCompat.setTooltipText(binding.enableDnsRouting, getString(R.string.dns_routing_message))
            TooltipCompat.setTooltipText(binding.enableFakedns, getString(R.string.fakedns_message))
            TooltipCompat.setTooltipText(binding.fakeipDisableIpv6, getString(R.string.fakeip_disable_ipv6_sum))
        }

        /** RouteDnsEditor's DnsServerListEdit, opened from the read-only field; the direct list notes its first server. */
        private fun bindServer(layout: TextInputLayout, field: TextView, remote: Boolean) {
            val open = View.OnClickListener {
                val draft = model.dnsDraft ?: return@OnClickListener
                DnsServerListDialog(
                    this@RouteProfileActivity,
                    layout.hint,
                    if (remote) draft.remoteDns else draft.directDns,
                    if (remote) DnsServerHistory.REMOTE_PRESETS else DnsServerHistory.DIRECT_PRESETS,
                    if (remote) model.remoteRecent else model.directRecent,
                    primaryNote = !remote,
                ) { value ->
                    editDns { dns -> if (remote) dns.copy(remoteDns = value) else dns.copy(directDns = value) }
                    markDns()
                    bind()
                }.show()
            }
            field.setOnClickListener(open)
            layout.setEndIconOnClickListener(open)
        }

        private fun CompoundButton.onToggle(change: (RouteDns, Boolean) -> RouteDns) {
            setOnCheckedChangeListener { _, checked ->
                if (updating) return@setOnCheckedChangeListener
                editDns { change(it, checked) }
                bindMode()
            }
        }

        fun bind() {
            val draft = model.dnsDraft ?: return
            updating = true
            binding.mode.check(if (model.dnsCustom) R.id.mode_custom else R.id.mode_global)
            if (binding.remoteDns.text.toString() != draft.remoteDns) binding.remoteDns.setText(draft.remoteDns)
            binding.remoteDnsDisableIpv6.isChecked = draft.remoteDnsDisableIpv6
            if (binding.directDns.text.toString() != draft.directDns) binding.directDns.setText(draft.directDns)
            binding.directDnsDisableIpv6.isChecked = draft.directDnsDisableIpv6
            binding.finalOut.check(finalChips.entries.firstOrNull { it.value == draft.dnsFinalOut }?.key ?: R.id.final_auto)
            binding.enableDnsRouting.isChecked = draft.enableDnsRouting
            binding.enableFakedns.isChecked = draft.fakeDns
            binding.fakeipDisableIpv6.isChecked = draft.fakeIpDisableIpv6
            updating = false
            bindMode()
            bindErrors()
        }

        /** RouteDnsEditor::syncState. */
        fun bindMode() {
            val custom = model.dnsCustom
            binding.fields.isVisible = custom
            binding.globalServers.isVisible = !custom
            binding.objectNote.isVisible = !custom && model.dnsObject
            model.dnsGlobal?.let { binding.globalServers.text = getString(R.string.route_dns_global_servers, it.remoteDns, it.directDns) }
            binding.fakeipDisableIpv6.isEnabled = model.dnsDraft?.fakeDns == true
        }

        fun bindErrors() {
            binding.remoteDnsLayout.showError(model.remoteDnsError)
            binding.directDnsLayout.showError(model.directDnsError)
        }
    }

    /** RouteEndpointPanel.cpp: the profiles started together with this routing profile. */
    private inner class EndpointsAdapter : RecyclerView.Adapter<EndpointsHolder>() {
        override fun getItemCount() = if (model.profile == null || model.profile?.is_raw == true) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            EndpointsHolder(LayoutRouteEndpointsBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: EndpointsHolder, position: Int) = holder.bind()
    }

    private inner class EndpointsHolder(val binding: LayoutRouteEndpointsBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.add.setOnClickListener { pickEndpoint() }
        }

        fun bind() {
            val p = model.profile ?: return
            binding.items.removeAllViews()
            for (id in p.endpointIds) {
                val item = LayoutRouteEndpointItemBinding.inflate(layoutInflater, binding.items, true)
                val outbound = profiles.get(id)
                val usable = profiles.canBeRouteEndpoint(id)
                item.endpointName.text = outbound?.displayName() ?: getString(R.string.route_endpoint_missing, id)
                item.endpointType.isVisible = outbound != null
                item.endpointType.text = listOfNotNull(
                    outbound?.displayType(), getString(R.string.route_endpoint_unusable).takeIf { !usable }
                ).joinToString(" · ")
                val shown = if (outbound == null) item.endpointName else item.endpointType
                if (!usable) shown.setTextColor(ValidationForm.colorOf(this@RouteProfileActivity, Severity.Error))
                item.remove.setOnClickListener { removeEndpoint(id) }
                item.innerHops.isVisible = profiles.routeEndpointInnerHops(id).isNotEmpty()
                item.innerHops.isChecked = id in p.innerHopEndpointIds
                TooltipCompat.setTooltipText(item.innerHops, getString(R.string.route_endpoint_inner_hops_hint))
                item.innerHops.setOnCheckedChangeListener { _, on ->
                    changeEndpoints { innerHopEndpointIds = if (on) innerHopEndpointIds + id else innerHopEndpointIds - id }
                }
            }
        }
    }

    /** The desktop raw route, read-only. */
    private inner class RawAdapter : RecyclerView.Adapter<RawHolder>() {
        override fun getItemCount() = if (model.profile?.is_raw == true) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            RawHolder(LayoutRouteRawBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: RawHolder, position: Int) {
            val p = model.profile ?: return
            holder.binding.notice.setText(R.string.route_raw_notice)
            holder.binding.rawScroll.isVisible = true
            holder.binding.rawRoute.text = p.raw_route
        }
    }

    private class RawHolder(val binding: LayoutRouteRawBinding) : RecyclerView.ViewHolder(binding.root)

    private inner class TitleAdapter : RecyclerView.Adapter<TitleHolder>() {
        override fun getItemCount() = if (model.profile == null || model.profile?.is_raw == true) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            TitleHolder(LayoutRouteRulesTitleBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: TitleHolder, position: Int) {
            holder.binding.title.text = getString(R.string.route_profile_rules, model.profile?.rules?.size ?: 0)
        }
    }

    private class TitleHolder(val binding: LayoutRouteRulesTitleBinding) : RecyclerView.ViewHolder(binding.root)

    private inner class RulesAdapter : RecyclerView.Adapter<RuleHolder>(), UndoSnackbarManager.Interface<RouteRule> {

        override fun getItemCount() = model.profile?.rules?.size ?: 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            RuleHolder(LayoutRouteRuleItemBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: RuleHolder, position: Int) {
            holder.bind(model.profile!!.rules[position])
        }

        fun rebind() = notifyItemRangeChanged(0, itemCount, IN_PLACE)

        override fun undo(actions: List<Pair<Int, RouteRule>>) {
            val rules = model.profile?.rules ?: return
            for ((index, rule) in actions) {
                val at = index.coerceIn(0, rules.size)
                rules.add(at, rule)
                notifyItemInserted(at)
            }
            countChanged()
            markDirty()
            if (selecting) showSelection()
        }

        override fun commit(actions: List<Pair<Int, RouteRule>>) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class RuleHolder(val binding: LayoutRouteRuleItemBinding) : RecyclerView.ViewHolder(binding.root) {
        private val surface = binding.root.cardBackgroundColor.defaultColor

        val removable get() = model.profile?.rules?.getOrNull(bindingAdapterPosition)?.isEndpointRule == false

        init {
            binding.root.setOnClickListener {
                val index = bindingAdapterPosition
                val rule = model.profile?.rules?.getOrNull(index) ?: return@setOnClickListener
                if (selecting) toggleSelected(rule) else editRule(index)
            }
            binding.root.setOnLongClickListener {
                val rule = model.profile?.rules?.getOrNull(bindingAdapterPosition)
                // The drag handle held still is a long press too.
                if (rule == null || drag != null) return@setOnLongClickListener false
                toggleSelected(rule)
                true
            }
            binding.dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) touchHelper.startDrag(this)
                false
            }
            // RouteItem.cpp:274-283: restyled in place, the list is not rebuilt.
            binding.ruleEnabled.setOnClickListener {
                val rule = model.profile?.rules?.getOrNull(bindingAdapterPosition) ?: return@setOnClickListener
                rule.disabled = !binding.ruleEnabled.isChecked
                markDirty()
                bindDisabled(rule)
                // A disabled rule only warns.
                issueCache.remove(rule)
                bindIssues(ruleIssues(rule))
            }
            linkSideways(listOf(binding.root, binding.ruleEnabled))
        }

        fun bind(rule: RouteRule) {
            binding.ruleName.text = rule.name
            binding.ruleAction.text = RouteTexts.ruleAction(this@RouteProfileActivity, rule, model.servers)
            binding.ruleSummary.text = if (rule.isEndpointRule) {
                val owner = model.profile?.innerHopOwner(rule.outbound_id, profiles)
                    ?.let { RouteTexts.outboundName(this@RouteProfileActivity, it, model.servers) }
                RouteTexts.endpointConditions(this@RouteProfileActivity, owner)
            } else {
                RouteTexts.ruleConditions(this@RouteProfileActivity, rule, model.appLabels)
            }
            binding.ruleEnabled.visibility = when {
                selecting -> View.GONE
                rule.isEndpointRule -> View.INVISIBLE
                else -> View.VISIBLE
            }
            binding.ruleEnabled.isChecked = !rule.disabled
            bindDisabled(rule)
            bindIssues(ruleIssues(rule))
            bindSelected(rule)
        }

        private fun bindSelected(rule: RouteRule) {
            val picked = rule in model.selected
            binding.selectCheck.isVisible = selecting
            binding.selectCheck.isChecked = picked
            binding.root.isSelected = picked
            binding.root.setCardBackgroundColor(if (picked) pickedSurface(surface) else surface)
            binding.root.alpha = if (drag?.carries(rule) == true) DISABLED_ALPHA else 1f
        }

        /** routeItemShowDisabled: a disabled rule is muted and says what that means. */
        private fun bindDisabled(rule: RouteRule) {
            val disabled = rule.disabled && !rule.isEndpointRule
            val alpha = if (disabled) DISABLED_ALPHA else 1f
            binding.ruleName.alpha = alpha
            binding.ruleAction.alpha = alpha
            binding.ruleSummary.alpha = alpha
            binding.ruleDisabled.isVisible = disabled
        }

        /** RouteItem::applyRuleMarks: the worst issue's icon, and that issue in its colour. */
        private fun bindIssues(issues: List<RuleIssue>) {
            val first = issues.firstOrNull { it.severity == Severity.Error } ?: issues.firstOrNull()
            binding.issueIcon.isVisible = first != null
            binding.ruleIssue.isVisible = first != null
            if (first == null) return
            val color = ValidationForm.colorOf(this@RouteProfileActivity, first.severity)
            binding.issueIcon.setImageResource(
                if (first.severity == Severity.Error) R.drawable.ic_json_error else R.drawable.ic_baseline_warning_24
            )
            binding.issueIcon.setColorFilter(color)
            var text = RouteRuleChecks.describe(this@RouteProfileActivity, first)
            if (issues.size > 1) text += " " + resources.getQuantityString(R.plurals.validation_import_more, issues.size - 1, issues.size - 1)
            binding.ruleIssue.text = text
            binding.ruleIssue.setTextColor(color)
        }
    }

    private inner class FooterAdapter : RecyclerView.Adapter<FooterHolder>() {
        override fun getItemCount() = if (model.profile == null || model.profile?.is_raw == true) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            FooterHolder(LayoutRouteAddRuleBinding.inflate(layoutInflater, parent, false)).also { holder ->
                holder.binding.root.setOnClickListener { addRule() }
            }

        override fun onBindViewHolder(holder: FooterHolder, position: Int) {
        }
    }

    private class FooterHolder(val binding: LayoutRouteAddRuleBinding) : RecyclerView.ViewHolder(binding.root)

    private inner class TouchCallback : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START or ItemTouchHelper.END
    ) {
        override fun isLongPressDragEnabled() = false

        override fun getDragDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) =
            if (viewHolder is RuleHolder) super.getDragDirs(recyclerView, viewHolder) else 0

        override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) =
            if (viewHolder is RuleHolder && !selecting && viewHolder.removable) super.getSwipeDirs(recyclerView, viewHolder) else 0

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState != ItemTouchHelper.ACTION_STATE_DRAG || viewHolder == null) return
            // The rule dropped last may still be gliding into place.
            drag?.let(::endDrag)
            val index = viewHolder.bindingAdapterPosition
            val rule = model.profile?.rules?.getOrNull(index) ?: return
            drag = Drag(viewHolder, rule, index, if (rule in model.selected) selectedRules() else emptyList())
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            val ended = drag?.takeIf { it.holder === viewHolder } ?: return
            // Called during a layout when the dragged row is detached, and rows cannot be notified then.
            if (recyclerView.isComputingLayout) recyclerView.post { endDrag(ended) } else endDrag(ended)
        }

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            if (target !is RuleHolder) return false
            val rules = model.profile?.rules ?: return false
            val from = viewHolder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            rules.add(to, rules.removeAt(from))
            rulesAdapter.notifyItemMoved(from, to)
            markDirty()
            drag?.takeIf { !it.moved }?.let {
                it.moved = true
                if (it.block.size > 1) rulesAdapter.rebind()
            }
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val index = viewHolder.bindingAdapterPosition
            if (index != RecyclerView.NO_POSITION) removeRules(listOf(index))
        }
    }
}
