package io.nekohasekai.sagernet.bg.scan

import android.os.Parcelable
import io.nekohasekai.sagernet.scan.IpScan
import kotlinx.parcelize.Parcelize

/** One run as [ScanEngine] reports it to the UI (ICoreService.scanState, IScanCallback). */
@Parcelize
data class ScanRunState(
    /** The saved scan's id, or the finder run's id (< 0). */
    val id: Long,
    val running: Boolean,
    /** A pause was asked for and the run is winding down. */
    val stopping: Boolean,
    /** Running while it runs; afterwards the row's status, for finders Completed or Failed. */
    val status: IpScan.Status,
    /** The phase while running, e.g. "Probing". */
    val stage: String,
    /** Resolver scans: targets done and in total; finders: seconds of the search budget used and the budget. */
    val tested: Long,
    val total: Long,
    /** Hits: saved results of this pass, or confirmed finder endpoints. */
    val found: Int,
    /** Results a rescan removed. */
    val removed: Int,
    /** The last [ScanLiveState.LOG_LINES] log lines, newest last; kept after the run ends. */
    val log: List<String>,
    /** Why the run stopped; empty when it completed or was paused. */
    val error: String,
    /** Finders: the endpoints answered only with AmneziaWG junk, apply with junk. */
    val warpJunk: Boolean,
    /** Finders: MASQUE answered only over HTTP/2, apply with the HTTP/2 fallback. */
    val warpHttp2: Boolean,
    /** Finders: confirmed endpoints, best first, those outside the node filter included. */
    val hits: List<WarpHit>,
) : Parcelable {
    constructor(id: Long, state: ScanLiveState, status: IpScan.Status) : this(
        id, state.running, state.stopping, status, state.stage, state.tested, state.total, state.found, state.removed,
        state.log, state.error, state.warpJunk, state.warpHttp2, state.hits,
    )

    /** A WARP finder run, else a saved resolver scan. */
    val finder: Boolean get() = id < 0
}
