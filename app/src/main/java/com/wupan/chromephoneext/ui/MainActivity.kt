package com.wupan.chromephoneext.ui

import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.wupan.chromephoneext.BuildConfig
import com.wupan.chromephoneext.R
import com.wupan.chromephoneext.service.ScopePlanner
import com.wupan.chromephoneext.service.ScopeRequestResult
import com.wupan.chromephoneext.service.ServiceState
import com.wupan.chromephoneext.service.XposedServiceBridge
import com.wupan.chromephoneext.xposed.ModuleConfig

class MainActivity : Activity() {

    private lateinit var statusBadgeView: TextView
    private lateinit var frameworkDetailView: TextView
    private lateinit var enableSwitch: Switch
    private lateinit var phoneNativeToolbarSwitch: Switch
    private lateinit var popupAutoScaleSwitch: Switch
    private lateinit var popupPresetLabelView: TextView
    private val popupPresetViews = linkedMapOf<Int, TextView>()
    private lateinit var scopeDetailView: TextView
    private lateinit var requestScopeButton: Button
    private lateinit var targetsDetailView: TextView
    private lateinit var hotReloadButton: Button
    private lateinit var refreshButton: Button

    private var updatingSwitch = false

    private val stateListener: (ServiceState) -> Unit = { state ->
        renderState(state)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        XposedServiceBridge.register()
        setContentView(buildContentView())
        XposedServiceBridge.addStateListener(stateListener)
    }

    override fun onResume() {
        super.onResume()
        renderState(XposedServiceBridge.state)
    }

    override fun onDestroy() {
        XposedServiceBridge.removeStateListener(stateListener)
        super.onDestroy()
    }

    private fun buildContentView(): View {
        val isDark = isNightMode()
        val pageBg = if (isDark) Color.parseColor("#111318") else Color.parseColor("#F4F6FA")
        val cardBg = if (isDark) Color.parseColor("#1C1F26") else Color.WHITE
        val primaryText = if (isDark) Color.parseColor("#EEF1F6") else Color.parseColor("#14181F")
        val secondaryText = if (isDark) Color.parseColor("#A5AEBC") else Color.parseColor("#576070")

        val scroll = ScrollView(this).apply {
            setBackgroundColor(pageBg)
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, dp(24), pad, dp(32))
        }

        root.addView(
            TextView(this).apply {
                text = getString(R.string.app_name)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
            },
        )
        root.addView(
            TextView(this).apply {
                text = getString(R.string.subtitle_version, BuildConfig.VERSION_NAME)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(secondaryText)
                setPadding(0, dp(4), 0, dp(16))
            },
        )

        // Status card
        val statusCard = createCard(cardBg)
        statusBadgeView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(primaryText)
        }
        frameworkDetailView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(secondaryText)
            setPadding(0, dp(6), 0, 0)
        }
        statusCard.addView(statusBadgeView)
        statusCard.addView(frameworkDetailView)
        root.addView(statusCard)

        // Toggle card
        val toggleCard = createCard(cardBg)
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val toggleLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        toggleLabels.addView(
            TextView(this).apply {
                text = getString(R.string.toggle_title)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
            },
        )
        toggleLabels.addView(
            TextView(this).apply {
                text = getString(R.string.toggle_summary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(secondaryText)
                setPadding(0, dp(4), dp(8), 0)
            },
        )
        enableSwitch = Switch(this).apply {
            isChecked = ModuleConfig.DEFAULT_ENABLED
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                val saved = XposedServiceBridge.setModuleEnabled(isChecked)
                phoneNativeToolbarSwitch.isEnabled = isChecked
                popupAutoScaleSwitch.isEnabled = isChecked
                updatePopupPresetViews(
                    selectedPercent = XposedServiceBridge.getPopupMaxScalePercent(),
                    interactive = isChecked && popupAutoScaleSwitch.isChecked,
                )
                val msg = if (saved) {
                    getString(R.string.pref_saved_toast)
                } else {
                    getString(R.string.service_unavailable_toast)
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        toggleRow.addView(toggleLabels)
        toggleRow.addView(enableSwitch)
        toggleCard.addView(toggleRow)

        val divider = View(this).apply {
            setBackgroundColor(if (isDark) Color.parseColor("#2A2F3A") else Color.parseColor("#E5E7EB"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1),
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
        }
        toggleCard.addView(divider)

        val phoneToolbarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val phoneToolbarLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        phoneToolbarLabels.addView(
            TextView(this).apply {
                text = getString(R.string.phone_toolbar_toggle_title)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
            },
        )
        phoneToolbarLabels.addView(
            TextView(this).apply {
                text = getString(R.string.phone_toolbar_toggle_summary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(secondaryText)
                setPadding(0, dp(4), dp(8), 0)
            },
        )
        phoneNativeToolbarSwitch = Switch(this).apply {
            isChecked = ModuleConfig.DEFAULT_PHONE_NATIVE_TOOLBAR
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                val saved = XposedServiceBridge.setPhoneNativeToolbarEnabled(isChecked)
                val msg = if (saved) {
                    getString(R.string.pref_saved_toast)
                } else {
                    getString(R.string.service_unavailable_toast)
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        phoneToolbarRow.addView(phoneToolbarLabels)
        phoneToolbarRow.addView(phoneNativeToolbarSwitch)
        toggleCard.addView(phoneToolbarRow)

        val divider2 = View(this).apply {
            setBackgroundColor(if (isDark) Color.parseColor("#2A2F3A") else Color.parseColor("#E5E7EB"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1),
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
        }
        toggleCard.addView(divider2)

        val popupScaleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val popupScaleLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        popupScaleLabels.addView(
            TextView(this).apply {
                text = getString(R.string.popup_scale_toggle_title)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
            },
        )
        popupScaleLabels.addView(
            TextView(this).apply {
                text = getString(R.string.popup_scale_toggle_summary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(secondaryText)
                setPadding(0, dp(4), dp(8), 0)
            },
        )
        popupAutoScaleSwitch = Switch(this).apply {
            isChecked = ModuleConfig.DEFAULT_POPUP_AUTO_SCALE
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                val saved = XposedServiceBridge.setPopupAutoScaleEnabled(isChecked)
                updatePopupPresetViews(
                    selectedPercent = XposedServiceBridge.getPopupMaxScalePercent(),
                    interactive = enableSwitch.isChecked && isChecked,
                )
                val msg = if (saved) {
                    getString(R.string.pref_saved_live_toast)
                } else {
                    getString(R.string.service_unavailable_toast)
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        popupScaleRow.addView(popupScaleLabels)
        popupScaleRow.addView(popupAutoScaleSwitch)
        toggleCard.addView(popupScaleRow)

        popupPresetLabelView = TextView(this).apply {
            text = getString(R.string.popup_scale_preset_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(secondaryText)
            setPadding(0, dp(10), 0, dp(6))
        }
        toggleCard.addView(popupPresetLabelView)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        popupPresetViews.clear()
        ModuleConfig.POPUP_SCALE_PRESETS.forEachIndexed { index, percent ->
            val pill = TextView(this).apply {
                text = when (percent) {
                    ModuleConfig.POPUP_SCALE_FIT_WIDTH -> getString(R.string.popup_scale_preset_fit_width)
                    ModuleConfig.MAX_POPUP_SCALE_PERCENT -> getString(R.string.popup_scale_preset_shrink_only)
                    else -> "$percent%"
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                ).apply {
                    if (index > 0) leftMargin = dp(6)
                }
                setOnClickListener {
                    if (!isEnabled) return@setOnClickListener
                    val saved = XposedServiceBridge.setPopupMaxScalePercent(percent)
                    updatePopupPresetViews(
                        selectedPercent = percent,
                        interactive = enableSwitch.isChecked && popupAutoScaleSwitch.isChecked,
                    )
                    val msg = if (saved) {
                        getString(R.string.pref_saved_live_toast)
                    } else {
                        getString(R.string.service_unavailable_toast)
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
            popupPresetViews[percent] = pill
            presetRow.addView(pill)
        }
        toggleCard.addView(presetRow)
        updatePopupPresetViews(
            selectedPercent = ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT,
            interactive = false,
        )
        root.addView(toggleCard)

        // Scope card
        val scopeCard = createCard(cardBg)
        scopeCard.addView(
            TextView(this).apply {
                text = getString(R.string.scope_title)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
            },
        )
        scopeDetailView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(secondaryText)
            setPadding(0, dp(6), 0, dp(10))
        }
        requestScopeButton = Button(this).apply {
            text = getString(R.string.action_request_scope)
            isAllCaps = false
            setOnClickListener { handleRequestScope() }
        }
        scopeCard.addView(scopeDetailView)
        scopeCard.addView(requestScopeButton)
        root.addView(scopeCard)

        // Running targets & hot reload card
        val targetsCard = createCard(cardBg)
        targetsCard.addView(
            TextView(this).apply {
                text = getString(R.string.hot_reload_title)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
            },
        )
        targetsDetailView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(secondaryText)
            setPadding(0, dp(6), 0, dp(10))
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        hotReloadButton = Button(this).apply {
            text = getString(R.string.action_hot_reload)
            isAllCaps = false
            setOnClickListener { handleHotReloadAll() }
        }
        refreshButton = Button(this).apply {
            text = getString(R.string.action_refresh)
            isAllCaps = false
            setOnClickListener { renderState(XposedServiceBridge.state) }
        }
        actionRow.addView(hotReloadButton)
        actionRow.addView(refreshButton)
        targetsCard.addView(targetsDetailView)
        targetsCard.addView(actionRow)
        root.addView(targetsCard)

        // Explanation card
        val infoCard = createCard(cardBg)
        infoCard.addView(
            TextView(this).apply {
                text = getString(R.string.how_it_works_title)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
            },
        )
        infoCard.addView(
            TextView(this).apply {
                text = getString(R.string.how_it_works_body)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(secondaryText)
                setPadding(0, dp(6), 0, 0)
            },
        )
        root.addView(infoCard)

        scroll.addView(root)
        return scroll
    }

    private fun renderState(state: ServiceState) {
        when (state) {
            ServiceState.Waiting -> {
                statusBadgeView.text = getString(R.string.status_waiting)
                statusBadgeView.setTextColor(Color.parseColor("#D97706"))
                frameworkDetailView.text = getString(R.string.status_waiting_detail)
                enableSwitch.isEnabled = false
                phoneNativeToolbarSwitch.isEnabled = false
                popupAutoScaleSwitch.isEnabled = false
                updatePopupPresetViews(ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT, interactive = false)
                requestScopeButton.isEnabled = false
                hotReloadButton.isEnabled = false
                scopeDetailView.text = getString(R.string.scope_unavailable)
                targetsDetailView.text = getString(R.string.targets_none)
            }

            ServiceState.Retracted -> {
                statusBadgeView.text = getString(R.string.status_retracted)
                statusBadgeView.setTextColor(Color.parseColor("#DC2626"))
                frameworkDetailView.text = getString(R.string.status_waiting_detail)
                enableSwitch.isEnabled = false
                phoneNativeToolbarSwitch.isEnabled = false
                popupAutoScaleSwitch.isEnabled = false
                updatePopupPresetViews(ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT, interactive = false)
                requestScopeButton.isEnabled = false
                hotReloadButton.isEnabled = false
                scopeDetailView.text = getString(R.string.scope_unavailable)
                targetsDetailView.text = getString(R.string.targets_none)
            }

            is ServiceState.Bound -> {
                val fw = state.framework
                statusBadgeView.text = getString(R.string.status_active)
                statusBadgeView.setTextColor(Color.parseColor("#16A34A"))
                frameworkDetailView.text = getString(
                    R.string.framework_detail,
                    fw.name,
                    fw.version,
                    fw.versionCode,
                    fw.apiVersion,
                )

                val moduleEnabled = XposedServiceBridge.isModuleEnabled()
                val popupAutoScale = XposedServiceBridge.isPopupAutoScaleEnabled()
                val popupMaxScale = XposedServiceBridge.getPopupMaxScalePercent()
                enableSwitch.isEnabled = true
                phoneNativeToolbarSwitch.isEnabled = moduleEnabled
                popupAutoScaleSwitch.isEnabled = moduleEnabled
                updatingSwitch = true
                enableSwitch.isChecked = moduleEnabled
                phoneNativeToolbarSwitch.isChecked = XposedServiceBridge.isPhoneNativeToolbarEnabled()
                popupAutoScaleSwitch.isChecked = popupAutoScale
                updatingSwitch = false
                updatePopupPresetViews(
                    selectedPercent = popupMaxScale,
                    interactive = moduleEnabled && popupAutoScale,
                )

                val granted = XposedServiceBridge.getScope()
                val installedChrome = installedChromePackages()
                val missing = ScopePlanner.missingTargets(granted, installedChrome)
                scopeDetailView.text = if (granted.isEmpty()) {
                    getString(R.string.scope_empty)
                } else {
                    getString(R.string.scope_list_format, granted.joinToString("\n"))
                }
                requestScopeButton.isEnabled = missing.isNotEmpty()
                requestScopeButton.text = if (missing.isEmpty()) {
                    getString(R.string.action_scope_ready)
                } else {
                    getString(R.string.action_request_scope)
                }

                val targets = XposedServiceBridge.getRunningTargets()
                hotReloadButton.isEnabled = targets.isNotEmpty()
                targetsDetailView.text = if (targets.isEmpty()) {
                    getString(R.string.targets_none)
                } else {
                    targets.joinToString("\n") { target ->
                        "${target.processName} (pid=${target.pid}, state=${target.state}, v=${target.loadedVersionCode})"
                    }
                }
            }
        }
    }

    private fun handleRequestScope() {
        val candidates = installedChromePackages().ifEmpty { ModuleConfig.DEFAULT_SCOPE_PACKAGES }
        XposedServiceBridge.requestMissingScope(candidates) { result ->
            val message = when (result) {
                is ScopeRequestResult.AlreadyGranted -> getString(R.string.scope_already_granted)
                is ScopeRequestResult.Approved -> getString(
                    R.string.scope_approved,
                    result.approved.joinToString(", "),
                )
                is ScopeRequestResult.Rejected -> getString(R.string.scope_rejected, result.message)
                ScopeRequestResult.NotReady -> getString(R.string.service_unavailable_toast)
                is ScopeRequestResult.Failed -> getString(
                    R.string.scope_rejected,
                    result.cause.message ?: result.cause.javaClass.simpleName,
                )
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            renderState(XposedServiceBridge.state)
        }
    }

    private fun handleHotReloadAll() {
        val targets = XposedServiceBridge.getRunningTargets()
        if (targets.isEmpty()) {
            Toast.makeText(this, getString(R.string.targets_none), Toast.LENGTH_SHORT).show()
            return
        }
        targets.forEach { target ->
            XposedServiceBridge.hotReloadTarget(target) { reloaded, result ->
                val text = "${reloaded.processName}: ${result.status()} ${result.message().orEmpty()}".trim()
                Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
                renderState(XposedServiceBridge.state)
            }
        }
    }

    private fun installedChromePackages(): List<String> {
        return ModuleConfig.DEFAULT_SCOPE_PACKAGES.filter { pkg ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageInfo(pkg, 0)
                }
                true
            }.getOrDefault(false)
        }
    }

    private fun createCard(backgroundColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(backgroundColor)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12)
            }
        }
    }

    private fun updatePopupPresetViews(selectedPercent: Int, interactive: Boolean) {
        val isDark = isNightMode()
        val selectedBg = Color.parseColor("#2563EB")
        val unselectedBg = if (isDark) Color.parseColor("#262B36") else Color.parseColor("#EEF1F6")
        val selectedText = Color.WHITE
        val unselectedText = if (isDark) Color.parseColor("#D4DAE6") else Color.parseColor("#374151")
        popupPresetLabelView.alpha = if (interactive) 1f else 0.45f

        popupPresetViews.forEach { (percent, view) ->
            val selected = percent == selectedPercent
            view.isEnabled = interactive
            view.alpha = if (interactive) 1f else 0.45f
            view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            view.setTextColor(if (selected) selectedText else unselectedText)
            view.background = GradientDrawable().apply {
                setColor(if (selected) selectedBg else unselectedBg)
                cornerRadius = dp(8).toFloat()
            }
        }
    }

    private fun isNightMode(): Boolean {
        val uiMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return uiMode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }
}
