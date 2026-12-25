package io.nekohasekai.sagernet.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.utils.Theme
import io.nekohasekai.sagernet.widget.applyTopInset

abstract class ThemedActivity : AppCompatActivity {
    constructor() : super()
    constructor(contentLayoutId: Int) : super(contentLayoutId)

    companion object {
        // The scrims androidx.activity uses for 3-button navigation before API 29 (from 29 the system draws one).
        private val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        private val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)

        private const val EDITOR_GUARD_MS = 2000L
    }

    var themeResId = 0
    var uiMode = 0
    open val isDialog = false

    /** Dark status bar icons (a light toolbar colour). */
    var lightStatusBar = false
        private set

    /** The last message made here, shown or not. */
    var lastSnackbar: Snackbar? = null
        private set

    /** The last bar with an undo: a message in its place commits the delete. */
    var undoBar: Snackbar? = null

    // Before AppCompat derives this activity's configuration from the default night mode.
    override fun attachBaseContext(newBase: Context) {
        Theme.applyNightTheme()
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!isDialog) {
            Theme.apply(this)
        } else {
            Theme.applyDialog(this)
        }
        if (!isDialog) enableEdgeToEdge(statusBarStyle(), navigationBarStyle())

        super.onCreate(savedInstanceState)

        uiMode = resources.configuration.uiMode
        if (!isDialog) ReloadHint.observe(this)
    }

    /** Every screen over the main window follows the service itself: Android may bring it back alone or close what is beneath. */
    private val follower = SagerConnection(SagerConnection.CONNECTION_ID_SHORTCUT, true)

    private val followed = object : SagerConnection.Callback {
        override fun onServiceConnected(service: ISagerNetService) = heard(DataStore.serviceState)
        override fun onServiceDisconnected() {
            // Android ends the VPN service of the mode just left when it is hidden; the state is that of the new one.
            if (!follower.outdated) heard(BaseService.State.Idle)
        }
        override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) = heard(state)
        override fun onBinderDied() {
            follower.disconnect(this@ThemedActivity)
            follower.connect(this@ThemedActivity, this)
        }

        private fun heard(state: BaseService.State) {
            DataStore.serviceState = state
            ReloadHint.serviceIs(state)
            onServiceStateChanged()
        }
    }

    /** The service told this screen its state, now in [DataStore.serviceState]. */
    protected open fun onServiceStateChanged() {}

    override fun onDestroy() {
        follower.disconnect(this)
        super.onDestroy()
    }

    /** Status bar icons in contrast to the toolbar colour (dark icons on light bars such as the white theme's). */
    private fun statusBarStyle(): SystemBarStyle {
        val toolbar = MaterialColors.getColor(this, R.attr.colorPrimary, Color.BLACK)
        lightStatusBar = ColorUtils.calculateLuminance(toolbar) > 0.5
        return if (lightStatusBar) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
    }

    /** Navigation bar icons follow the window background; 3-button navigation keeps a scrim. */
    private fun navigationBarStyle() = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { Theme.usingNightMode() }

    override fun onContentChanged() {
        super.onContentChanged()
        findViewById<AppBarLayout>(R.id.appbar)?.applyTopInset()
    }

    override fun setTheme(resId: Int) {
        super.setTheme(resId)

        themeResId = resId
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        if (newConfig.uiMode != uiMode) {
            uiMode = newConfig.uiMode
            ActivityCompat.recreate(this)
        }
    }

    /** When an editor was opened from this screen (elapsedRealtime), 0 once the screen is back. */
    private var editorOpenedAt = 0L

    override fun onResume() {
        super.onResume()
        editorOpenedAt = 0L
        if (isDialog || this is MainActivity) return
        // Closes it only when it watches the service of another mode.
        if (follower.outdated) follower.disconnect(this)
        follower.connect(this, followed)
    }

    /** Every screen is started through here. A second quick tap must not open a second editor: they share one store. */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (opensEditor(intent)) {
            val now = SystemClock.elapsedRealtime()
            if (now - editorOpenedAt < EDITOR_GUARD_MS) return
            editorOpenedAt = now
        }
        super.startActivityForResult(intent, requestCode, options)
    }

    private fun opensEditor(intent: Intent): Boolean {
        val screen = intent.component?.takeIf { it.packageName == packageName } ?: return false
        return EditorActivity::class.java.isAssignableFrom(Class.forName(screen.className))
    }

    fun snackbar(@StringRes resId: Int): Snackbar = snackbar("").setText(resId)
    fun snackbar(text: CharSequence): Snackbar = snackbarInternal(text).apply {
        lastSnackbar = this
        view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).apply {
            maxLines = 10
        }
    }

    internal open fun snackbarInternal(text: CharSequence): Snackbar =
        Snackbar.make(findViewById(android.R.id.content), text, Snackbar.LENGTH_LONG)

}
