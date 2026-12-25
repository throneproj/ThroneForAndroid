package io.nekohasekai.sagernet.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.annotation.PluralsRes
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.group.SubscriptionScheduler
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.nameList
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Asks before a delete unless skip_delete_confirmation is on; [message] is worked out off the main thread. */
fun ComponentActivity.confirmDelete(title: CharSequence, message: () -> String, delete: () -> Unit) {
    if (DataStore.skipDeleteConfirmation) return delete()
    lifecycleScope.launch {
        val text = withContext(Dispatchers.IO) { message() }
        confirmAction(title, text, R.string.delete, delete)
    }
}

/** confirmAndDelete: names the profiles and the groups that lose one of them as front or landing proxy. */
fun ComponentActivity.confirmDeleteProfiles(
    ids: List<Long>,
    @PluralsRes question: Int = R.plurals.confirm_remove_profiles,
    delete: () -> Unit,
) = confirmDelete(
    resources.getQuantityString(question, ids.size, ids.size), { profileNames(ids) + GroupRepo.hopWarning(ids) }, delete,
)

/** GroupItem::on_remove_clicked: never the last group; a running profile of the group is stopped. */
fun ComponentActivity.confirmDeleteGroup(id: Long, name: String, then: () -> Unit = {}) = confirmDelete(
    getString(R.string.confirm_remove_group), { name + GroupRepo.hopWarning(ProfileManager.memberIds(id), id) },
) {
    runOnDefaultDispatcher { if (GroupRepo.delete(id)) SubscriptionScheduler.schedule() }
    then()
}

/** The names of the first of [ids], the rest only counted. */
fun Context.profileNames(ids: List<Long>): String =
    nameList(ProfileManager.getProfiles(ids.take(10)).map { it.displayName() }, total = ids.size)

fun Context.deleteMessage(outcome: ProfileManager.DeleteOutcome): String = when {
    !outcome.ok -> getString(R.string.profiles_delete_failed)
    outcome.kept.isNotEmpty() -> getString(R.string.profiles_running_kept)
    else -> resources.getQuantityString(R.plurals.removed, outcome.deleted.size, outcome.deleted.size)
}
