package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.View
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.backup.BackupEntry

/** The drawer's Backup & restore page. */
class BackupHostFragment : ToolbarFragment(R.layout.layout_backup_host) {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar?.setTitle(R.string.settings_backup)

        // A recreated screen keeps its page; a backup opened from outside (BackupEntry) opens its restore dialog.
        if (childFragmentManager.findFragmentById(R.id.backup_content) == null) {
            childFragmentManager.beginTransaction()
                .replace(R.id.backup_content, BackupFragment.newInstance(BackupEntry.takePending()))
                .commitAllowingStateLoss()
        }
    }

}
