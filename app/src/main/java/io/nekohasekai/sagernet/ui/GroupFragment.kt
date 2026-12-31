package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.room.InvalidationTracker
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.databinding.LayoutGroupItemBinding
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.ktx.FixedLinearLayoutManager
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.confirmAction
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.linkSideways
import io.nekohasekai.sagernet.ktx.openForWrite
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.ktx.startFilesForResult
import io.nekohasekai.sagernet.ui.profiles.SubscriptionInfoCard
import io.nekohasekai.sagernet.widget.RowOrder
import io.nekohasekai.sagernet.widget.applyListInsets
import io.nekohasekai.sagernet.widget.showQr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The groups screen (the desktop's Manage Groups dialog and GroupItem rows) in tab order: drag to reorder, update,
 * edit, share and remove. Rows follow the database (both processes write it) and the subscription queue's states.
 */
class GroupFragment : ToolbarFragment(R.layout.layout_group), Toolbar.OnMenuItemClickListener {

    private lateinit var groupListView: RecyclerView
    private lateinit var groupAdapter: GroupAdapter

    private val reloads = Channel<Unit>(Channel.CONFLATED)
    private val tableObserver = object : InvalidationTracker.Observer(arrayOf(ProxyGroup.TABLE, ProxyEntity.TABLE)) {
        override fun onInvalidated(tables: Set<String>) {
            reloads.trySend(Unit)
        }
    }

    /** compactGroupCards: no link, last update or info lines; a quota bar, the time left and a refresh icon instead. */
    private val compactCards by lazy { DataStore.compactGroupCards }

    private val exportProfiles = registerForActivityResult(SaveDocument("text/plain")) { uri ->
        if (uri == null) return@registerForActivityResult
        val groupId = requireArguments().getLong(ARG_EXPORT_GROUP)
        val deepLinks = requireArguments().getBoolean(ARG_EXPORT_DEEP_LINKS)
        val context = requireContext().applicationContext
        runOnDefaultDispatcher {
            val message = try {
                val links = ProfileManager.members(groupId).joinToString("\n") { linkOf(it, deepLinks) }
                uri.openForWrite().bufferedWriter().use { it.write(links) }
                context.getString(R.string.action_export_msg)
            } catch (e: Exception) {
                Logs.w(e)
                e.readableMessage
            }
            withContext(Dispatchers.Main) { snackbar(message).show() }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        toolbar?.setTitle(R.string.menu_group)
        toolbar?.inflateMenu(R.menu.add_group_menu)
        toolbar?.setOnMenuItemClickListener(this)

        groupListView = view.findViewById(R.id.group_list)
        groupListView.applyListInsets()
        groupListView.layoutManager = FixedLinearLayoutManager(groupListView)
        groupAdapter = GroupAdapter()
        groupListView.adapter = groupAdapter
        ItemTouchHelper(groupAdapter.order).attachToRecyclerView(groupListView)

        val owner = viewLifecycleOwner
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val tracker = SagerDatabase.instance.invalidationTracker
                withContext(Dispatchers.IO) { tracker.addObserver(tableObserver) }
                try {
                    launch { SubscriptionClient.states.collect { groupAdapter.updateStates(it) } }
                    reloads.trySend(Unit)
                    for (ignored in reloads) {
                        groupAdapter.reload()
                        delay(RELOAD_INTERVAL_MS)
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { tracker.removeObserver(tableObserver) }
                }
            }
        }
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_new_group -> startActivity(Intent(requireContext(), GroupSettingsActivity::class.java))

            // dialog_manage_groups: every subscription, skip_auto_update included
            R.id.action_update_all -> requireContext().confirmAction(
                getString(R.string.grp_update_all_confirm), null, R.string.group_update,
            ) { runOnDefaultDispatcher { SubscriptionClient.refreshAll() } }
        }
        return true
    }

    private fun copyUrl(group: ProxyGroup) {
        val copied = SagerNet.trySetPrimaryClip(group.url)
        snackbar(if (copied) R.string.grp_copied else R.string.action_export_err).show()
    }

    private fun copyLinks(group: ProxyGroup, deepLinks: Boolean) {
        runOnDefaultDispatcher {
            val links = StringBuilder()
            for (profile in ProfileManager.members(group.id)) {
                val link = linkOf(profile, deepLinks)
                if (link.isEmpty()) continue
                if (links.isNotEmpty()) links.append('\n')
                links.append(link)
                if (links.length > SagerNet.MAX_CLIP_CHARS) break
            }
            withContext(Dispatchers.Main) {
                if (SagerNet.trySetPrimaryClip(links.toString())) {
                    snackbar(R.string.grp_copied).show()
                } else {
                    snackbar(R.string.action_export_err)
                        .setAction(R.string.action_export_file) { if (isAdded) exportToFile(group, deepLinks) }
                        .show()
                }
            }
        }
    }

    // dialog_edit_group.cpp: a profile without a share link (XDRIVE) goes out as its JSON link
    private fun linkOf(profile: ProxyEntity, deepLinks: Boolean): String =
        if (deepLinks) profile.exportJsonLink() else profile.exportLink().ifEmpty { profile.exportJsonLink() }

    private fun exportToFile(group: ProxyGroup, deepLinks: Boolean) {
        // As arguments, because a rotation under the file picker rebuilds this screen.
        arguments = Bundle().apply {
            putLong(ARG_EXPORT_GROUP, group.id)
            putBoolean(ARG_EXPORT_DEEP_LINKS, deepLinks)
        }
        startFilesForResult(exportProfiles, "profiles_${group.displayName()}.txt")
    }

    private fun confirmClear(group: ProxyGroup) {
        lifecycleScope.launch {
            val warning = withContext(Dispatchers.IO) { GroupRepo.hopWarning(ProfileManager.memberIds(group.id)) }
            requireContext().confirmAction(
                getString(R.string.confirm_clear_group), group.displayName() + warning, R.string.confirm_clear,
            ) {
                runOnDefaultDispatcher {
                    val outcome = ProfileManager.batchDeleteProfiles(ProfileManager.memberIds(group.id))
                    if (outcome.kept.isNotEmpty()) withContext(Dispatchers.Main) {
                        snackbar((context ?: app).deleteMessage(outcome)).show()
                    }
                }
            }
        }
    }

    private data class Row(val group: ProxyGroup, val count: Long)

    private inner class GroupAdapter : RecyclerView.Adapter<GroupHolder>() {

        val rows = ArrayList<Row>()
        var states: Map<Long, Int> = emptyMap()
        val order = RowOrder(
            this, rows, { it.group.id }, { ids -> runOnDefaultDispatcher { GroupRepo.setDisplayOrder(ids) } },
        ) { reloads.trySend(Unit) }

        init {
            setHasStableIds(true)
        }

        suspend fun reload() {
            val fresh = withContext(Dispatchers.IO) {
                GroupRepo.all().map { Row(it, SagerDatabase.proxyDao.countByGroup(it.id)) }
            }
            if (!order.takesRows()) return
            val old = ArrayList(rows)
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = fresh.size
                override fun areItemsTheSame(oldPosition: Int, newPosition: Int) =
                    old[oldPosition].group.id == fresh[newPosition].group.id

                override fun areContentsTheSame(oldPosition: Int, newPosition: Int) =
                    old[oldPosition] == fresh[newPosition]
            })
            rows.clear()
            rows.addAll(fresh)
            diff.dispatchUpdatesTo(this)
        }

        /** gid → 1 queued / 2 running; a group leaving the queue is reloaded. */
        fun updateStates(newStates: Map<Long, Int>) {
            val old = states
            states = newStates
            for (gid in old.keys + newStates.keys) {
                if (old[gid] == newStates[gid]) continue
                val index = rows.indexOfFirst { it.group.id == gid }
                if (index >= 0) notifyItemChanged(index, PAYLOAD_STATE)
                if (newStates[gid] == null) reloads.trySend(Unit)
            }
        }

        override fun getItemId(position: Int) = rows[position].group.id

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            GroupHolder(LayoutGroupItemBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: GroupHolder, position: Int) = holder.bind(rows[position])

        override fun onBindViewHolder(holder: GroupHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_STATE }) {
                holder.bindState()
            } else {
                holder.bind(rows[position])
            }
        }
    }

    private inner class GroupHolder(val binding: LayoutGroupItemBinding) : RecyclerView.ViewHolder(binding.root),
        PopupMenu.OnMenuItemClickListener {

        lateinit var row: Row

        fun bind(row: Row) {
            this.row = row
            val group = row.group
            binding.groupName.text = group.displayName()
            binding.groupUrl.isVisible = group.isSubscription && !compactCards
            binding.groupUrl.text = group.url
            val info = if (group.isSubscription && !compactCards) infoText(group) else ""
            binding.groupInfo.isVisible = info.isNotEmpty()
            binding.groupInfo.text = info
            binding.groupUpdate.isVisible = group.isSubscription && !compactCards
            binding.groupRefresh.isVisible = group.isSubscription && compactCards
            linkSideways(listOf(binding.root, binding.groupRefresh, binding.edit, binding.options).filter { it.isVisible })
            bindQuota(group)
            bindState()

            binding.root.setOnClickListener { GroupSettingsActivity.start(requireContext(), group.id) }
            binding.edit.setOnClickListener { GroupSettingsActivity.start(requireContext(), group.id) }
            val update = View.OnClickListener {
                runOnDefaultDispatcher { SubscriptionClient.refreshGroup(group.id) }
            }
            binding.groupUpdate.setOnClickListener(update)
            binding.groupRefresh.setOnClickListener(update)
            binding.options.setOnClickListener { anchor ->
                val popup = PopupMenu(requireContext(), anchor)
                popup.menuInflater.inflate(R.menu.group_action_menu, popup.menu)
                val menu = popup.menu
                val index = groupAdapter.rows.indexOfFirst { it.group.id == group.id }
                menu.findItem(R.id.action_share_subscription).isVisible = group.isSubscription
                val empty = row.count == 0L
                menu.findItem(R.id.action_copy_links).isVisible = !empty
                menu.findItem(R.id.action_copy_deep_links).isVisible = !empty
                menu.findItem(R.id.action_export_file).isVisible = !empty
                menu.findItem(R.id.action_clear).isVisible = !empty
                // TV only, where a D-pad cannot drag
                menu.findItem(R.id.action_move_up).isVisible = SagerNet.isTv && index > 0
                menu.findItem(R.id.action_move_down).isVisible = SagerNet.isTv && index in 0 until groupAdapter.rows.size - 1
                menu.findItem(R.id.action_remove).isVisible = groupAdapter.rows.size > 1
                popup.setOnMenuItemClickListener(this)
                popup.show()
            }
        }

        /**
         * The progress bar and "Basic · N profiles · Queued/Updating…" follow the queue state; a compact card adds the time
         * left, in the error colour from three days before the expiry as SubscriptionInfoCard does.
         */
        fun bindState() {
            val state = groupAdapter.states[row.group.id] ?: 0
            binding.subscriptionUpdateProgress.isVisible = state != 0
            binding.groupUpdate.isEnabled = state == 0
            binding.groupRefresh.isEnabled = state == 0
            binding.groupRefresh.alpha = if (state == 0) 1f else 0.38f
            val count = typeText(row.group) + " · " + resources.getQuantityString(R.plurals.grp_profile_count, row.count.toInt(), row.count)
            val status = SpannableStringBuilder(
                when (state) {
                    1 -> count + " · " + getString(R.string.grp_state_queued)
                    2 -> count + " · " + getString(R.string.grp_state_running)
                    else -> count
                }
            )
            val expire = if (compactCards && row.group.isSubscription) row.group.subInfo.expire else 0L
            if (expire > 0) {
                val now = System.currentTimeMillis() / 1000
                status.append(" · ")
                val left = SubscriptionInfoCard.expiryText(requireContext(), expire, now)
                if ((expire - now) / 86400 <= 3) {
                    val danger = requireContext().getColorAttr(R.attr.colorError)
                    status.append(left, ForegroundColorSpan(danger), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    status.append(left)
                }
            }
            binding.groupStatus.text = status
        }

        /** A compact card's quota as a thin bar, red from 90 % or once expired as on SubscriptionInfoCard. */
        private fun bindQuota(group: ProxyGroup) {
            val info = group.subInfo
            val show = compactCards && group.isSubscription && info.valid && info.hasQuota && info.total > 0
            binding.groupQuota.isVisible = show
            if (!show) return
            val context = requireContext()
            val percent = info.percentUsed.toInt()
            binding.groupQuota.setProgressCompat(percent, false)
            binding.groupQuota.setIndicatorColor(
                if (info.isExpired() || percent >= 90) context.getColorAttr(R.attr.colorError)
                else ContextCompat.getColor(context, R.color.tint_green)
            )
            binding.groupQuota.contentDescription = SubscriptionInfoCard.quotaText(context, info)
        }

        override fun onMenuItemClick(item: MenuItem): Boolean {
            val group = row.group
            when (item.itemId) {
                R.id.action_universal_clipboard -> copyUrl(group)
                R.id.action_universal_qr -> showQr(group.url, group.displayName()) { copyUrl(group) }

                R.id.action_copy_links -> copyLinks(group, deepLinks = false)
                R.id.action_copy_deep_links -> copyLinks(group, deepLinks = true)
                R.id.action_export_file -> exportToFile(group, deepLinks = false)

                R.id.action_clear -> confirmClear(group)
                R.id.action_move_up -> groupAdapter.order.step(group.id, -1)
                R.id.action_move_down -> groupAdapter.order.step(group.id, 1)
                R.id.action_remove -> requireActivity().confirmDeleteGroup(group.id, group.displayName())
                else -> return false
            }
            return true
        }

        /** GroupItem::refresh_data: "Basic" / "Subscription", prefixed "Archive" for archived groups. */
        private fun typeText(group: ProxyGroup): String {
            val type = getString(if (group.isSubscription) R.string.subscription else R.string.group_basic)
            return if (group.archive) getString(R.string.group_archived) + " " + type else type
        }

        /** GroupItem::refresh_data (GroupItem.cpp:68-80): "Last update: …" and the subscription info, one per line. */
        private fun infoText(group: ProxyGroup): String {
            val lines = ArrayList<String>()
            if (group.subLastUpdate != 0L) {
                lines.add(getString(R.string.grp_last_update, SubscriptionInfoCard.displayTime(group.subLastUpdate)))
            }
            SubscriptionInfoCard.summary(requireContext(), group.subInfo).takeIf { it.isNotEmpty() }?.let(lines::add)
            return lines.joinToString("\n")
        }
    }

    private companion object {
        const val ARG_EXPORT_GROUP = "exportGroup"
        const val ARG_EXPORT_DEEP_LINKS = "exportDeepLinks"
        const val PAYLOAD_STATE = "state"
        const val RELOAD_INTERVAL_MS = 300L
    }
}
