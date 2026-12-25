package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.group.SubscriptionReconcile
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.config.ProfileGroup
import io.nekohasekai.sagernet.outbound.config.ProfileProvider
import io.nekohasekai.sagernet.outbound.config.pathOf
import io.nekohasekai.sagernet.outbound.types.AutoSelector

/** The stored profiles and their groups, each read once, or taken from [known]; the profile database allows main-thread reads. */
class StoredProfiles(known: List<ProxyEntity> = emptyList()) : ProfileProvider {
    private val rows: HashMap<Long, ProxyEntity?> = known.associateByTo(HashMap()) { it.id }
    private val groups = HashMap<Long, ProfileGroup?>()

    fun row(id: Long): ProxyEntity? = if (id in rows) rows[id] else ProfileManager.getProfile(id).also { rows[id] = it }

    override fun get(id: Long): Outbound? = row(id)?.outbound

    override fun groupOf(id: Long): ProfileGroup? {
        val groupId = row(id)?.groupId ?: return null
        return if (groupId in groups) groups[groupId] else CoreConfigs.group(groupId).also { groups[groupId] = it }
    }

    /**
     * Differs once any hop that profile [id] runs through, those of its group included, has other settings; names do not
     * count (PathKey, HopPath.cpp).
     */
    fun pathKey(id: Long): String {
        val path = StringBuilder()
        for (hop in pathOf(id).mapNotNull(::row)) {
            // An auto selector's settings hold the state of its run.
            if (hop.outbound is AutoSelector) continue
            val settings = hop.outbound.exportToJson()
            settings.remove(if (settings.contains("tag")) "tag" else "name")
            path.append(hop.endpointJson).append(settings.toCompact()).append('\n')
        }
        return SubscriptionReconcile.contentKey(path.toString())
    }

    fun pathKeys(ids: List<Long>): Map<Long, String> = ids.associateWith(::pathKey)
}
