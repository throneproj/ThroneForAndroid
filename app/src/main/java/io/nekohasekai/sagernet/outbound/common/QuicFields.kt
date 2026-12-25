package io.nekohasekai.sagernet.outbound.common

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.link.ParsedLink
import io.nekohasekai.sagernet.outbound.link.readQueryFlag
import io.nekohasekai.sagernet.validation.Issue
import io.nekohasekai.sagernet.validation.ParseDiag
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.Validation
import io.nekohasekai.sagernet.validation.addIssue
import io.nekohasekai.sagernet.validation.keepOnImport
import io.nekohasekai.sagernet.validation.readChecked
import io.nekohasekai.sagernet.validation.readQueryChecked
import io.nekohasekai.sagernet.validation.readQueryInt
import io.nekohasekai.sagernet.validation.vtr

private val QUIC_RECEIVE_WINDOWS = listOf("stream_receive_window", "connection_receive_window")

/** memoryBytesJson (QUICFields.cpp): sing-box MemoryBytes takes a JSON integer, or a string that must carry a unit ("1m"); a bare digit string fails. */
internal fun memoryBytesJson(text: String): Any {
    if (text.isEmpty() || !text.all { it in '0'..'9' }) return text
    return text.toLongOrNull() ?: text
}

/** A stored number as its digits, else the trimmed text; a negative or fractional number is reported and dropped. */
private fun memoryBytesText(obj: JsonObject, key: String): String {
    val value = obj[key]
    if (value !is Long && value !is Double) return QtStrings.trimmed(obj.string(key))
    val bytes = when (value) {
        is Long -> value
        is Double -> if (value == Math.rint(value) && value >= 0 && value < 9.223372036854775807E18) value.toLong() else -1L
        else -> -1L
    }
    if (bytes >= 0) return bytes.toString()
    ParseDiag.warn(key, vtr(R.string.validation_quic_receive_window))
    return ""
}

/** ReadMemoryBytes (QUICFields.cpp): the receive window at [key], else [current]; see [keepOnImport]. */
internal fun readMemoryBytes(obj: JsonObject, key: String, current: String): String {
    if (!obj.contains(key)) return current
    val value = memoryBytesText(obj, key)
    return if (keepOnImport(key, value, Validation.Rules.memoryBytes(true))) value else current
}

/** The Checks of QUICFields.h. */
object QuicChecks {
    /** quic-go silently clamps any other size into 1200..1452. */
    @JvmStatic
    fun quicInitialPacketSize(text: String): String {
        val value = Validation.toInt(text)
        if (text.isBlank() || value == 0L || (value != null && value in 1200L..1452L)) return ""
        return vtr(R.string.validation_quic_initial_packet_size)
    }
}

/**
 * QUICFields (include/configs/common/QUICFields.h, src/configs/common/QUICFields.cpp): built flat into the
 * hysteria/tuic/masque outbounds; empty / 0 means "no override".
 */
class QuicFields {
    @JvmField var idle_timeout: String = ""
    @JvmField var keep_alive_period: String = ""
    @JvmField var stream_receive_window: String = ""
    @JvmField var connection_receive_window: String = ""
    @JvmField var max_concurrent_streams: Int = 0
    @JvmField var initial_packet_size: Int = 0
    @JvmField var disable_path_mtu_discovery: Boolean = false
    @JvmField var disable_path_mtu_discovery_unspecified: Boolean = true

    /** QUICFields::ParseFromLink (QUICFields.cpp). */
    fun parseFromLink(url: ParsedLink): Boolean {
        if (!url.isValid) return false
        val q = url.query
        idle_timeout = readQueryChecked(q, "quic_idle_timeout", idle_timeout) { Validation.duration(it) }
        keep_alive_period = readQueryChecked(q, "quic_keep_alive_period", keep_alive_period) { Validation.duration(it) }
        stream_receive_window = readQueryChecked(q, "quic_stream_receive_window", stream_receive_window) { Validation.memoryBytes(it, true) }
        connection_receive_window = readQueryChecked(q, "quic_connection_receive_window", connection_receive_window) { Validation.memoryBytes(it, true) }
        max_concurrent_streams = readQueryInt(q, "quic_max_concurrent_streams", max_concurrent_streams)
        initial_packet_size = QtStrings.toInt(
            readQueryChecked(q, "quic_initial_packet_size", initial_packet_size.toString(), QuicChecks::quicInitialPacketSize),
        )
        disable_path_mtu_discovery = readQueryFlag(q, "quic_disable_path_mtu_discovery", disable_path_mtu_discovery)
        disable_path_mtu_discovery_unspecified = !q.has("quic_disable_path_mtu_discovery")
        return true
    }

    /** QUICFields::ParseFromJson (QUICFields.cpp); also the DB loader, so only an import ([ParseDiag.active]) drops values. */
    fun parseFromJson(obj: JsonObject): Boolean {
        if (obj.isEmpty()) return false
        idle_timeout = readChecked(obj, "idle_timeout", idle_timeout) { Validation.duration(it) }
        keep_alive_period = readChecked(obj, "keep_alive_period", keep_alive_period) { Validation.duration(it) }
        stream_receive_window = readMemoryBytes(obj, "stream_receive_window", stream_receive_window)
        connection_receive_window = readMemoryBytes(obj, "connection_receive_window", connection_receive_window)
        if (obj.contains("max_concurrent_streams")) max_concurrent_streams = obj.int("max_concurrent_streams")
        initial_packet_size = readChecked(obj, "initial_packet_size", initial_packet_size, rule = QuicChecks::quicInitialPacketSize)
        if (obj.contains("disable_path_mtu_discovery")) {
            disable_path_mtu_discovery = obj.bool("disable_path_mtu_discovery")
            disable_path_mtu_discovery_unspecified = false
        } else {
            disable_path_mtu_discovery_unspecified = true
        }
        return true
    }

    /** QUICFields::ExportToLink (QUICFields.cpp). */
    fun exportToLink(): List<Pair<String, String>> {
        val q = ArrayList<Pair<String, String>>()
        if (idle_timeout.isNotEmpty()) q.add("quic_idle_timeout" to idle_timeout)
        if (keep_alive_period.isNotEmpty()) q.add("quic_keep_alive_period" to keep_alive_period)
        if (stream_receive_window.isNotEmpty()) q.add("quic_stream_receive_window" to stream_receive_window)
        if (connection_receive_window.isNotEmpty()) q.add("quic_connection_receive_window" to connection_receive_window)
        if (max_concurrent_streams > 0) q.add("quic_max_concurrent_streams" to max_concurrent_streams.toString())
        if (initial_packet_size > 0) q.add("quic_initial_packet_size" to initial_packet_size.toString())
        if (!disable_path_mtu_discovery_unspecified) q.add("quic_disable_path_mtu_discovery" to if (disable_path_mtu_discovery) "true" else "false")
        return q
    }

    /** QUICFields::ExportToJson (QUICFields.cpp). */
    fun exportToJson(): JsonObject {
        val obj = JsonObject()
        if (idle_timeout.isNotEmpty()) obj["idle_timeout"] = idle_timeout
        if (keep_alive_period.isNotEmpty()) obj["keep_alive_period"] = keep_alive_period
        if (stream_receive_window.isNotEmpty()) obj["stream_receive_window"] = stream_receive_window
        if (connection_receive_window.isNotEmpty()) obj["connection_receive_window"] = connection_receive_window
        if (max_concurrent_streams > 0) obj["max_concurrent_streams"] = max_concurrent_streams
        if (initial_packet_size > 0) obj["initial_packet_size"] = initial_packet_size
        if (!disable_path_mtu_discovery_unspecified) obj["disable_path_mtu_discovery"] = disable_path_mtu_discovery
        return obj
    }

    /** QUICFields::Build (QUICFields.cpp): the global h2_/quic_ settings fill in whatever the profile leaves empty; bare byte counts become JSON numbers. */
    fun build(ctx: BuildContext): JsonObject {
        val obj = exportToJson()
        val idleTimeout = ctx.h2IdleTimeout.trim()
        val keepAlivePeriod = ctx.h2KeepAlivePeriod.trim()
        val streamReceiveWindow = ctx.h2StreamReceiveWindow.trim()
        val connectionReceiveWindow = ctx.h2ConnectionReceiveWindow.trim()
        if (idle_timeout.isEmpty() && idleTimeout.isNotEmpty()) obj["idle_timeout"] = idleTimeout
        if (keep_alive_period.isEmpty() && keepAlivePeriod.isNotEmpty()) obj["keep_alive_period"] = keepAlivePeriod
        if (stream_receive_window.isEmpty() && streamReceiveWindow.isNotEmpty()) obj["stream_receive_window"] = streamReceiveWindow
        if (connection_receive_window.isEmpty() && connectionReceiveWindow.isNotEmpty()) obj["connection_receive_window"] = connectionReceiveWindow
        if (max_concurrent_streams <= 0 && ctx.h2MaxConcurrentStreams > 0) obj["max_concurrent_streams"] = ctx.h2MaxConcurrentStreams
        if (initial_packet_size <= 0 && ctx.quicInitialPacketSize > 0) obj["initial_packet_size"] = ctx.quicInitialPacketSize
        if (disable_path_mtu_discovery_unspecified && ctx.quicDisablePathMtuDiscovery) obj["disable_path_mtu_discovery"] = true
        for (key in QUIC_RECEIVE_WINDOWS) {
            if (obj.contains(key)) obj[key] = memoryBytesJson(obj.string(key).trim())
        }
        return obj
    }

    /** QUICFields::Validate (QUICFields.cpp). */
    fun validate(issues: MutableList<Issue>) {
        issues.addIssue(Severity.Error, "idle_timeout", Validation.duration(idle_timeout), idle_timeout)
        issues.addIssue(Severity.Error, "keep_alive_period", Validation.duration(keep_alive_period), keep_alive_period)
        issues.addIssue(Severity.Error, "stream_receive_window", Validation.memoryBytes(stream_receive_window, true), stream_receive_window)
        issues.addIssue(Severity.Error, "connection_receive_window", Validation.memoryBytes(connection_receive_window, true), connection_receive_window)
        val packetSize = initial_packet_size.toString()
        issues.addIssue(Severity.Error, "initial_packet_size", QuicChecks.quicInitialPacketSize(packetSize), packetSize)
    }
}
