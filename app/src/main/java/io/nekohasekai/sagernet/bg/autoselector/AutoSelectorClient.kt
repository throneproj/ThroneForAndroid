package io.nekohasekai.sagernet.bg.autoselector

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The UI's copy of the service's auto-selector report, fed by every
 * [io.nekohasekai.sagernet.bg.SagerConnection].
 */
object AutoSelectorClient {

    private val mutableReport = MutableStateFlow(AutoSelectorReport.IDLE)

    val report: StateFlow<AutoSelectorReport> = mutableReport

    fun update(report: AutoSelectorReport) {
        mutableReport.value = report
    }

    /** The service process went away. */
    fun reset() {
        mutableReport.value = AutoSelectorReport.IDLE
    }
}
