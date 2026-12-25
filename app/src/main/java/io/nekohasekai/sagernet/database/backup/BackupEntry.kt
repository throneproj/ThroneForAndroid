package io.nekohasekai.sagernet.database.backup

import android.net.Uri
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ui.MainActivity

// Entry for a .thrbackup opened from outside (VIEW/SEND intents).
object BackupEntry {

    private var pending: Uri? = null

    /**
     * True when [uri] starts with the "THRN" magic; then Backup & restore opens with the restore dialog for it. The
     * magic is read on the calling thread.
     */
    fun open(activity: MainActivity, uri: Uri): Boolean {
        val backup = try {
            activity.contentResolver.openInputStream(uri)?.use { ThrBackup.hasMagic(it) } == true
        } catch (e: Exception) {
            Logs.w("open backup $uri", e)
            false
        }
        if (!backup) return false
        synchronized(this) { pending = uri }
        activity.runOnUiThread { activity.displayFragmentWithId(R.id.nav_backup) }
        return true
    }

    /** The Uri [open] handed to the Backup & restore page, once. */
    fun takePending(): Uri? = synchronized(this) { pending.also { pending = null } }
}
