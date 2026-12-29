package io.nekohasekai.sagernet.ui.profile

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.LayoutRes
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.ui.GroupSettingsActivity
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ui.confirmDeleteProfiles
import io.nekohasekai.sagernet.ui.deleteMessage
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.QuickToggleShortcut
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SettingsMapper
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.link.Hosts
import io.nekohasekai.sagernet.ui.EditorActivity
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.ui.iplist.EndpointSourceSection
import io.nekohasekai.sagernet.ui.json.JsonEditorActivity
import io.nekohasekai.sagernet.ui.json.ProfileJson
import io.nekohasekai.sagernet.ui.profiles.SelectionMode
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.widget.ListListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The profile editor: the entity's [Outbound] is loaded into the profile cache store by `T.init()`, edited through
 * the preference screen, read back by `T.serialize()` and stored with `ProxyEntity.putOutbound`.
 */
@Suppress("UNCHECKED_CAST")
abstract class ProfileSettingsActivity<T : Outbound>(
    @LayoutRes resId: Int = R.layout.layout_config_settings,
) : EditorActivity(resId), OnPreferenceDataStoreChangeListener {

    companion object {
        const val EXTRA_PROFILE_ID = "id"

        /** Profile cache key holding the whole ExportToJson while the "Edit as JSON" editor is open. */
        const val KEY_RAW_JSON = "serverRawJson"
    }

    abstract fun createEntity(): T
    abstract fun T.init()
    abstract fun T.serialize()

    /** Whether the "Edit as JSON" action (the whole ExportToJson in the JSON editor) is offered. */
    protected open val supportsRawJson: Boolean = true

    val proxyEntity by lazy { SagerDatabase.proxyDao.getById(DataStore.editingId) }

    /** What a recreated screen (a rotation) goes on with, besides the fields in the profile cache store. */
    class EditorModel : ViewModel() {
        var outbound: Outbound? = null
    }

    private val model: EditorModel by viewModels()

    /** Set when the preference screen is rebuilt from edited JSON, so the rebuilt screen starts dirty. */
    private var dirtyAfterRebuild = false
    private var endpointSection: EndpointSourceSection? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val kept = DataStore.profileCacheStore.restoreFrom(savedInstanceState, KEY_RAW_JSON)
        super.onCreate(if (kept) savedInstanceState else null)
        setUpToolbar(getString(R.string.profile_config))
        DataStore.editedProfile = intent.getLongExtra(EXTRA_PROFILE_ID, 0L)
        // Also for a screen that was left before it had loaded.
        if (supportFragmentManager.findFragmentById(R.id.settings) == null) load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        DataStore.profileCacheStore.saveTo(outState)
    }

    private fun load() {
        DataStore.editingId = intent.getLongExtra(EXTRA_PROFILE_ID, 0L)
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val entity = if (DataStore.editingId == 0L) null else proxyEntity ?: return@withContext false
                DataStore.editingGroup = entity?.groupId ?: DataStore.currentGroupId()
                val new = createEntity()
                val outbound = (entity?.outbound ?: new) as T
                if (!new.javaClass.isInstance(outbound)) return@withContext false
                model.outbound = outbound
                outbound.init()
                EndpointSourceSection.load(entity, DataStore.editingGroup, outbound)
                HandshakeRow.load(entity)
                true
            }
            if (found) showFields() else finish()
        }
    }

    private fun showFields() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings, MyPreferenceFragmentCompat())
            .commitNowAllowingStateLoss()
    }

    /** The outbound under edit: a fresh one for a new profile, the entity's parsed one otherwise. */
    protected fun ensureEditingOutbound(): T {
        (model.outbound as T?)?.let { return it }
        val outbound = if (DataStore.editingId == 0L) createEntity() else (proxyEntity?.outbound as? T) ?: createEntity()
        model.outbound = outbound
        return outbound
    }

    /** The screen's validation form; null until the preferences are created. */
    protected var form: ValidationForm? = null

    private val validationContext by lazy { SettingsMapper.buildContext() }

    /** Issue.field (the desktop key) → this screen's preference key, where [ValidationForm.keyFor] cannot tell. */
    protected open fun issueKey(field: String): String? = null

    /** The setting [field] names inside a row that edits a whole JSON object; empty for any other row. */
    protected open fun issueDetail(field: String): String = ""

    /**
     * The editor's own checks (the desktop's bindValidation): text the model no longer sees once parsed, and the
     * editor-only rules. [validationOutbound]'s Validate already covers everything the model checks.
     */
    protected open fun ValidationForm.bindValidation() {}

    /** A copy of the outbound with the screen's pending edits, for Validate; never saved. */
    protected open fun validationOutbound(): T {
        val copy = createEntity()
        copy.parseFromJson(ensureEditingOutbound().exportToJson())
        copy.serialize()
        return copy
    }

    /**
     * Everything on the screen that [validationOutbound]'s Validate reads, for a screen whose check is costly: its
     * issues are kept while this stays equal. Null (the default) validates on every check.
     */
    protected open fun validationInputs(): Any? = null

    private var modelCache: Pair<Any, List<Issue>>? = null

    private fun modelIssues(): List<Issue> {
        val inputs = validationInputs()
        modelCache?.let { (cachedInputs, cached) -> if (inputs != null && cachedInputs == inputs) return cached }
        val issues = ArrayList<Issue>()
        try {
            validationOutbound().validate(issues, validationContext)
        } catch (e: Exception) {
            Logs.w(e)
        }
        modelCache = inputs?.let { it to issues }
        return issues
    }

    private fun attachValidation(fragment: PreferenceFragmentCompat) {
        modelCache = null
        val validation = ValidationForm(fragment)
        // As on the desktop, an error on a field without a row still blocks saving; the JSON editor reaches it.
        if (supportsRawJson) validation.unplacedFix = getString(R.string.edit_as_json)
        validation.addModelIssues(::modelIssues, ::issueKey, ::issueDetail)
        validation.bindProfileBlocks(ensureEditingOutbound())
        validation.bindValidation()
        validation.start()
        // dialog_edit_profile.cpp: a loaded profile shows its problems at once, a new one only as fields are edited.
        if (DataStore.editingId != 0L || dirtyAfterRebuild) validation.markAll()
        form = validation
    }

    override val unsaved get() = form != null && DataStore.dirty

    private var saving = false

    override fun save() = save(::finish)

    /** The save gate (Validation::Form::validateAll); errors keep the editor open, warnings never do. */
    private fun save(then: () -> Unit) {
        if (saving || isFinishing || form?.validateAll() != true) return
        saving = true
        runOnDefaultDispatcher {
            val stored = store()
            DataStore.dirty = false
            onMainDispatcher {
                saving = false
                if (stored) {
                    then()
                } else {
                    Toast.makeText(this@ProfileSettingsActivity, R.string.scan_apply_gone, Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    /** False when the profile was deleted meanwhile, by a subscription update for one. */
    private suspend fun store(): Boolean {
        val outbound = ensureEditingOutbound()
        outbound.serialize()
        // The form it has once loaded again, so a new spelling of the name is no new server.
        if (outbound.hasServerEndpoint()) outbound.setAddress(Hosts.toAceHost(outbound.getAddress()))

        val editingId = DataStore.editingId
        val endpointJson = EndpointSourceSection.pendingJson()
        val handshakeVia = HandshakeRow.carrierId
        if (editingId == 0L) {
            val created = ProfileManager.createProfile(DataStore.editingGroup, outbound)
            SagerDatabase.proxyDao.updateHandshakeVia(created.id, handshakeVia)
            if (endpointJson != null && EndpointSourceSection.store(created.id, endpointJson)) ProfileManager.postUpdate(created.id)
        } else {
            val entity = proxyEntity
            if (entity == null || ProfileManager.getProfile(entity.id) == null) return false
            // DialogEditProfile::accept: the stored test results describe the old server. Parsed afresh, as the
            // edited outbound is the entity's cached one.
            val stored = ProxyEntity.parseOutbound(entity.type, entity.outboundJson)
            if (stored.getAddress() != outbound.getAddress() || stored.getPort() != outbound.getPort()) {
                ProfileManager.clearTestResults(listOf(entity.id))
            }
            // Before updateOutbound, whose listeners then read the new source.
            val endpointChanged = endpointJson != null && EndpointSourceSection.store(entity.id, endpointJson)
            val handshakeChanged = SagerDatabase.proxyDao.updateHandshakeVia(entity.id, handshakeVia) > 0
            // dialog_edit_profile.cpp:947-951: saving a profile the running config uses asks for a restart.
            val changed = ProfileManager.updateOutbound(entity.putOutbound(outbound))
            if ((changed || endpointChanged || handshakeChanged) && ProfileManager.runningUses(entity.id)) needReload()
        }
        return true
    }

    private val rawJsonEditor = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == RESULT_OK) applyRawJsonFromCache()
    }

    /** Opens the JSON editor on the ExportToJson of the outbound with the screen's pending edits applied. */
    fun openRawJsonEditor() {
        val outbound = ensureEditingOutbound()
        outbound.serialize()
        DataStore.profileCacheStore.putString(KEY_RAW_JSON, ProfileJson.text(outbound))
        rawJsonEditor.launch(
            JsonEditorActivity.intent(
                this,
                KEY_RAW_JSON,
                schemaRoots = ProfileJson.schemaRoots(outbound),
                relaxations = ProfileJson.relaxations(outbound),
                title = getString(R.string.edit_as_json),
            )
        )
    }

    /** A changed JSON text replaces the outbound and the preference screen is rebuilt from it. */
    private fun applyRawJsonFromCache() {
        val text = DataStore.profileCacheStore.getString(KEY_RAW_JSON) ?: return
        val parsed = createEntity()
        val obj = JsonInput.parseObject(text)
        if (obj.isEmpty() || !parsed.parseFromJson(obj)) {
            Toast.makeText(this, R.string.raw_json_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        model.outbound = parsed
        parsed.init()
        dirtyAfterRebuild = true
        showFields()
    }

    override fun onServiceStateChanged() = invalidateOptionsMenu()

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.profile_config_menu, menu)
        // Like the list: the started profile can be edited, not deleted.
        menu.findItem(R.id.action_delete)?.isVisible =
            DataStore.editingId == 0L || ProfileManager.runningProfileId() != DataStore.editingId
        menu.findItem(R.id.action_move)?.apply {
            // The picker always offers "New group".
            if (DataStore.editingId != 0L) isVisible = true // not new profile
        }
        menu.findItem(R.id.action_create_shortcut)?.apply {
            if (Build.VERSION.SDK_INT >= 26 && DataStore.editingId != 0L) {
                isVisible = true // not new profile
            }
        }
        menu.findItem(R.id.action_edit_raw_json)?.isVisible = supportsRawJson
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        val fields = supportFragmentManager.findFragmentById(R.id.settings) as? MyPreferenceFragmentCompat
        return fields?.onOptionsItemSelected(item) == true || super.onOptionsItemSelected(item)
    }

    override fun finish() {
        DataStore.editedProfile = 0L
        super.finish()
    }

    /** The move closes the editor, so it asks first. */
    private fun move() = askUnsaved(save = { save(::pickGroup) }, discard = ::pickGroup)

    private fun pickGroup() {
        val ent = proxyEntity!!
        val groups = SagerDatabase.groupDao.allGroups()
        SelectionMode.pickMoveTarget(this, lifecycleScope, groups, ent.groupId) { target, created ->
            val refusal = ProfileManager.moveToGroup(listOf(ent.id), target.id, SubscriptionClient.states.value.keys).refusal
            if (refusal == null) DataStore.editingGroup = target.id // post switch animation
            onMainDispatcher {
                if (refusal == null) {
                    if (created) GroupSettingsActivity.start(this@ProfileSettingsActivity, target.id)
                    finish()
                } else {
                    Toast.makeText(this@ProfileSettingsActivity, SubscriptionClient.refusalText(refusal), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onDestroy() {
        DataStore.profileCacheStore.unregisterChangeListener(this)
        super.onDestroy()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        // The JSON text counts once it is applied.
        if (key == Key.PROFILE_DIRTY || key == KEY_RAW_JSON) return
        DataStore.dirty = true
        if (key == EndpointSourceSection.KEY_MODE || key == EndpointSourceSection.KEY_LIST) {
            runOnUiThread { endpointSection?.refresh() }
        }
    }

    /** The WARP finder's "use as the profile's own address": the endpoint source becomes "Own address" (`{}`). */
    fun useOwnEndpoint() {
        endpointSection?.useOwn()
    }

    abstract fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    )

    open fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
    }

    class MyPreferenceFragmentCompat : PreferenceFragmentCompat() {

        var activity: ProfileSettingsActivity<*>? = null

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.profileCacheStore
            try {
                activity = (requireActivity() as ProfileSettingsActivity<*>).apply {
                    createPreferences(savedInstanceState, rootKey)
                    endpointSection = EndpointSourceSection(this@MyPreferenceFragmentCompat).also { it.attach() }
                    attachValidation(this@MyPreferenceFragmentCompat)
                }
            } catch (e: Exception) {
                Toast.makeText(
                    SagerNet.application,
                    "Error on createPreferences, please try again.",
                    Toast.LENGTH_SHORT
                ).show()
                Logs.e(e)
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)

            activity?.apply {
                viewCreated(view, savedInstanceState)
                // A screen restored after a rotation keeps its unsaved changes.
                if (savedInstanceState == null) DataStore.dirty = dirtyAfterRebuild
                dirtyAfterRebuild = false
                DataStore.profileCacheStore.registerChangeListener(this)
            }
        }

        @SuppressLint("CheckResult")
        override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
            R.id.action_delete -> {
                val activity = requireActivity() as ProfileSettingsActivity<*>
                val ids = listOf(DataStore.editingId)
                if (DataStore.editingId == 0L) activity.finish() else activity.confirmDeleteProfiles(ids) {
                    runOnDefaultDispatcher {
                        val outcome = ProfileManager.batchDeleteProfiles(ids, stopRunning = true)
                        onMainDispatcher {
                            if (outcome.ok) activity.finish() else activity.snackbar(activity.deleteMessage(outcome)).show()
                        }
                    }
                }
                true
            }

            R.id.action_apply -> {
                activity?.save()
                true
            }

            R.id.action_edit_raw_json -> {
                activity?.openRawJsonEditor()
                true
            }

            R.id.action_create_shortcut -> {
                val activity = requireActivity() as ProfileSettingsActivity<*>
                val ent = activity.proxyEntity!!
                val shortcut = ShortcutInfoCompat.Builder(activity, "shortcut-profile-${ent.id}")
                    .setShortLabel(ent.displayName())
                    .setLongLabel(ent.displayName())
                    .setIcon(
                        IconCompat.createWithResource(
                            activity, R.drawable.ic_qu_shadowsocks_launcher
                        )
                    ).setIntent(Intent(
                        context, QuickToggleShortcut::class.java
                    ).apply {
                        action = Intent.ACTION_MAIN
                        putExtra("profile", ent.id)
                    }).build()
                ShortcutManagerCompat.requestPinShortcut(activity, shortcut, null)
            }

            R.id.action_move -> {
                activity?.move()
                true
            }

            else -> false
        }

        override fun onDisplayPreferenceDialog(preference: Preference) {
            if (PemPreferenceDialog.show(this, preference)) return
            super.onDisplayPreferenceDialog(preference)
        }

    }

}
