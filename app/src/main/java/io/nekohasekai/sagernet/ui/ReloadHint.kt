package io.nekohasekai.sagernet.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The question whether to reload the running connection (StartCoordinator::noteRestartNeeded): the screen in front
 * asks until it was answered or shown for its whole time, or until the service starts anew or stops.
 */
object ReloadHint {

    private const val POLL_MS = 300L

    /** The changes nobody was asked about yet; each one asks again. */
    private val changes = MutableStateFlow(0)

    /** The last state a screen reported; a screen that opens later reports it once more. */
    private var heard = BaseService.State.Idle

    fun raise() {
        // Idle: this process has not heard yet whether the service runs.
        val state = DataStore.serviceState
        if (state.started || state == BaseService.State.Idle) changes.update { it + 1 }
    }

    /** A stop or a new start answers it; Idle only stands in until the service has told its state. */
    fun serviceIs(state: BaseService.State) {
        if (state == heard) return
        heard = state
        if (state != BaseService.State.Idle && !state.connected) changes.value = 0
    }

    fun observe(activity: ThemedActivity) {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                changes.collectLatest { count ->
                    while (changes.value > 0) {
                        while (!canAsk(activity)) delay(POLL_MS)
                        ask(activity, count)
                    }
                }
            }
        }
    }

    /** Not under a dialog or in a closing screen, nor in place of another message: replacing an undo commits its delete. */
    private fun canAsk(activity: ThemedActivity) = DataStore.serviceState.started &&
        activity.hasWindowFocus() && !activity.isFinishing && activity.lastSnackbar?.isShownOrQueued != true

    private suspend fun ask(activity: ThemedActivity, count: Int) {
        val bar = activity.snackbar(R.string.need_reload).setAction(R.string.apply) { SagerNet.reloadService() }
        bar.addCallback(object : Snackbar.Callback() {
            override fun onDismissed(bar: Snackbar, event: Int) {
                // A change that came while the answered question was closing asks again.
                if (event != DISMISS_EVENT_CONSECUTIVE && event != DISMISS_EVENT_MANUAL) changes.compareAndSet(count, 0)
            }
        })
        bar.show()
        try {
            while (bar.isShownOrQueued) delay(POLL_MS)
        } finally {
            bar.dismiss()
        }
    }
}
