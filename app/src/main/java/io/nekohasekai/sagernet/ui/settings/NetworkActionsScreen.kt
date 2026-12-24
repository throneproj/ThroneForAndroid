package io.nekohasekai.sagernet.ui.settings

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.os.bundleOf
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.NetworkActions
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.showAllowingStateLoss
import io.nekohasekai.sagernet.ui.ProfileSelectActivity
import io.nekohasekai.sagernet.ui.WifiPermissionFlow
import io.nekohasekai.sagernet.utils.AlwaysOnVpn
import io.nekohasekai.sagernet.utils.WifiStateAccess
import io.nekohasekai.sagernet.validation.Validation

/** Settings › General › Actions by network: the list of [NetworkActions]. */
class NetworkActionsFragment : SettingsScreenFragment(R.xml.settings_network_actions) {

    private lateinit var blocked: Preference
    private lateinit var location: Preference
    private lateinit var cellular: Preference
    private lateinit var wifi: Preference
    private lateinit var named: PreferenceCategory
    private lateinit var add: Preference

    /** The row whose profile is being picked. */
    private var picking: String? = null

    /** The walk-through runs for a network to add. */
    private var adding = false

    private val wifiFlow = WifiPermissionFlow(this) { requireActivity() }

    private val pickProfile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val key = picking ?: return@registerForActivityResult
        picking = null
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == Activity.RESULT_OK && id > 0L) store(NetworkActions.Row(key, NetworkActions.PROFILE, id))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        picking = savedInstanceState?.getString(STATE_PICKING)
        adding = savedInstanceState?.getBoolean(STATE_ADDING) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PICKING, picking)
        outState.putBoolean(STATE_ADDING, adding)
    }

    override fun bind() {
        blocked = pref("networkActionsBlocked")
        location = pref("networkActionsLocation")
        cellular = pref("networkActionsCellular")
        wifi = pref("networkActionsWifi")
        named = pref("networkActionsNamed")
        add = pref("networkActionsAdd")
        add.order = Int.MAX_VALUE - 1
        location.setOnPreferenceClickListener {
            wifiFlow.run { refresh() }
            true
        }
        add.setOnPreferenceClickListener {
            askForNetwork()
            true
        }
        asksForAction(cellular, NetworkActions.CELLULAR)
        asksForAction(wifi, NetworkActions.WIFI)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // A rotation ended the walk-through; an answer still on its way then has arrived by now.
        if (adding) askForNetwork()
    }

    private fun asksForAction(preference: Preference, key: String) = preference.setOnPreferenceClickListener {
        ActionDialog.of(key).showAllowingStateLoss(childFragmentManager)
        true
    }

    private fun refresh() {
        val rows = NetworkActions.rows()
        cellular.summary = describe(rows.firstOrNull { it.key == NetworkActions.CELLULAR })
        wifi.summary = describe(rows.firstOrNull { it.key == NetworkActions.WIFI })
        for (i in named.preferenceCount - 1 downTo 0) {
            named.getPreference(i).let { if (it !== add) named.removePreference(it) }
        }
        val names = rows.filter { it.ssid.isNotEmpty() }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.ssid })
        names.forEachIndexed { i, row ->
            named.addPreference(Preference(requireContext()).apply {
                key = row.key
                isPersistent = false
                order = i
                setIcon(R.drawable.ic_baseline_wifi_24)
                title = row.ssid
                summary = describe(row)
                asksForAction(this, row.key)
            })
        }
        val reason = if (rows.any { it.action == NetworkActions.PAUSE }) blockedBy() else null
        blocked.isVisible = reason != null
        if (reason != null) blocked.setSummary(reason)
        location.isVisible = names.isNotEmpty() && WifiStateAccess.status(requireContext()) != WifiStateAccess.Status.OK
    }

    private fun describe(row: NetworkActions.Row?): String = when (row?.action) {
        NetworkActions.PAUSE -> getString(R.string.network_actions_pause)
        NetworkActions.PROFILE ->
            ProfileManager.getProfile(row.profile)?.displayName() ?: getString(R.string.network_actions_profile_gone)
        else -> getString(R.string.network_actions_none)
    }

    /** BaseService.Interface.canPause of the service this mode starts. */
    @StringRes
    private fun blockedBy(): Int? = when {
        DataStore.serviceMode == Key.MODE_PROXY -> R.string.network_actions_blocked_proxy
        DataStore.killSwitch -> R.string.network_actions_blocked_kill_switch
        !DataStore.rootMode && AlwaysOnVpn.state() == AlwaysOnVpn.State.LOCKDOWN -> R.string.network_actions_blocked_lockdown
        else -> null
    }

    /** Replaces the row of the same network; one without a name and an action is no row. */
    private fun store(row: NetworkActions.Row) {
        val others = NetworkActions.rows().filter { it.key != row.key }
        NetworkActions.save(if (row.action == NetworkActions.NONE && row.ssid.isEmpty()) others else others + row)
        refresh()
    }

    private fun remove(key: String) {
        NetworkActions.save(NetworkActions.rows().filter { it.key != key })
        refresh()
    }

    private fun choose(key: String, action: String) {
        if (action != NetworkActions.PROFILE) return store(NetworkActions.Row(key, action))
        picking = key
        val selected = NetworkActions.rows().firstOrNull { it.key == key }?.let { ProfileManager.getProfile(it.profile) }
        pickProfile.launch(Intent(requireContext(), ProfileSelectActivity::class.java).apply {
            putExtra(ProfileSelectActivity.EXTRA_ALLOW_AUTO_SELECTORS, true)
            selected?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) }
        })
    }

    private fun askForNetwork() {
        adding = true
        wifiFlow.run {
            adding = false
            val ssid = WifiStateAccess.read(requireContext()).first
            val listed = NetworkActions.rows().any { it.key == NetworkActions.keyOf(ssid) }
            NameDialog.of(if (listed) "" else ssid).showAllowingStateLoss(childFragmentManager)
        }
    }

    private fun added(key: String) {
        store(NetworkActions.Row(key, NetworkActions.NONE))
        ActionDialog.of(key).showAllowingStateLoss(childFragmentManager)
    }

    class ActionDialog : AppCompatDialogFragment() {

        override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
            val screen = parentFragment as NetworkActionsFragment
            val key = requireArguments().getString(ARG)!!
            val row = NetworkActions.rows().firstOrNull { it.key == key } ?: NetworkActions.Row(key, NetworkActions.NONE)
            val actions = listOf(NetworkActions.NONE, NetworkActions.PAUSE, NetworkActions.PROFILE)
            val labels = listOf(
                R.string.network_actions_none, R.string.network_actions_pause, R.string.network_actions_switch,
            )
            val builder = MaterialAlertDialogBuilder(requireContext())
                .setTitle(
                    when (key) {
                        NetworkActions.CELLULAR -> getString(R.string.route_rule_network_type_cellular)
                        NetworkActions.WIFI -> getString(R.string.network_actions_other_wifi)
                        else -> row.ssid
                    }
                )
                .setSingleChoiceItems(labels.map(::getString).toTypedArray(), actions.indexOf(row.action)) { _, which ->
                    dismiss()
                    screen.choose(key, actions[which])
                }
                .setNegativeButton(android.R.string.cancel, null)
            if (row.ssid.isNotEmpty()) builder.setNeutralButton(R.string.delete) { _, _ -> screen.remove(key) }
            return builder.create()
        }

        companion object {
            fun of(key: String) = ActionDialog().apply { arguments = bundleOf(ARG to key) }
        }
    }

    class NameDialog : AppCompatDialogFragment() {

        private lateinit var layout: TextInputLayout
        private lateinit var input: TextInputEditText

        override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
            val builder = MaterialAlertDialogBuilder(requireContext())
            layout = TextInputLayout(builder.context).apply { hint = getString(R.string.network_actions_name) }
            input = TextInputEditText(layout.context).apply {
                // With an id, what was typed outlives a rotation.
                id = android.R.id.edit
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine = true
                if (savedInstanceState == null) setText(requireArguments().getString(ARG))
            }
            layout.addView(input)
            return builder.setTitle(R.string.network_actions_add)
                .setView(FrameLayout(builder.context).apply {
                    setPadding(dp2px(20), dp2px(12), dp2px(20), 0)
                    addView(layout)
                })
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        }

        override fun onStart() {
            super.onStart()
            val dialog = dialog as AlertDialog
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { accept() }
        }

        private fun accept() {
            val key = NetworkActions.keyOf(input.text?.toString().orEmpty())
            val problem = when {
                key == NetworkActions.WIFI -> Validation.required("")
                NetworkActions.rows().any { it.key == key } -> getString(R.string.network_actions_name_exists)
                else -> ""
            }
            layout.error = problem.ifEmpty { null }
            if (problem.isNotEmpty()) return
            dismiss()
            (parentFragment as NetworkActionsFragment).added(key)
        }

        companion object {
            fun of(name: String) = NameDialog().apply { arguments = bundleOf(ARG to name) }
        }
    }

    private companion object {
        const val STATE_PICKING = "picking"
        const val STATE_ADDING = "adding"
        const val ARG = "arg"
    }
}
