package io.nekohasekai.sagernet.ui.settings

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.annotation.XmlRes
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.ktx.FixedLinearLayoutManager
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ui.ValidationForm
import io.nekohasekai.sagernet.validation.Rule
import moe.matsuri.nb4a.ui.EditConfigPreference
import kotlin.math.abs
import kotlin.reflect.KMutableProperty0

/**
 * One settings sub-screen bound to the configuration store. Sub-classes wire their preferences in [bind]; a changed
 * setting marked [SettingsRegistry.Setting.reload] offers a service reload.
 */
abstract class SettingsScreenFragment(@XmlRes private val preferences: Int) : PreferenceFragmentCompat() {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        listView.layoutManager = FixedLinearLayoutManager(listView)
        DataStore.configurationStore.registerChangeListener(reloadListener)
    }

    override fun onDestroyView() {
        DataStore.configurationStore.unregisterChangeListener(reloadListener)
        super.onDestroyView()
    }

    /** Whether the settings of this screen shape the running config at all. */
    protected open val reloadMatters: Boolean get() = true

    // Posted: one edit may write several settings.
    private val offerReload = Runnable { if (isAdded) needReload() }

    // Also hears the JSON editors, which write from their own activity.
    private val reloadListener = object : OnPreferenceDataStoreChangeListener {
        override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
            if (SettingsRegistry.find(key)?.reload != true || !reloadMatters) return
            view?.run {
                removeCallbacks(offerReload)
                post(offerReload)
            }
        }
    }

    private var form: ValidationForm? = null

    /**
     * The screen's checks (the desktop dialogs' Validation::Form). The screen saves on every change, so errors refuse
     * the value at commit ([gateText], [gateInt], [ValidationForm.Field.gate]) and warnings are shown on the row. It
     * starts after [bind] with everything marked, as the desktop dialogs mark everything when they open.
     */
    protected val validation: ValidationForm
        get() = form ?: ValidationForm(this).also { form = it }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        beforeInflate()
        setPreferencesFromResource(preferences, rootKey)
        bind()
        form?.let {
            it.start()
            it.markAll()
        }
    }

    protected open fun beforeInflate() {}

    protected abstract fun bind()

    override fun onResume() {
        super.onResume()
        // The JSON editors write from their own activity.
        preferenceScreen?.let { screen ->
            for (i in 0 until screen.preferenceCount) refreshEditors(screen.getPreference(i))
        }
    }

    private fun refreshEditors(preference: Preference) {
        if (preference is EditConfigPreference) preference.notifyChanged()
        if (preference is PreferenceGroup) {
            for (i in 0 until preference.preferenceCount) refreshEditors(preference.getPreference(i))
        }
    }

    protected fun <T : Preference> pref(key: String): T = findPreference(key)!!

    protected fun toast(@StringRes message: Int, vararg args: Any) {
        Toast.makeText(requireContext(), getString(message, *args), Toast.LENGTH_SHORT).show()
    }

    /**
     * Text input of [key] is trimmed and checked with [valid]: a rejected value shows [invalid] (formatted with the
     * value) and is not saved.
     */
    protected fun checkText(key: String, @StringRes invalid: Int = R.string.invalid_value, valid: (String) -> Boolean = { true }) {
        val preference = findPreference<EditTextPreference>(key) ?: return
        preference.setOnPreferenceChangeListener { _, newValue ->
            val raw = newValue?.toString().orEmpty()
            val value = raw.trim()
            if (!valid(value)) {
                toast(invalid, value)
                return@setOnPreferenceChangeListener false
            }
            if (value != raw) {
                // setText persists without calling the listener again.
                preference.text = value
                return@setOnPreferenceChangeListener false
            }
            true
        }
    }

    /** A setting stored as an integer: blank input stores [blankAs], anything else must pass [valid]. */
    protected fun checkInt(key: String, @StringRes invalid: Int, blankAs: Int? = null, valid: (Int) -> Boolean) {
        val preference = findPreference<EditTextPreference>(key) ?: return
        preference.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        preference.setOnPreferenceChangeListener { _, newValue ->
            val raw = newValue?.toString().orEmpty().trim()
            val value = if (raw.isEmpty() && blankAs != null) blankAs else raw.toIntOrNull()
            if (value == null || !valid(value)) {
                toast(invalid, raw)
                return@setOnPreferenceChangeListener false
            }
            if (value.toString() != newValue?.toString()) {
                preference.text = value.toString()
                return@setOnPreferenceChangeListener false
            }
            true
        }
    }

    /**
     * [checkText] refusing with [rule]'s own message; [valid] (with the [invalid] toast) only catches what the stored
     * setting cannot hold although the rule accepts it.
     */
    protected fun gateText(
        key: String,
        rule: Rule,
        @StringRes invalid: Int = R.string.invalid_value,
        valid: (String) -> Boolean = { true },
    ): ValidationForm.Field {
        checkText(key, invalid, valid)
        return validation.bind(key, rule).gate()
    }

    /** [checkInt] refusing with [rule]'s own message; blank stores [blankAs] when the rule lets it through. */
    protected fun gateInt(key: String, rule: Rule, blankAs: Int? = null): ValidationForm.Field {
        checkInt(key, R.string.invalid_number, blankAs) { true }
        return validation.bind(key, rule).gate()
    }

    /**
     * A switch and a number stored as one signed [setting]: at most 0 is off, the magnitude is kept while off. The
     * switch enables the number and [rows]; [refused] may keep it off; [changed] runs after every change.
     */
    protected fun bindSigned(
        switchKey: String, numberKey: String, setting: KMutableProperty0<Int>, fallback: Int, rule: Rule,
        rows: List<Preference> = emptyList(),
        refused: (Preference, Int) -> Boolean = { _, _ -> false },
        changed: () -> Unit = {},
    ): EditTextPreference {
        val enabled = pref<SwitchPreference>(switchKey)
        val number = pref<EditTextPreference>(numberKey)
        fun magnitude() = abs(setting.get()).takeIf { it > 0 } ?: fallback
        fun sync(on: Boolean) = (rows + number).forEach { it.isEnabled = on }

        enabled.isChecked = setting.get() > 0
        number.text = magnitude().toString()
        sync(enabled.isChecked)
        enabled.setOnPreferenceChangeListener { _, newValue ->
            val on = newValue as Boolean
            if (on && refused(enabled, magnitude())) return@setOnPreferenceChangeListener false
            setting.set(if (on) magnitude() else -magnitude())
            sync(on)
            changed()
            true
        }
        number.setOnPreferenceChangeListener { _, newValue ->
            val value = newValue?.toString()?.trim()?.toIntOrNull() ?: return@setOnPreferenceChangeListener false
            setting.set(if (enabled.isChecked) value else -value)
            changed()
            true
        }
        validation.bind(numberKey, rule).gate()
        return number
    }

    /** [bindSigned] for the minutes between automatic updates. */
    protected fun bindAutoUpdate(switchKey: String, minutesKey: String, setting: KMutableProperty0<Int>, fallback: Int, schedule: () -> Unit) {
        val minutes = bindSigned(switchKey, minutesKey, setting, fallback, SettingChecks.autoUpdateMinutes, changed = schedule)
        minutes.setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        minutes.summaryProvider = Preference.SummaryProvider<EditTextPreference> {
            getString(R.string.auto_update_interval_sum, it.text?.toIntOrNull() ?: fallback)
        }
    }

    /**
     * SettingsService::Update's port check on a listener switch: refuses (with the dialog) when [change] would give two
     * local listeners one port.
     */
    protected fun refusedByPorts(preference: Preference, change: Pair<String, String>): Boolean {
        val message = SettingChecks.portConflict(mapOf(change))
        if (message.isEmpty()) return false
        refuse(preference, message)
        return true
    }

    /** The refusal dialog of a gate, for checks a [ValidationForm.Field.gate] cannot express. */
    protected fun refuse(preference: Preference, message: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(preference.title?.toString()?.ifEmpty { null } ?: getString(R.string.validation_form_title))
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    companion object {
        const val ARG_TITLE = "title"
    }
}
