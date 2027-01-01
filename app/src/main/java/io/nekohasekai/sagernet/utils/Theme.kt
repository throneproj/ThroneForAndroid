package io.nekohasekai.sagernet.utils

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.annotation.ColorRes
import androidx.annotation.StyleRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.view.ContextThemeWrapper
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.SagerNet

object Theme {

    const val WHITE = 23
    const val THRONE = 24

    const val BARS_SOLID = 0
    const val BARS_COLOURED = 1
    const val BARS_GLASS = 2

    /** A theme colour: its style, the readable version text and controls use and the colour itself. */
    class Accent(val id: Int, @StyleRes val style: Int, @ColorRes val readable: Int, @ColorRes val vivid: Int)

    /** In the picker's order. The ids are the stored setting. */
    val accents = listOf(
        Accent(THRONE, R.style.ThemeOverlay_SagerNet_Accent_Throne, R.color.accent_throne, R.color.vivid_throne),
        Accent(1, R.style.ThemeOverlay_SagerNet_Accent_Red, R.color.accent_red, R.color.vivid_red),
        Accent(2, R.style.ThemeOverlay_SagerNet_Accent_PinkSsr, R.color.accent_pink_ssr, R.color.vivid_pink_ssr),
        Accent(3, R.style.ThemeOverlay_SagerNet_Accent_Pink, R.color.accent_pink, R.color.vivid_pink),
        Accent(4, R.style.ThemeOverlay_SagerNet_Accent_Purple, R.color.accent_purple, R.color.vivid_purple),
        Accent(5, R.style.ThemeOverlay_SagerNet_Accent_DeepPurple, R.color.accent_deep_purple, R.color.vivid_deep_purple),
        Accent(6, R.style.ThemeOverlay_SagerNet_Accent_Indigo, R.color.accent_indigo, R.color.vivid_indigo),
        Accent(7, R.style.ThemeOverlay_SagerNet_Accent_Blue, R.color.accent_blue, R.color.vivid_blue),
        Accent(8, R.style.ThemeOverlay_SagerNet_Accent_LightBlue, R.color.accent_light_blue, R.color.vivid_light_blue),
        Accent(9, R.style.ThemeOverlay_SagerNet_Accent_Cyan, R.color.accent_cyan, R.color.vivid_cyan),
        Accent(10, R.style.ThemeOverlay_SagerNet_Accent_Teal, R.color.accent_teal, R.color.vivid_teal),
        Accent(22, R.style.ThemeOverlay_SagerNet_Accent_Mint, R.color.accent_mint, R.color.vivid_mint),
        Accent(11, R.style.ThemeOverlay_SagerNet_Accent_Green, R.color.accent_green, R.color.vivid_green),
        Accent(12, R.style.ThemeOverlay_SagerNet_Accent_LightGreen, R.color.accent_light_green, R.color.vivid_light_green),
        Accent(13, R.style.ThemeOverlay_SagerNet_Accent_Lime, R.color.accent_lime, R.color.vivid_lime),
        Accent(14, R.style.ThemeOverlay_SagerNet_Accent_Yellow, R.color.accent_yellow, R.color.vivid_yellow),
        Accent(15, R.style.ThemeOverlay_SagerNet_Accent_Amber, R.color.accent_amber, R.color.vivid_amber),
        Accent(16, R.style.ThemeOverlay_SagerNet_Accent_Orange, R.color.accent_orange, R.color.vivid_orange),
        Accent(17, R.style.ThemeOverlay_SagerNet_Accent_DeepOrange, R.color.accent_deep_orange, R.color.vivid_deep_orange),
        Accent(18, R.style.ThemeOverlay_SagerNet_Accent_Brown, R.color.accent_brown, R.color.vivid_brown),
        Accent(20, R.style.ThemeOverlay_SagerNet_Accent_BlueGrey, R.color.accent_blue_grey, R.color.vivid_blue_grey),
        Accent(19, R.style.ThemeOverlay_SagerNet_Accent_Grey, R.color.accent_grey, R.color.vivid_grey),
        Accent(21, R.style.ThemeOverlay_SagerNet_Accent_Black, R.color.accent_black, R.color.vivid_black),
        Accent(WHITE, R.style.ThemeOverlay_SagerNet_Accent_White, R.color.accent_white, R.color.vivid_white),
    )

    /** By the stored setting; 0 is the base theme's. */
    private val cornerStyles = mapOf(
        1 to R.style.ThemeOverlay_SagerNet_Corners_Medium,
        2 to R.style.ThemeOverlay_SagerNet_Corners_Small,
        3 to R.style.ThemeOverlay_SagerNet_Corners_None,
    )

    /** Throne's own colour until another is chosen. */
    fun accent(id: Int = DataStore.appTheme): Accent = accents.find { it.id == id } ?: accents.first()

    fun apply(context: Context) {
        context.setTheme(R.style.Theme_SagerNet)
        applyOverlays(context)
    }

    fun applyDialog(context: Context) {
        context.setTheme(R.style.Theme_SagerNet_Dialog)
        applyOverlays(context)
    }

    /** [context] in the app's theme, for dialogs of an activity that has none. */
    fun wrap(context: Context): Context =
        ContextThemeWrapper(context, R.style.Theme_SagerNet).also(::applyOverlays)

    private fun applyOverlays(context: Context) {
        val style = if (usingMonetTheme()) R.style.ThemeOverlay_SagerNet_Accent_Monet else accent().style
        context.theme.applyStyle(style, true)
        if (DataStore.amoledTheme && usingNightMode()) {
            context.theme.applyStyle(R.style.ThemeOverlay_SagerNet_Amoled, true)
        }
        if (DataStore.barStyle == BARS_COLOURED) {
            context.theme.applyStyle(R.style.ThemeOverlay_SagerNet_Bars_Coloured, true)
        }
        cornerStyles[DataStore.cornerStyle]?.let { context.theme.applyStyle(it, true) }
    }

    /** Over the blurred content; the text on it stays readable whatever passes below. */
    const val GLASS_TINT = 143

    /** The main screen's bars are glass: the blur needs Android 12, before it they are solid. */
    val glass: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && DataStore.barStyle == BARS_GLASS

    // Whether system dynamic colour (Monet) is in effect
    fun usingMonetTheme(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && DataStore.useSystemTheme
    }

    const val NIGHT_AUTO_BATTERY = 3

    fun usingNightMode(): Boolean = usingNightMode(DataStore.nightTheme)

    fun usingNightMode(mode: Int): Boolean {
        return when (mode) {
            0 -> systemNightMode()
            1 -> true
            2 -> false
            else -> SagerNet.power.isPowerSaveMode
        }
    }

    // Not the app's resources: an activity handling uiMode gets AppCompat's night mode written into resources it
    // shares with the application, so those can keep a mode the system does not have.
    private fun systemNightMode(): Boolean =
        (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /**
     * AppCompat gets the resolved mode instead of FOLLOW_SYSTEM / AUTO_BATTERY, so the resources it loads always match
     * the theme; activities recreate on the resulting uiMode change (ThemedActivity).
     */
    fun applyNightTheme(mode: Int = DataStore.nightTheme) {
        AppCompatDelegate.setDefaultNightMode(
            if (usingNightMode(mode)) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    /**
     * Android keeps resources by the mode they were asked for, but AppCompat switches an open activity's in place: the
     * next activity can get them in the other mode. AppCompat corrects that in its own onCreate, too late for the theme
     * and the window background.
     */
    fun correctNightMode(resources: Resources) {
        val config = Configuration(resources.configuration)
        val night = if (usingNightMode()) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        if (config.uiMode and Configuration.UI_MODE_NIGHT_MASK == night) return
        config.uiMode = config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or night
        @Suppress("DEPRECATION")
        resources.updateConfiguration(config, resources.displayMetrics)
    }

}
