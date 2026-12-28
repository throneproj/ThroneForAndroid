package io.nekohasekai.sagernet.database

import android.os.Parcelable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Ignore
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import io.nekohasekai.sagernet.outbound.InvalidOutbound
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundFactory
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.types.Chain
import io.nekohasekai.sagernet.scan.EndpointSources
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize

/**
 * One stored profile: the desktop's `profiles` row (ProfilesRepo.cpp:17-43) — [type] and [outboundJson] (the
 * compact key-sorted ExportToJson that is the data contract), [name] (a copy of the outbound's name), the test
 * results and the traffic — plus the Android-only [userOrder] (the dense 0..n-1 position in the group, the desktop's
 * `profiles_json` index) and [testError]. The parsed [outbound] is derived from the two contract columns and cached;
 * [putOutbound] is the way to change them.
 */
@Entity(
    tableName = ProxyEntity.TABLE,
    foreignKeys = [
        ForeignKey(
            entity = ProxyGroup::class,
            parentColumns = ["id"],
            childColumns = ["gid"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    // list order: a group's members are read in (user_order, id) order without a sort
    indices = [Index("gid", "user_order", "id")],
)
@Parcelize
data class ProxyEntity(
    @PrimaryKey(autoGenerate = true) var id: Long = 0L,
    @ColumnInfo(name = "type") var type: String = "",
    @ColumnInfo(name = "name") var name: String? = null,
    @ColumnInfo(name = "gid", defaultValue = "0") var groupId: Long = 0L,
    @ColumnInfo(name = "user_order", defaultValue = "0") var userOrder: Long = 0L,
    /**
     * 0 untested, > 0 ms, -1 failed, [LATENCY_CONNECT_ONLY], [LATENCY_INCONCLUSIVE], [LATENCY_STALLED]; set it via
     * [recordLatency].
     */
    @ColumnInfo(name = "latency", defaultValue = "0") var latency: Int = 0,
    /** Epoch seconds of the latency measurement, 0 = never. */
    @ColumnInfo(name = "latency_at", defaultValue = "0") var latencyAt: Long = 0L,
    /** The core's rate strings ("12.34Mbps"), "N/A" after a failed speed test. */
    @ColumnInfo(name = "dl_speed") var dlSpeed: String? = null,
    @ColumnInfo(name = "ul_speed") var ulSpeed: String? = null,
    /** ISO country code of the egress. */
    @ColumnInfo(name = "test_country") var testCountry: String? = null,
    @ColumnInfo(name = "ip_out") var ipOut: String? = null,
    @ColumnInfo(name = "outbound_json") var outboundJson: String = "",
    /** Downloaded bytes (`traffic_dl`). */
    @ColumnInfo(name = "traffic_dl", defaultValue = "0") var rx: Long = 0L,
    /** Uploaded bytes (`traffic_up`). */
    @ColumnInfo(name = "traffic_up", defaultValue = "0") var tx: Long = 0L,
    /** The last test's error text; Android-only, never exported. */
    @ColumnInfo(name = "test_error") var testError: String? = null,
    /** The desktop's `service_checks`: the results of the per-service reachability checks. */
    @ColumnInfo(name = "service_checks", defaultValue = "") var serviceChecks: String = "",
    /** The desktop's `endpoint_json`: where the server address comes from (EndpointSource), `{}` = its own. */
    @ColumnInfo(name = "endpoint_json", defaultValue = "{}") var endpointJson: String = "{}",
    /** The desktop's `handshake_via`: the profile that carries this one's handshakes, -1 for none; see handshakeCarrier(). */
    @ColumnInfo(name = "handshake_via", defaultValue = "-1") var handshakeVia: Long = -1L,
) : Parcelable {

    @IgnoredOnParcel
    @Ignore
    private var cachedOutbound: Outbound? = null

    @IgnoredOnParcel
    @Ignore
    private var cachedType: String? = null

    @IgnoredOnParcel
    @Ignore
    private var cachedJson: String? = null

    /** The parsed profile: an [InvalidOutbound] when the type is unknown or [outboundJson] is not a JSON object. */
    @get:Ignore
    val outbound: Outbound
        get() = cachedOrNull() ?: parseOutbound(type, outboundJson).also {
            cachedOutbound = it
            cachedType = type
            cachedJson = outboundJson
        }

    // String.equals checks identity first, so the usual unchanged case costs no comparison of the JSON.
    private fun cachedOrNull(): Outbound? = cachedOutbound?.takeIf { cachedType == type && cachedJson == outboundJson }

    /** Stores [o] as the profile's data (type + compact ExportToJson + name) and keeps it as the parsed instance. */
    fun putOutbound(o: Outbound): ProxyEntity {
        type = o.type
        name = o.name
        outboundJson = o.exportToJson().toCompact()
        cachedOutbound = o
        cachedType = type
        cachedJson = outboundJson
        return this
    }

    /**
     * The lowercase display name, type and address on separate lines, what the profile search matches. An outbound
     * that is not parsed yet is parsed for this without being kept.
     */
    fun searchText(): String {
        val o = cachedOrNull() ?: parseOutbound(type, outboundJson)
        val displayType = o.displayType().ifEmpty { type }
        return (o.displayName().ifEmpty { displayType } + "\n" + displayType + "\n" + o.displayAddress() + "\n" +
            EndpointSources.effectiveHost(this)).lowercase()
    }

    fun displayName(): String = outbound.displayName().ifEmpty { displayType() }

    fun displayAddress(): String = EndpointSources.displayEffectiveAddress(this)

    fun displayType(): String = outbound.displayType().ifEmpty { type }

    fun exportLink(): String = outbound.exportToLink()

    fun exportJsonLink(strip: Boolean = false): String = outbound.exportJsonLink(strip)

    fun isChain(): Boolean = type == "chain"

    fun isEndpoint(): Boolean = outbound.isEndpoint()

    fun isXray(): Boolean = outbound.isXray()

    /** The desktop's duplicate key (Profile.cpp:87-90): the JSON link without the tag, or an unreadable profile's stored text. */
    fun dedupKey(): String = if (outbound.invalid) type + outboundJson else exportJsonLink(strip = true)

    fun requireChain(): Chain = outbound as? Chain ?: error("profile $id is not a chain")

    /** Still in the group and with the settings of [read], an earlier copy of this profile. */
    fun isStill(read: ProxyEntity): Boolean = groupId == read.groupId && type == read.type &&
        outboundJson == read.outboundJson && endpointJson == read.endpointJson && handshakeVia == read.handshakeVia

    // ------------------------------------------------------------------------------------------------ test results

    /** Profile.h:64; untested, no-network and stalled profiles are neither working nor unavailable. */
    fun isWorking(): Boolean = ProxyEntity.isWorking(latency)

    fun isUnavailable(): Boolean = ProxyEntity.isUnavailable(latency)

    /** Profile::SetLatency: stamps [latencyAt], a 0 reset clears it. */
    fun recordLatency(ms: Int) {
        latency = ms
        latencyAt = if (ms == 0) 0L else System.currentTimeMillis() / 1000
    }

    fun hasTestResults(): Boolean = latency != 0 || testCountry != null || ipOut != null || dlSpeed != null ||
        ulSpeed != null || testError != null || serviceChecks.isNotEmpty()

    /**
     * TestRunner::applyUrlResult: [code] is the [latency] to store; only a failed test keeps its [error]. An aborted test
     * changes nothing and returns false, so nothing is saved.
     */
    fun applyUrlResult(code: Int, error: String): Boolean {
        if (isTestAborted(error)) return false
        recordLatency(code)
        testError = error.takeIf { isUnavailable(code) }
        return true
    }

    /**
     * TestRunner::applyIpResult: an error clears the egress IP and country; an aborted test changes nothing and
     * returns false.
     */
    fun applyIpResult(ip: String, country: String, error: String): Boolean {
        if (isTestAborted(error)) return false
        if (error.isEmpty()) {
            ipOut = ip
            testCountry = country
            testError = null
        } else {
            ipOut = null
            testCountry = null
            testError = error
        }
        return true
    }

    /**
     * The speed-test result of TestRunner::runSpeedProbe: the core's rate strings, "N/A" for an error; latency and
     * country are the URL and IP tests'. An aborted or never-measured result changes nothing and returns false.
     */
    fun applySpeedResult(dl: String, ul: String, error: String): Boolean {
        if (!isSpeedMeasured(dl, ul, error)) return false
        if (error.isEmpty()) {
            dlSpeed = dl
            ulSpeed = ul
            testError = null
        } else {
            dlSpeed = SPEED_NA
            ulSpeed = SPEED_NA
            testError = error
        }
        return true
    }

    companion object {
        const val TABLE = "profiles"

        /** kLatencyConnectOnly (Profile.h:37): the egress probe failed but the VPN tunnel is up. */
        const val LATENCY_CONNECT_ONLY = -2

        /** kLatencyInconclusive (Profile.h:41): failed while the local network was down, so it says nothing. */
        const val LATENCY_INCONCLUSIVE = -3

        /** kLatencyStalled (Profile.h): passed the test, but freezes under load. */
        const val LATENCY_STALLED = -4

        /** The rate text of a failed speed test. */
        const val SPEED_NA = "N/A"

        /** Profile::IsWorking for a latency code: a measured latency or a connect-only tunnel. */
        @JvmStatic
        fun isWorking(latency: Int): Boolean = latency > 0 || latency == LATENCY_CONNECT_ONLY

        /**
         * Profile::IsUnavailable for a latency code: a failed test; connect-only counts as working, a no-network result
         * and a stall, which depends on the user's network, as neither.
         */
        @JvmStatic
        fun isUnavailable(latency: Int): Boolean = latency < 0 && latency != LATENCY_CONNECT_ONLY &&
            latency != LATENCY_INCONCLUSIVE && latency != LATENCY_STALLED

        /** Profile::HasLatencyResult: untested and no-network results count as never measured. */
        @JvmStatic
        fun hasLatencyResult(latency: Int): Boolean = latency != 0 && latency != LATENCY_INCONCLUSIVE

        /** TestRunner.cpp:37-39. */
        @JvmStatic
        fun isTestAborted(error: String): Boolean =
            error.contains("test aborted") || error.contains("context canceled")

        /**
         * Whether a speed result has anything to store: a stop during the server lookup comes back with neither an
         * error nor a speed.
         */
        @JvmStatic
        fun isSpeedMeasured(dl: String, ul: String, error: String): Boolean =
            !isTestAborted(error) && (error.isNotEmpty() || dl.isNotEmpty() || ul.isNotEmpty())

        /** CountryCodeToFlag: each letter shifted to its regional indicator symbol. */
        @JvmStatic
        fun countryFlag(code: String): String {
            val sb = StringBuilder()
            code.uppercase().forEach { c -> sb.appendCodePoint(c.code + 0x1F1A5) }
            return sb.toString()
        }

        /**
         * The stored (type, JSON) pair as an [Outbound]: an [InvalidOutbound] for an unknown type or unparsable
         * text; a blank or empty document yields the type's defaults (a freshly created profile).
         */
        @JvmStatic
        fun parseOutbound(type: String, json: String): Outbound {
            val outbound = OutboundFactory.newByType(type)
            if (outbound.invalid) return outbound
            val obj = if (json.isBlank()) JsonObject() else JsonInput.parseObjectOrNull(json) ?: return InvalidOutbound(type)
            if (obj.isNotEmpty()) outbound.parseFromJson(obj)
            return outbound
        }
    }

    @androidx.room.Dao
    interface Dao {

        @Query("SELECT `id` FROM `profiles` WHERE `gid` = :groupId ORDER BY `user_order`, `id`")
        fun getIdsByGroup(groupId: Long): List<Long>

        /** The group's members in list order without their data. */
        @Query("SELECT `id`, `gid`, `type`, `name` FROM `profiles` WHERE `gid` = :groupId ORDER BY `user_order`, `id`")
        fun getNamesByGroup(groupId: Long): List<ProfileName>

        /** The lowest id whose stored name is [name]. */
        @Query("SELECT `id` FROM `profiles` WHERE `name` = :name ORDER BY `id` LIMIT 1")
        fun idByName(name: String): Long?

        /** The profiles with an endpoint source of their own in the groups kept sorted by [sortMethod]. */
        @Query(
            "SELECT `id` FROM `profiles` WHERE `endpoint_json` != '{}' AND `gid` IN " +
                "(SELECT `id` FROM `groups` WHERE `sort_method` = :sortMethod)"
        )
        fun idsWithEndpointSource(sortMethod: Int): List<Long>

        /** The profiles without a stored name, by id; their display name comes from the outbound. */
        @Query("SELECT * FROM `profiles` WHERE `name` IS NULL OR `name` = '' ORDER BY `id`")
        fun getUnnamed(): List<ProxyEntity>

        /** The groups of [proxyIds] (at most 999 ids per call on old SQLite). */
        @Query("SELECT DISTINCT `gid` FROM `profiles` WHERE `id` IN (:proxyIds)")
        fun groupsOf(proxyIds: List<Long>): List<Long>

        /** Which of [proxyIds] exist (at most 999 ids per call on old SQLite). */
        @Query("SELECT `id` FROM `profiles` WHERE `id` IN (:proxyIds)")
        fun existingIds(proxyIds: List<Long>): List<Long>

        /** Which of [proxyIds] are [isUnavailable] (at most 999 ids per call on old SQLite). */
        @Query("SELECT `id` FROM `profiles` WHERE `id` IN (:proxyIds) AND `latency` = -1")
        fun unavailableAmong(proxyIds: List<Long>): List<Long>

        /** Which of [proxyIds] exist outside group [groupId] (at most 998 ids per call on old SQLite). */
        @Query("SELECT `id` FROM `profiles` WHERE `id` IN (:proxyIds) AND `gid` != :groupId")
        fun idsOutsideGroup(proxyIds: List<Long>, groupId: Long): List<Long>

        /** The group's members with their stored positions, in list order. */
        @Query("SELECT `id`, `user_order` FROM `profiles` WHERE `gid` = :groupId ORDER BY `user_order`, `id`")
        fun getPositionsByGroup(groupId: Long): List<ProfilePosition>

        /** The position of [proxyId] when it is a member of group [groupId]. */
        @Query("SELECT `user_order` FROM `profiles` WHERE `id` = :proxyId AND `gid` = :groupId")
        fun orderInGroup(proxyId: Long, groupId: Long): Long?

        /** Whether the group's positions are exactly 0..n-1. */
        @Query(
            "SELECT COUNT(*) = COUNT(DISTINCT `user_order`) AND COALESCE(MIN(`user_order`), 0) = 0 " +
                "AND COALESCE(MAX(`user_order`), -1) = COUNT(*) - 1 FROM `profiles` WHERE `gid` = :groupId"
        )
        fun isDense(groupId: Long): Boolean

        /** Closes the gap the row at [order] left in group [groupId]. */
        @Query("UPDATE `profiles` SET `user_order` = `user_order` - 1 WHERE `gid` = :groupId AND `user_order` > :order")
        fun closeGap(groupId: Long, order: Long)

        /**
         * The group's members without their data: `type`, `outbound_json` and `service_checks` are empty,
         * `endpoint_json` is `{}`, `handshake_via` -1, `name`, `test_country` and `test_error` null, so only the keys that
         * read plain columns (test results, traffic) can be taken from them.
         */
        @Query(
            "SELECT `id`, '' AS `type`, NULL AS `name`, `gid`, `user_order`, `latency`, `latency_at`, `dl_speed`, " +
                "`ul_speed`, NULL AS `test_country`, `ip_out`, '' AS `outbound_json`, `traffic_dl`, `traffic_up`, " +
                "NULL AS `test_error`, '' AS `service_checks`, '{}' AS `endpoint_json`, -1 AS `handshake_via` " +
                "FROM `profiles` WHERE `gid` = :groupId"
        )
        fun getWithoutDataByGroup(groupId: Long): List<ProxyEntity>

        /** [getWithoutDataByGroup] for [proxyIds] (at most 999 ids per call on old SQLite). */
        @Query(
            "SELECT `id`, '' AS `type`, NULL AS `name`, `gid`, `user_order`, `latency`, `latency_at`, `dl_speed`, " +
                "`ul_speed`, NULL AS `test_country`, `ip_out`, '' AS `outbound_json`, `traffic_dl`, `traffic_up`, " +
                "NULL AS `test_error`, '' AS `service_checks`, '{}' AS `endpoint_json`, -1 AS `handshake_via` FROM `profiles` " +
                "WHERE `id` IN (:proxyIds)"
        )
        fun getWithoutData(proxyIds: List<Long>): List<ProxyEntity>

        /** The group's members in list order. */
        @Query("SELECT * FROM `profiles` WHERE `gid` = :groupId ORDER BY `user_order`, `id`")
        fun getByGroup(groupId: Long): List<ProxyEntity>

        @Query("SELECT * FROM `profiles` WHERE `id` IN (:proxyIds)")
        fun getEntities(proxyIds: List<Long>): List<ProxyEntity>

        @Query("SELECT COUNT(*) FROM `profiles` WHERE `gid` = :groupId")
        fun countByGroup(groupId: Long): Long

        @Query("SELECT COALESCE(MAX(`user_order`), -1) + 1 FROM `profiles` WHERE `gid` = :groupId")
        fun nextOrder(groupId: Long): Long

        @Query("SELECT * FROM `profiles` WHERE `id` = :proxyId")
        fun getById(proxyId: Long): ProxyEntity?

        @Query("DELETE FROM `profiles` WHERE `id` IN (:proxyIds)")
        fun deleteByIds(proxyIds: List<Long>): Int

        /** Writes only a row whose order differs, so reordering a long group touches only the moved rows. */
        @Query("UPDATE `profiles` SET `user_order` = :order WHERE `id` = :proxyId AND `user_order` != :order")
        fun setUserOrder(proxyId: Long, order: Long)

        @Query("UPDATE `profiles` SET `gid` = :groupId, `user_order` = :order WHERE `id` = :proxyId")
        fun setGroup(proxyId: Long, groupId: Long, order: Long)

        /** New data for a profile in place (subscription update, resolved address): test results and traffic stay. */
        @Query("UPDATE `profiles` SET `type` = :type, `name` = :name, `outbound_json` = :outboundJson WHERE `id` = :proxyId")
        fun updateOutbound(proxyId: Long, type: String, name: String?, outboundJson: String): Int

        @Query("UPDATE `profiles` SET `endpoint_json` = :endpointJson WHERE `id` = :proxyId")
        fun updateEndpointJson(proxyId: Long, endpointJson: String): Int

        @Query("UPDATE `profiles` SET `handshake_via` = :carrierId WHERE `id` = :proxyId AND `handshake_via` != :carrierId")
        fun updateHandshakeVia(proxyId: Long, carrierId: Long): Int

        @Query("UPDATE `profiles` SET `traffic_dl` = `traffic_dl` + :rx, `traffic_up` = `traffic_up` + :tx WHERE `id` = :proxyId")
        fun addTraffic(proxyId: Long, rx: Long, tx: Long): Int

        @Query("UPDATE `profiles` SET `traffic_dl` = 0, `traffic_up` = 0 WHERE `id` IN (:profileIds)")
        fun resetTraffic(profileIds: LongArray): Int

        @Query(
            "UPDATE `profiles` SET `latency` = :latency, `latency_at` = :latencyAt, `dl_speed` = :dlSpeed, " +
                "`ul_speed` = :ulSpeed, `test_country` = :testCountry, `ip_out` = :ipOut, `test_error` = :testError " +
                "WHERE `id` = :proxyId"
        )
        fun updateTestResult(
            proxyId: Long,
            latency: Int,
            latencyAt: Long,
            dlSpeed: String?,
            ulSpeed: String?,
            testCountry: String?,
            ipOut: String?,
            testError: String?,
        ): Int

        /**
         * A latency result alone, written only when [latency] differs from the stored one, which stays when it is newer,
         * or a stall found at [keepStallSince] (epoch seconds) or later.
         */
        @Query(
            "UPDATE `profiles` SET `latency` = :latency, `latency_at` = :latencyAt, `test_error` = :testError " +
                "WHERE `id` = :proxyId AND `latency` != :latency AND `latency_at` <= :latencyAt " +
                "AND NOT (`latency` = $LATENCY_STALLED AND `latency_at` >= :keepStallSince)"
        )
        fun updateLatency(proxyId: Long, latency: Int, latencyAt: Long, testError: String?, keepStallSince: Long): Int

        /** TestRunner::applyServiceResult: the `service_checks` document alone. */
        @Query("UPDATE `profiles` SET `service_checks` = :document WHERE `id` = :proxyId")
        fun updateServiceChecks(proxyId: Long, document: String): Int

        @Query(
            "UPDATE `profiles` SET `latency` = 0, `latency_at` = 0, `dl_speed` = NULL, `ul_speed` = NULL, " +
                "`test_country` = NULL, `ip_out` = NULL, `test_error` = NULL, `service_checks` = '' " +
                "WHERE `id` IN (:profileIds)"
        )
        fun clearTestResults(profileIds: List<Long>): Int

        @Query(
            "UPDATE `profiles` SET `latency` = 0, `latency_at` = 0, `dl_speed` = NULL, `ul_speed` = NULL, " +
                "`test_country` = NULL, `ip_out` = NULL, `test_error` = NULL, `service_checks` = '' " +
                "WHERE `gid` = :groupId"
        )
        fun clearGroupTestResults(groupId: Long): Int

        @Insert
        fun addProxy(proxy: ProxyEntity): Long

        @Insert
        fun insert(proxies: List<ProxyEntity>): List<Long>

        /**
         * ClearTestResults(Latency) over a group. The error text belongs to the last test, which failed: it goes with a
         * failed latency unless a failed speed test may own it.
         */
        @Query(
            "UPDATE `profiles` SET `latency` = 0, `latency_at` = 0, `test_error` = CASE WHEN `latency` = -1 AND " +
                "COALESCE(`dl_speed`, '') != 'N/A' THEN NULL ELSE `test_error` END WHERE `gid` = :groupId"
        )
        fun clearGroupLatency(groupId: Long): Int

        /** ClearTestResults(Ip) over a group; the error text stays while a failed latency or speed test may own it. */
        @Query(
            "UPDATE `profiles` SET `ip_out` = NULL, `test_country` = NULL, `test_error` = CASE WHEN `latency` = -1 OR " +
                "`dl_speed` = 'N/A' THEN `test_error` END WHERE `gid` = :groupId"
        )
        fun clearGroupExitIp(groupId: Long): Int

        /** ClearTestResults(Speed) over a group; the error text goes with a failed speed test unless a failed latency may own it. */
        @Query(
            "UPDATE `profiles` SET `dl_speed` = NULL, `ul_speed` = NULL, `test_error` = CASE WHEN `dl_speed` = 'N/A' AND " +
                "`latency` != -1 THEN NULL ELSE `test_error` END WHERE `gid` = :groupId"
        )
        fun clearGroupSpeed(groupId: Long): Int

        /** ClearTestResults(Service) over a group. */
        @Query("UPDATE `profiles` SET `service_checks` = '' WHERE `gid` = :groupId")
        fun clearGroupServiceChecks(groupId: Long): Int
    }
}

/** A profile row without its data: list order, names and types. */
data class ProfileName(
    @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "gid") val groupId: Long,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "name") val name: String?,
)

/** A profile's stored position in its group. */
data class ProfilePosition(
    @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "user_order") val userOrder: Long,
)
