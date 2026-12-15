package io.nekohasekai.sagernet.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ui.ThemedActivity
import io.nekohasekai.sagernet.utils.Theme
import io.nekohasekai.sagernet.widget.applyListInsets

/**
 * One settings screen opened from elsewhere (the Routing screen, a start error, a prompt) over the screen that opened
 * it, so back returns there instead of to the settings root. Screens it opens from a preference stack inside it.
 */
class SettingsScreenActivity : ThemedActivity(R.layout.layout_settings_screen),
    PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {

    companion object {
        private const val EXTRA_SCREEN = "screen"
        private const val EXTRA_TITLE = "title"

        fun intent(context: Context, fragmentClass: String, title: CharSequence): Intent =
            Intent(context, SettingsScreenActivity::class.java)
                .putExtra(EXTRA_SCREEN, fragmentClass)
                .putExtra(EXTRA_TITLE, title)
    }

    private lateinit var toolbar: Toolbar

    private val listInsets = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
            (f as? PreferenceFragmentCompat)?.listView?.applyListInsets()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        toolbar = findViewById(R.id.toolbar)
        toolbar.setNavigationIcon(R.drawable.baseline_arrow_back_24)
        toolbar.setNavigationContentDescription(R.string.navigation_back)
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        if (Theme.isWhiteTheme()) {
            val black = ContextCompat.getColor(this, R.color.black)
            toolbar.setTitleTextColor(black)
            toolbar.navigationIcon?.setTint(black)
        }
        supportFragmentManager.registerFragmentLifecycleCallbacks(listInsets, false)
        supportFragmentManager.addOnBackStackChangedListener { syncTitle() }

        if (savedInstanceState == null) {
            val screen = intent.getStringExtra(EXTRA_SCREEN)
            if (screen == null) {
                finish()
                return
            }
            show(screen, intent.getCharSequenceExtra(EXTRA_TITLE), Bundle(), stacked = false)
        }
        syncTitle()
    }

    override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean {
        show(pref.fragment ?: return false, pref.title, pref.extras, stacked = true)
        return true
    }

    private fun show(name: String, title: CharSequence?, extras: Bundle, stacked: Boolean) {
        val fragment = supportFragmentManager.fragmentFactory.instantiate(classLoader, name)
        fragment.arguments = Bundle(extras).apply { putCharSequence(SettingsScreenFragment.ARG_TITLE, title) }
        val transaction = supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.settings, fragment)
        if (stacked) {
            transaction.addToBackStack(null).commit()
        } else {
            transaction.commitNow()
        }
    }

    private fun syncTitle() {
        toolbar.title = supportFragmentManager.findFragmentById(R.id.settings)?.arguments
            ?.getCharSequence(SettingsScreenFragment.ARG_TITLE) ?: intent.getCharSequenceExtra(EXTRA_TITLE)
    }
}
