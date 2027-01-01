package io.nekohasekai.sagernet.ui.profile

import android.app.Activity
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.handshakeProblem
import io.nekohasekai.sagernet.ui.ProfileSelectActivity
import io.nekohasekai.sagernet.ui.ValidationForm

/** HandshakePicker.cpp: the row of the WireGuard and MASQUE editors for the profile that carries their handshakes. */
class HandshakeRow(private val editor: ProfileSettingsActivity<*>) {

    companion object {
        const val KEY = "handshakeVia"

        /** The shown choice, -1 for none; what [load] found in an editor without the row. */
        val carrierId: Long get() = DataStore.profileCacheStore.getString(KEY)?.toLongOrNull() ?: -1L

        fun load(entity: ProxyEntity?) {
            DataStore.profileCacheStore.putString(KEY, (entity?.handshakeVia ?: -1L).toString())
        }
    }

    private var blocked = false

    private val picker = editor.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
        if (result.resultCode == Activity.RESULT_OK && id > 0) choose(id)
    }

    private val row: Preference?
        get() = (editor.supportFragmentManager.findFragmentById(R.id.settings) as? PreferenceFragmentCompat)?.findPreference(KEY)

    fun setup(screen: PreferenceFragmentCompat) {
        val row = screen.findPreference<Preference>(KEY) ?: return
        row.setOnPreferenceClickListener {
            ask(it)
            true
        }
        show(row)
    }

    fun bindValidation(form: ValidationForm, outbound: () -> Outbound) {
        form.bind(KEY) { if (carrierId > 0) problem(outbound()) else "" }
    }

    /** MASQUE over HTTP/2 has no handshake to move. */
    fun setBlocked(screen: PreferenceFragmentCompat, blocked: Boolean) {
        this.blocked = blocked
        screen.findPreference<Preference>(KEY)?.let(::show)
    }

    private fun show(row: Preference) {
        row.isEnabled = !blocked
        row.summary = if (blocked) editor.getString(R.string.handshake_via_http3_only) else label(carrierId)
    }

    private fun label(id: Long): String {
        if (id <= 0) return editor.getString(R.string.grp_none)
        val profile = ProfileManager.getProfile(id)
        val group = profile?.let { GroupRepo.get(it.groupId) } ?: return editor.getString(R.string.grp_missing_profile, id)
        return "[" + group.displayName() + "] " + profile.displayName()
    }

    private fun ask(row: Preference) {
        val current = carrierId
        val items = arrayListOf<CharSequence>(editor.getString(R.string.grp_none))
        if (current > 0) items.add(label(current))
        items.add(editor.getString(R.string.route_profile))
        MaterialAlertDialogBuilder(editor)
            .setTitle(row.title)
            .setSingleChoiceItems(items.toTypedArray(), if (current > 0) 1 else 0) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> choose(-1L)
                    items.lastIndex -> picker.launch(Intent(editor, ProfileSelectActivity::class.java).apply {
                        putExtra(ProfileSelectActivity.EXTRA_HANDSHAKE_OF, DataStore.editingId)
                        putExtra(ProfileSelectActivity.EXTRA_HANDSHAKE_MASQUE, editor is MasqueSettingsActivity)
                        ProfileManager.getProfile(current)?.let { putExtra(ProfileSelectActivity.EXTRA_SELECTED, it) }
                    })
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun choose(id: Long) {
        if (id != carrierId) {
            DataStore.profileCacheStore.putString(KEY, id.toString())
            // A pick can come back before the screen listens to its rows again.
            DataStore.dirty = true
        }
        row?.let(::show)
    }

    private fun problem(outbound: Outbound): String {
        val edited = DataStore.editingId
        val stored = StoredProfiles()
        val draft = object : ProfileProvider by stored {
            override fun get(id: Long): Outbound? = if (id == edited) outbound else stored.get(id)
            override fun handshakeVia(id: Long): Long = if (id == edited) carrierId else stored.handshakeVia(id)
        }
        return draft.handshakeProblem(edited).orEmpty()
    }
}
