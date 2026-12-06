package io.nekohasekai.sagernet.ui.test

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.test.ServiceCatalog
import io.nekohasekai.sagernet.bg.test.TestSpec
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.ktx.dp2px
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.ktx.tryToShow

/** The compound test's steps (TestRunner::CompoundPlan); [removeUnavailable] is only set with [url]. */
data class CompoundPlan(
    val url: Boolean,
    val removeUnavailable: Boolean,
    val services: Boolean,
    val speed: Boolean,
    val serviceIds: List<String>,
) {
    fun applyTo(spec: TestSpec): TestSpec = spec.copy(
        kind = TestSpec.KIND_COMPOUND,
        compoundUrl = url,
        compoundRemoveUnavailable = removeUnavailable,
        compoundServices = services,
        compoundSpeed = speed,
        compoundServiceIds = serviceIds,
    )
}

/**
 * DialogCompoundTest: the compound test's steps and the services its service check must reach, as last started;
 * Start saves them and hands the plan on.
 */
internal object CompoundTestDialog {

    private const val DISABLED_ALPHA = 0.38f

    fun show(context: Context, onStart: (CompoundPlan) -> Unit) {
        val store = DataStore.configurationStore
        var catalog = ServiceCatalog.saved()
        var chosen = SettingsRegistry.COMPOUND_TEST_SERVICE_IDS.read(store)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(24), dp2px(8), dp2px(24), 0)
        }

        fun add(view: View, start: Int) {
            layout.addView(view)
            (view.layoutParams as LinearLayout.LayoutParams).marginStart = start
        }

        fun box(@StringRes label: Int, checked: Boolean, start: Int) = MaterialCheckBox(context).apply {
            setText(label)
            isChecked = checked
        }.also { add(it, start) }

        fun caption(@StringRes label: Int, start: Int) = add(TextView(context).apply {
            TextViewCompat.setTextAppearance(this, CAPTION)
            setTextColor(TestFormat.themeColor(context, android.R.attr.textColorSecondary, Color.GRAY))
            setText(label)
        }, start)

        add(TextView(context).apply {
            TextViewCompat.setTextAppearance(this, BODY)
            setText(R.string.compound_test_intro)
            setPadding(0, 0, 0, dp2px(8))
        }, 0)
        val url = box(R.string.test_panel_kind_url, SettingsRegistry.COMPOUND_TEST_URL.read(store), 0)
        // The nested rows line up with the text of the boxes above them.
        val indent = url.compoundPaddingLeft.takeIf { it > 0 } ?: dp2px(32)
        val removeUnavailable = box(
            R.string.compound_test_remove_unavailable,
            SettingsRegistry.COMPOUND_TEST_REMOVE_UNAVAILABLE.read(store),
            indent,
        )
        caption(R.string.compound_test_remove_unavailable_tip, indent * 2)
        val services = box(R.string.service_check, SettingsRegistry.COMPOUND_TEST_SERVICES.read(store), 0)
        caption(R.string.compound_test_services_tip, indent)
        val picker = TextView(context).apply {
            TextViewCompat.setTextAppearance(this, BODY)
            setTextColor(TestFormat.themeColor(context, R.attr.colorAccent, Color.BLUE))
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp2px(48)
            val ripple = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
                setBackgroundResource(ripple.resourceId)
            }
        }
        add(picker, indent)
        val speed = box(R.string.test_panel_kind_speed, SettingsRegistry.COMPOUND_TEST_SPEED.read(store), 0)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.compound_test)
            .setView(NestedScrollView(context).apply { addView(layout) })
            .setPositiveButton(R.string.profiles_test_start) { _, _ ->
                SettingsRegistry.COMPOUND_TEST_URL.write(store, url.isChecked)
                SettingsRegistry.COMPOUND_TEST_REMOVE_UNAVAILABLE.write(store, removeUnavailable.isChecked)
                SettingsRegistry.COMPOUND_TEST_SERVICES.write(store, services.isChecked)
                SettingsRegistry.COMPOUND_TEST_SPEED.write(store, speed.isChecked)
                SettingsRegistry.COMPOUND_TEST_SERVICE_IDS.write(store, chosen)
                onStart(
                    CompoundPlan(
                        url = url.isChecked,
                        removeUnavailable = url.isChecked && removeUnavailable.isChecked,
                        services = services.isChecked,
                        speed = speed.isChecked,
                        serviceIds = chosen,
                    )
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        fun update() {
            removeUnavailable.isEnabled = url.isChecked
            picker.isEnabled = services.isChecked
            picker.alpha = if (services.isChecked) 1f else DISABLED_ALPHA
            val names = chosenNames(catalog, chosen)
            picker.text = if (names.isEmpty()) {
                context.getString(R.string.compound_test_choose_services)
            } else {
                names.joinToString(", ")
            }
            val anyStep = url.isChecked || services.isChecked || speed.isChecked
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
                anyStep && (!services.isChecked || names.isNotEmpty())
        }

        for (step in listOf(url, services, speed)) step.setOnCheckedChangeListener { _, _ -> update() }
        picker.setOnClickListener {
            ServiceCheckSelector.withCatalog(context) { known ->
                catalog = known
                pick(context, known, chosen) {
                    chosen = it
                    update()
                }
            }
        }
        dialog.setOnShowListener { update() }
        update()
        dialog.tryToShow()
        if (catalog == null) {
            runOnMainDispatcher {
                ServiceCheckSelector.described()?.let {
                    catalog = it
                    update()
                }
            }
        }
    }

    /** The chosen services the definitions list, by name in their order; the ids while the services are unknown. */
    private fun chosenNames(catalog: ServiceCatalog?, chosen: List<String>): List<String> {
        if (catalog == null) return chosen
        return catalog.checks.filter { it.id in chosen }.distinctBy { it.id }.map { it.name }
    }

    /** The sectioned service list ticked with [chosen]; ids the definitions no longer list stay chosen. */
    private fun pick(
        context: Context,
        catalog: ServiceCatalog,
        chosen: List<String>,
        onPicked: (List<String>) -> Unit,
    ) {
        val (view, boxes) = ServiceCheckSelector.checkList(context, catalog) { it in chosen }
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.service_check_services)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val ticked = catalog.checks.map { it.id }.distinct().filter { boxes[it]?.isChecked == true }
                onPicked(ticked + chosen.filter { it !in boxes })
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .tryToShow()
    }

    private val BODY = com.google.android.material.R.style.TextAppearance_MaterialComponents_Body2
    private val CAPTION = com.google.android.material.R.style.TextAppearance_MaterialComponents_Caption
}
