package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.NetworkActions
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app

/**
 * Android-only (#94): route rules, default outbounds, Actions by network and the selection name a server by profile
 * id, so a refresh that replaces a node (a new identity, "clear servers before updating", a filter) would leave them
 * pointing at nothing. They follow the group's member of the same name instead, when exactly one member has it.
 */
internal object SubscriptionRouteRebind {

    /** The names of the referenced [members], taken before the refresh deletes any. */
    fun referencedNames(members: List<ProxyEntity>): Map<Long, String> {
        val referenced = SagerDatabase.routeDao.referencedOutboundIds().toHashSet() + NetworkActions.profileIds() + DataStore.selectedProxy
        val names = HashMap<Long, String>()
        for (profile in members) {
            if (profile.id in referenced) names[profile.id] = profile.displayName()
        }
        return names
    }

    /** Re-points the references to the [removed] ids of group [gid]; [names] and [selected] are from before the update. */
    fun rebind(gid: Long, removed: Collection<Long>, names: Map<Long, String>, selected: Long) {
        val orphans = removed.filter { !names[it].isNullOrBlank() }
        if (orphans.isEmpty()) return
        val byName = HashMap<String, Long>()
        val ambiguous = HashSet<String>()
        for (profile in ProfileManager.members(gid)) {
            if (profile.type == SubscriptionRefresh.AUTOSELECTOR) continue
            val name = profile.displayName()
            if (byName.put(name, profile.id) != null) ambiguous.add(name)
        }
        val dao = SagerDatabase.routeDao
        var rebound = 0
        SagerDatabase.instance.runInTransaction {
            for (old in orphans) {
                val name = names.getValue(old)
                if (name in ambiguous) continue
                val target = byName[name] ?: continue
                NetworkActions.replaceProfile(old, target)
                if (old == selected && DataStore.selectedProxy == 0L) DataStore.selectedProxy = target
                rebound += dao.replaceRuleOutbound(old, target) + dao.replaceDefaultOutbound(old, target)
            }
        }
        if (rebound > 0) Logs.i(app.getString(R.string.subs_routes_rebound, rebound))
    }
}
