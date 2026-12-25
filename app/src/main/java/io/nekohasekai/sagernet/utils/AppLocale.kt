package io.nekohasekai.sagernet.utils

import android.content.res.Configuration
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.LocaleManagerCompat
import androidx.core.os.ConfigurationCompat
import androidx.core.os.LocaleListCompat
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.app

/** The in-app language; an empty tag follows the system. */
object AppLocale {

    /** AppCompat recreates the activities, and reads the phone's languages from the resources [localizeApp] sets. */
    fun apply(tag: String) {
        localizeApp(tag)
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }

    // Japanese, Korean and Traditional Chinese were dropped; a stored choice of one follows the system again.
    private val RETIRED = setOf("ja", "ko", "zh-TW")

    fun applyStored() {
        if (DataStore.appLanguage in RETIRED) DataStore.appLanguage = ""
        apply(DataStore.appLanguage)
    }

    /**
     * Below Android 13 AppCompat localizes activities only. The application and the services share these resources, so
     * the notifications follow too; a configuration change and the first WebView of a process set them back. [tag] is
     * the stored one by default.
     */
    @Suppress("DEPRECATION")
    fun localizeApp(tag: String? = null) {
        if (Build.VERSION.SDK_INT >= 33) return
        val resources = app.resources
        val config = Configuration(resources.configuration)
        val tags = listOf(tag ?: DataStore.appLanguage) + LocaleManagerCompat.getSystemLocales(app).toLanguageTags().split(",")
        ConfigurationCompat.setLocales(
            config, LocaleListCompat.forLanguageTags(tags.filter { it.isNotEmpty() }.distinct().joinToString(",")),
        )
        resources.updateConfiguration(config, resources.displayMetrics)
    }

}
