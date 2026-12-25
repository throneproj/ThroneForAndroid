package io.nekohasekai.sagernet.ui

import io.nekohasekai.sagernet.ktx.Logs
import java.lang.ref.WeakReference

object MessageStore {
    private var currentActivity: WeakReference<MainActivity>? = null

    fun setCurrentActivity(activity: MainActivity) {
        currentActivity = WeakReference(activity)
    }

    /** The recorded main window (it may be destroyed already; callers check). */
    fun getCurrentActivity(): MainActivity? = currentActivity?.get()

    fun showMessage(message: String) {
        try {
            getCurrentActivity()?.snackbar(message)?.show()
        } catch (e: Exception) {
            Logs.w("Failed to show snackbar", e)
        }
    }
}
