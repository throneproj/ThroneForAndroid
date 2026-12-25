package io.nekohasekai.sagernet.ui.profile

import android.net.Uri
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreferenceDialogFragmentCompat
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.readCapped
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.startFilesForResult
import io.nekohasekai.sagernet.outbound.common.Pem
import io.nekohasekai.sagernet.ui.EditorActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** EditPemText (PemDialog.cpp): the edit dialog of a [pemInput] row, whose text box a PEM or DER file can fill too. */
class PemPreferenceDialog : EditTextPreferenceDialogFragmentCompat() {

    private val kind get() = Pem.Kind.valueOf(requireArguments().getString(ARG_KIND)!!)

    // Registered here, the result reaches the dialog a rotation recreated.
    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) load(uri)
    }

    override fun onPrepareDialogBuilder(builder: AlertDialog.Builder) {
        super.onPrepareDialogBuilder(builder)
        builder.setNeutralButton(R.string.choose_file, null)
    }

    override fun onStart() {
        super.onStart()
        // A listener set through the builder would close the dialog.
        (dialog as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            startFilesForResult(pickFile, "*/*")
        }
    }

    private fun load(uri: Uri) {
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { Pem.fromFile(read(uri), kind) } }
            val pem = file.onFailure { Logs.w(it) }.getOrDefault("")
            if (pem.isNotEmpty()) {
                dialog?.findViewById<EditText>(android.R.id.edit)?.setText(pem)
                return@launch
            }
            val message = file.exceptionOrNull()?.readableMessage ?: getString(
                when (kind) {
                    Pem.Kind.Certificate -> R.string.pem_no_certificate
                    Pem.Kind.PrivateKey -> R.string.pem_no_private_key
                    Pem.Kind.OpenVPNKey -> R.string.pem_no_openvpn_key
                }
            )
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun read(uri: Uri): ByteArray =
        app.contentResolver.openInputStream(uri)?.use { it.readCapped(Pem.MAX_FILE_SIZE) } ?: ByteArray(0)

    companion object {
        private const val ARG_KIND = "kind"

        fun mark(preference: Preference, kind: Pem.Kind) = preference.extras.putString(ARG_KIND, kind.name)

        /** False for a row [pemInput] did not mark: it keeps the default dialog. */
        @Suppress("DEPRECATION")
        fun show(screen: PreferenceFragmentCompat, preference: Preference): Boolean {
            val kind = preference.peekExtras()?.getString(ARG_KIND) ?: return false
            val manager = screen.parentFragmentManager
            // As PreferenceFragmentCompat does: two quick taps open one dialog.
            if (manager.findFragmentByTag(EditorActivity.ROW_DIALOG) != null) return true
            val dialog = PemPreferenceDialog()
            dialog.arguments = bundleOf(ARG_KEY to preference.key, ARG_KIND to kind)
            dialog.setTargetFragment(screen, 0)
            dialog.show(manager, EditorActivity.ROW_DIALOG)
            return true
        }
    }
}
