package io.nekohasekai.sagernet.ui

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.SendHwid
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.outbound.`import`.ReportAction
import io.nekohasekai.sagernet.ui.profiles.GroupFields
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The change window of a manual subscription update (GroupUpdater's MessageBoxScrollable "Change of <group>"),
 * and the observer that shows the queue's reports while the main window is started.
 */
object SubscriptionReportDialog {

    /** The first of [actions] (ImportReport's action buttons) is the positive button, any others sit under the text. */
    fun show(context: Context, title: CharSequence, text: String, actions: List<ReportAction> = emptyList()) {
        val body = text.trim().ifEmpty { context.getString(R.string.grp_nothing) }
        val textView = TextView(context).apply {
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_MaterialComponents_Body2)
            setText(body)
            setTextIsSelectable(true)
            setPadding(dp2px(24), dp2px(8), dp2px(24), dp2px(8))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(textView)
        }
        val scroll = NestedScrollView(context).apply { addView(content) }
        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(scroll)
            .setNeutralButton(R.string.action_copy) { _, _ -> SagerNet.trySetPrimaryClip(body) }
        val first = actions.firstOrNull()
        if (first == null) {
            builder.setPositiveButton(android.R.string.ok, null)
        } else {
            builder.setPositiveButton(first.label) { _, _ -> perform(context, first) }
            builder.setNegativeButton(android.R.string.ok, null)
        }
        val dialog = builder.show()
        for (action in actions.drop(1)) {
            content.addView(MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                setText(action.label)
                setOnClickListener {
                    dialog.dismiss()
                    perform(context, action)
                }
            })
        }
    }

    private fun perform(context: Context, action: ReportAction) {
        runOnDefaultDispatcher {
            try {
                when (action.kind) {
                    ReportAction.SEND_HWID -> {
                        val stored = GroupFields.update(action.gid) {
                            if (!it.archive) it.subOptions = it.subOptions.copy(sendHwid = SendHwid.ON)
                        } ?: return@runOnDefaultDispatcher
                        if (stored.archive) return@runOnDefaultDispatcher
                        GroupRepo.postUpdate(action.gid)
                        SubscriptionClient.refreshGroup(action.gid, showDiff = true)
                    }

                    ReportAction.ADD_SUBSCRIPTIONS -> {
                        var last = -1L
                        for (subscription in action.subscriptions) {
                            val gid = SubscriptionClient.subscribeUrl(subscription.url, subscription.name, autoUpdate = true)
                            if (gid > 0) last = gid
                        }
                        if (last > 0) {
                            GroupRepo.setCurrent(last)
                            onMainDispatcher { (context as? MainActivity)?.showGroup(last) }
                        }
                    }
                }
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    /**
     * While [activity] is started: popup reports open the change window; errors of the requests made from the UI and
     * untitled status lines (the result of "Add profiles to this group") show a snackbar, a refresh that re-pointed
     * routes of the running config the reload hint. Titled reports without a
     * popup (automatic refreshes, URL-test follow-ups) are only logged, as on the desktop.
     */
    fun observe(activity: MainActivity) {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                SubscriptionClient.reports.collect { report -> handle(activity, report) }
            }
        }
    }

    private suspend fun handle(activity: MainActivity, report: SubscriptionClient.Report) {
        when {
            report.reload -> activity.needReload()

            report.error -> {
                val message = report.text.ifBlank { report.title }
                val groupName = withContext(Dispatchers.IO) { GroupRepo.get(report.gid)?.displayName() }
                activity.snackbar(if (groupName != null) "$groupName: $message" else message).show()
            }

            report.popup -> {
                val title = report.title.ifBlank {
                    val groupName = withContext(Dispatchers.IO) { GroupRepo.get(report.gid)?.displayName() }
                    activity.getString(R.string.grp_change_of, groupName.orEmpty())
                }
                show(activity, title, report.text, report.actions)
            }

            report.title.isEmpty() && report.text.isNotBlank() -> activity.snackbar(report.text).show()
        }
    }
}
