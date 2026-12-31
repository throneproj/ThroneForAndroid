package io.nekohasekai.sagernet.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.util.Linkify
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.RecyclerView
import com.danielstone.materialaboutlibrary.MaterialAboutFragment
import com.danielstone.materialaboutlibrary.items.MaterialAboutActionItem
import com.danielstone.materialaboutlibrary.model.MaterialAboutCard
import com.danielstone.materialaboutlibrary.model.MaterialAboutList
import com.google.android.material.card.MaterialCardView
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.databinding.LayoutAboutBinding
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.update.UpdateActivity
import io.nekohasekai.sagernet.update.UpdateChecker
import io.nekohasekai.sagernet.widget.applyListInsets

class AboutFragment : ToolbarFragment(R.layout.layout_about) {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutAboutBinding.bind(view)

        binding.aboutScroll.applyListInsets()
        toolbar?.setTitle(R.string.menu_about)

        binding.license.maxLines = LICENSE_COLLAPSED_MAX_LINES
        var isLicenseExpanded = false
        binding.licenseToggle.setOnClickListener {
            val scrollY = binding.aboutScroll.scrollY
            isLicenseExpanded = !isLicenseExpanded
            binding.license.maxLines = if (isLicenseExpanded) {
                Int.MAX_VALUE
            } else {
                LICENSE_COLLAPSED_MAX_LINES
            }
            binding.licenseIndicator.setImageResource(
                if (isLicenseExpanded) R.drawable.ic_baseline_expand_less_24 else R.drawable.ic_baseline_expand_more_24
            )
            binding.aboutScroll.doOnPreDraw {
                binding.aboutScroll.scrollTo(0, scrollY)
            }
        }

        childFragmentManager.beginTransaction()
            .replace(R.id.about_fragment_holder, AboutContent())
            .commitAllowingStateLoss()

        runOnDefaultDispatcher {
            val license = view.context.assets.open("LICENSE").bufferedReader().readText()
            onMainDispatcher {
                binding.license.text = license
                Linkify.addLinks(binding.license, Linkify.EMAIL_ADDRESSES or Linkify.WEB_URLS)
            }
        }
    }

    companion object {
        private const val LICENSE_COLLAPSED_MAX_LINES = 8
        private const val TELEGRAM = "https://t.me/ThroneProj"
    }

    class AboutContent : MaterialAboutFragment() {

        override fun onGetLayoutInflater(savedInstanceState: Bundle?): LayoutInflater =
            super.onGetLayoutInflater(savedInstanceState).cloneInContext(
                ContextThemeWrapper(requireContext(), R.style.ThemeOverlay_SagerNet_About)
            )

        /** The library asks in the background, maybe once the page is gone. */
        override fun getMaterialAboutList(activityContext: Context?): MaterialAboutList {
            return MaterialAboutList.Builder()
                .addCard(
                    MaterialAboutCard.Builder()
                        .outline(true)
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_update_24)
                                .text(R.string.app_version)
                                .subText(SagerNet.appVersionNameForDisplay)
                                .setOnClickAction {
                                    requireContext().launchCustomTab(UpdateChecker.RELEASES_PAGE)
                                }
                                .build())
                        .apply {
                            if (BuildConfig.IN_APP_UPDATER) {
                                addItem(
                                    MaterialAboutActionItem.Builder()
                                        .icon(R.drawable.ic_baseline_download_24)
                                        .text(R.string.update_check)
                                        .subText(
                                            if (DataStore.allowBetaUpdate) R.string.update_channel_beta
                                            else R.string.update_channel_stable
                                        )
                                        .setOnClickAction {
                                            UpdateActivity.start(requireContext())
                                        }
                                        .build())
                            }
                        }
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_layers_24)
                                .text((activityContext ?: app).getString(R.string.version_x, "ThroneCore"))
                                .subText(shortRef(BuildConfig.THRONE_CORE_REF))
                                .setOnClickAction(::copyCoreRef)
                                .setOnLongClickAction(::copyCoreRef)
                                .build())
                        .build())
                .addCard(
                    MaterialAboutCard.Builder()
                        .outline(true)
                        .title(R.string.project)
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_code_24)
                                .text(R.string.github)
                                .setOnClickAction {
                                    requireContext().launchCustomTab(
                                        "https://github.com/throneproj/ThroneForAndroid"

                                    )
                                }
                                .build())
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.baseline_send_24)
                                .text("Telegram")
                                .setOnClickAction(::openTelegram)
                                .build())
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.baseline_public_24)
                                .text(R.string.project_website)
                                .setOnClickAction {
                                    requireContext().launchCustomTab(
                                        "https://throneproj.github.io"
                                    )
                                }
                                .build())
                        .addItem(
                            MaterialAboutActionItem.Builder()
                                .icon(R.drawable.ic_baseline_favorite_24)
                                .text(R.string.support_throne)
                                .setOnClickAction {
                                    // dialog_about.cpp:72-75
                                    requireContext().launchCustomTab(
                                        "https://github.com/throneproj/Throne/blob/dev/.github/donate/Donate.md"
                                    )
                                }
                                .build())
                        .build())
                .build()

        }

        // The Telegram app takes t.me links when installed.
        private fun openTelegram() {
            val context = requireContext()
            try {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM)).addCategory(Intent.CATEGORY_BROWSABLE)
                )
            } catch (_: ActivityNotFoundException) {
                context.launchCustomTab(TELEGRAM)
            }
        }

        /** A commit hash is shortened to 8 characters, a branch or tag name stays as it is. */
        private fun shortRef(ref: String): String =
            if (ref.length == 40 && ref.all { it in '0'..'9' || it in 'a'..'f' }) ref.take(8) else ref

        private fun copyCoreRef() {
            val copied = SagerNet.trySetPrimaryClip(BuildConfig.THRONE_CORE_REF)
            // Android 13+ confirms a clipboard copy itself
            if (copied && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            snackbar(if (copied) R.string.grp_copied else R.string.action_export_err).show()
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            view.layoutParams = (view.layoutParams ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )).apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            view.findViewById<RecyclerView>(R.id.mal_recyclerview)?.apply {
                isNestedScrollingEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                layoutParams = (layoutParams ?: ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )).apply {
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                }

                val cardCornerRadius = resources.getDimension(
                    R.dimen.card_corner_radius
                )
                fun applyApplicationCardStyle(child: View) {
                    (child as? MaterialCardView)?.apply {
                        strokeWidth = 0
                        setCardBackgroundColor(context.getColorAttr(R.attr.cardToneColor))
                        radius = cardCornerRadius
                        cardElevation = 0f
                    }
                }

                addOnChildAttachStateChangeListener(
                    object : RecyclerView.OnChildAttachStateChangeListener {
                        override fun onChildViewAttachedToWindow(child: View) {
                            applyApplicationCardStyle(child)
                        }

                        override fun onChildViewDetachedFromWindow(child: View) = Unit
                    }
                )
                for (index in 0 until childCount) {
                    applyApplicationCardStyle(getChildAt(index))
                }
            }
        }
    }

}
