package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.outbound.json.JsonObject

/** Configs::ServiceReach (Profile.h): what a stored service check says about a set of services. */
enum class ServiceReach {
    Reached, Missed,

    /** The check is silent on a service, and none is known to fail. */
    Unchecked;

    companion object {
        /** Profile::ReachOf: available and partly available both count as reached. */
        @JvmStatic
        fun of(document: JsonObject, ids: Collection<String>): ServiceReach {
            if (document.string("error").isNotEmpty()) return Unchecked
            val reached = HashMap<String, Boolean>()
            for (value in document.array("checks")) {
                val check = value as? JsonObject ?: continue
                val status = check.string("status")
                reached[check.string("id")] = status == "available" || status == "partial"
            }
            return when {
                ids.any { reached[it] == false } -> Missed
                ids.all { it in reached } -> Reached
                else -> Unchecked
            }
        }
    }
}
