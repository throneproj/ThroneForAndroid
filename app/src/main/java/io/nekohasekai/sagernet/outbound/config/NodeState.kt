package io.nekohasekai.sagernet.outbound.config

import java.io.File

/**
 * NodeState (include/configs/common/NodeState.h): a Tailscale or NetBird profile signs in as a device of its own, whose
 * keys the core keeps in `<type>/<profile id>` under its working dir.
 */
object NodeState {

    fun folder(type: String, profileId: Long): String = "$type/$profileId"

    /** The profiles with a state folder under [workingDir]. */
    fun profileIds(workingDir: File): Set<Long> = NODE_ENDPOINT_TYPES.flatMapTo(HashSet()) { type ->
        File(workingDir, type).list().orEmpty().mapNotNull { name -> name.toLongOrNull()?.takeIf { it > 0 && it.toString() == name } }
    }

    fun delete(workingDir: File, profileIds: Collection<Long>) {
        for (type in NODE_ENDPOINT_TYPES) for (id in profileIds) File(workingDir, folder(type, id)).deleteRecursively()
    }
}
