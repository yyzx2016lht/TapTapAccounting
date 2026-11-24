package com.taostudio.tapaccounting

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.taostudio.tapaccounting.tap.TapModel
import com.taostudio.tapaccounting.ui.SensitivityActivity
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView

class GesturePermissionGuideActivity : AppCompatActivity() {
    private companion object {
        private const val REQUEST_POST_NOTIFICATIONS = 7301
    }

    private lateinit var summaryText: TextView
    private lateinit var triggerStatusBadge: TextView
    private lateinit var switchTapTrigger: SwitchMaterial
    private lateinit var switchFlipTrigger: SwitchMaterial
    private lateinit var overlayPreviewDescText: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var tryOverlayButton: MaterialButton
    private var isUpdatingTriggerSwitches = false

    private data class StatusStyle(
        val label: String,
        val textColor: Int,
        val bgColor: Int,
        val verified: Boolean
    )

    private data class GuideItem(
        val title: String,
        val desc: String,
        val status: StatusStyle,
        val actionText: String,
        val required: Boolean,
        val autoDetectable: Boolean,
        val onAction: () -> Unit
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildContentView())
    }

    override fun onResume() {
        super.onResume()
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, this)
        renderGuideItems()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_POST_NOTIFICATIONS) {
            renderGuideItems()
        }
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun buildContentView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.page_background))
        }

        val header = SecondaryPageHeaderView(this).apply {
            setTitle(getString(R.string.quick_accounting_ready))
            applyEdgeToEdge(window)
        }
        header.findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        root.addView(header)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        EdgeToEdgeInsets.applyBottomNavPadding(scroll)

        content.addView(warmPaperCard().apply {
            addView(LinearLayout(this@GesturePermissionGuideActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(TextView(this@GesturePermissionGuideActivity).apply {
                    text = getString(R.string.prepare_gesture_action)
                    setTextColor(color(R.color.text_primary))
                    textSize = 16f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                })
                summaryText = TextView(this@GesturePermissionGuideActivity).apply {
                    setTextColor(color(R.color.text_secondary))
                    textSize = 12f
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setPadding(0, dp(6), 0, 0)
                }
                addView(summaryText)
            })
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(12)
        })

        content.addView(buildTriggerSelectionCard(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(12)
        })

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(buildOverlayPreviewCard(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(12)
        })

        content.addView(listContainer)
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        return root
    }

    private fun buildTriggerSelectionCard(): View {
        return warmPaperCard().apply {
            val container = LinearLayout(this@GesturePermissionGuideActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(14), 0, dp(4))
            }

            container.addView(TextView(this@GesturePermissionGuideActivity).apply {
                text = getString(R.string.trigger_select_step)
                setTextColor(color(R.color.ai_accent))
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(16), 0, dp(16), dp(2))
            })

            val headerRow = LinearLayout(this@GesturePermissionGuideActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(16), dp(10))
            }
            headerRow.addView(TextView(this@GesturePermissionGuideActivity).apply {
                text = getString(R.string.trigger_select_title)
                setTextColor(color(R.color.text_primary))
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            triggerStatusBadge = TextView(this@GesturePermissionGuideActivity).apply {
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
            headerRow.addView(triggerStatusBadge)
            container.addView(headerRow)

            container.addView(softDivider(), dividerLayoutParams())

            switchTapTrigger = createThemedSwitch()
            switchTapTrigger.setOnCheckedChangeListener { _, isChecked ->
                if (isUpdatingTriggerSwitches) return@setOnCheckedChangeListener
                onTapTriggerToggled(isChecked)
            }
            container.addView(
                buildTriggerRow(
                    title = getString(R.string.tap_back),
                    desc = getString(R.string.trigger_tap_desc),
                    badgeText = getString(R.string.recommended_badge),
                    switchView = switchTapTrigger
                )
            )

            container.addView(softDivider(), dividerLayoutParams())

            switchFlipTrigger = createThemedSwitch()
            switchFlipTrigger.setOnCheckedChangeListener { _, isChecked ->
                if (isUpdatingTriggerSwitches) return@setOnCheckedChangeListener
                onFlipTriggerToggled(isChecked)
            }
            container.addView(
                buildTriggerRow(
                    title = getString(R.string.flip_phone),
                    desc = getString(R.string.trigger_flip_desc),
                    badgeText = null,
                    switchView = switchFlipTrigger
                )
            )

            container.addView(softDivider(), dividerLayoutParams())

            val footerRow = LinearLayout(this@GesturePermissionGuideActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                background = selectableItemBackground()
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setOnClickListener {
                    startActivity(Intent(this@GesturePermissionGuideActivity, SensitivityActivity::class.java))
                }
            }
            footerRow.addView(TextView(this@GesturePermissionGuideActivity).apply {
                text = getString(R.string.adjust_sensitivity_more)
                setTextColor(color(R.color.text_secondary))
                textSize = 13f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            footerRow.addView(ImageView(this@GesturePermissionGuideActivity).apply {
                setImageResource(R.drawable.ic_chevron_right)
                ImageViewCompat.setImageTintList(
                    this,
                    ContextCompat.getColorStateList(this@GesturePermissionGuideActivity, R.color.settings_chevron)
                )
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            container.addView(footerRow)

            addView(container)
        }
    }

    private fun buildTriggerRow(
        title: String,
        desc: String,
        badgeText: String?,
        switchView: SwitchMaterial
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = selectableItemBackground()
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { switchView.performClick() }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLine.addView(TextView(this).apply {
            text = title
            setTextColor(color(R.color.text_primary))
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        if (!badgeText.isNullOrEmpty()) {
            titleLine.addView(TextView(this).apply {
                text = badgeText
                setTextColor(color(R.color.ai_accent))
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = roundedBg(color(R.color.ai_accent_soft), dp(999).toFloat())
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
            })
        }
        textCol.addView(titleLine)
        textCol.addView(TextView(this).apply {
            text = desc
            setTextColor(color(R.color.text_secondary))
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(3), 0, 0)
        })

        row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(switchView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(12)
        })
        return row
    }

    private fun createThemedSwitch(): SwitchMaterial =
        SwitchMaterial(this).apply {
            thumbTintList = ContextCompat.getColorStateList(this@GesturePermissionGuideActivity, R.color.switch_thumb_tint)
            trackTintList = ContextCompat.getColorStateList(this@GesturePermissionGuideActivity, R.color.switch_track_tint)
        }

    private fun softDivider(): View = View(this).apply {
        setBackgroundColor(color(R.color.divider_soft))
    }

    private fun dividerLayoutParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
        }

    private fun selectableItemBackground(): android.graphics.drawable.Drawable? {
        val outValue = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
            ContextCompat.getDrawable(this, outValue.resourceId)
        } else {
            null
        }
    }

    private fun onTapTriggerToggled(isChecked: Boolean) {
        Prefs.setDoubleTapEnabled(this, isChecked)
        if (isChecked) {
            if (Prefs.getTapModel(this).isEmpty()) {
                val recommended = TapModel.recommend(this)
                Prefs.setTapModel(this, recommended.path)
            }
            if (Prefs.getTapActionDouble(this).isEmpty()) {
                Prefs.ensureTapActionsConfigured(this)
            }
        }
        OverlayService.startCompat(
            this,
            Intent(this, OverlayService::class.java).apply {
                action = if (isChecked) {
                    OverlayService.ACTION_START_DOUBLE_TAP
                } else {
                    OverlayService.ACTION_STOP_DOUBLE_TAP
                }
            }
        )
        renderGuideItems()
    }

    private fun onFlipTriggerToggled(isChecked: Boolean) {
        Prefs.setFlipEnabled(this, isChecked)
        OverlayService.startCompat(
            this,
            Intent(this, OverlayService::class.java).apply {
                action = if (isChecked) {
                    OverlayService.ACTION_START_FLIP
                } else {
                    OverlayService.ACTION_STOP_FLIP
                }
            }
        )
        renderGuideItems()
    }

    private fun renderGuideItems() {
        val tapEnabled = Prefs.isDoubleTapEnabled(this)
        val flipEnabled = Prefs.isFlipEnabled(this)
        val hasTrigger = tapEnabled || flipEnabled

        isUpdatingTriggerSwitches = true
        switchTapTrigger.isChecked = tapEnabled
        switchFlipTrigger.isChecked = flipEnabled
        isUpdatingTriggerSwitches = false

        val triggerStatus = if (hasTrigger) {
            ready(getString(R.string.enabled_label))
        } else {
            actionNeeded(getString(R.string.pending_label))
        }
        triggerStatusBadge.text = triggerStatus.label
        triggerStatusBadge.setTextColor(triggerStatus.textColor)
        triggerStatusBadge.background = roundedBg(triggerStatus.bgColor, dp(999).toFloat())

        val items = buildGuideItems()
        val verifiedRequired = items.count { it.required && it.autoDetectable && it.status.verified }
        val requiredCount = items.count { it.required && it.autoDetectable }
        val missing = (requiredCount - verifiedRequired).coerceAtLeast(0)
        summaryText.text = when {
            !hasTrigger -> getString(R.string.prepared_need_trigger)
            missing > 0 -> getString(R.string.prepared_count_missing_fmt, missing)
            tapEnabled -> getString(R.string.prepared_all_ready_try_tap)
            else -> getString(R.string.prepared_all_ready_try_flip)
        }
        val overlayReady = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        overlayPreviewDescText.text = when {
            tapEnabled && overlayReady -> getString(R.string.overlay_preview_desc_tap_ready)
            !hasTrigger -> getString(R.string.overlay_preview_desc_need_trigger)
            !overlayReady -> getString(R.string.overlay_preview_desc_need_overlay)
            else -> getString(R.string.overlay_preview_desc_flip_ready)
        }
        tryOverlayButton.text = getString(
            if (overlayReady) R.string.try_overlay else R.string.try_overlay_need_permission
        )

        listContainer.removeAllViews()
        items.forEachIndexed { index, item ->
            listContainer.addView(createGuideRow(item), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = if (index == items.lastIndex) 0 else dp(10)
            })
        }
    }

    private fun buildOverlayPreviewCard(): View {
        return warmPaperCard().apply {
            addView(LinearLayout(this@GesturePermissionGuideActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(TextView(this@GesturePermissionGuideActivity).apply {
                    text = getString(R.string.overlay_preview_title)
                    setTextColor(color(R.color.text_primary))
                    textSize = 16f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                })
                overlayPreviewDescText = TextView(this@GesturePermissionGuideActivity).apply {
                    text = getString(R.string.overlay_preview_desc)
                    setTextColor(color(R.color.text_secondary))
                    textSize = 12f
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(4), 0, dp(12))
                }
                addView(overlayPreviewDescText)
                addView(FrameLayout(this@GesturePermissionGuideActivity).apply {
                    background = roundedBgWithStroke(
                        color(R.color.surface_slot),
                        color(R.color.card_stroke),
                        dp(14).toFloat()
                    )
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    addView(LinearLayout(this@GesturePermissionGuideActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = roundedBgWithStroke(
                            color(R.color.surface_card),
                            color(R.color.card_stroke),
                            dp(12).toFloat()
                        )
                        setPadding(dp(16), dp(14), dp(16), dp(14))
                        val amountRow = LinearLayout(this@GesturePermissionGuideActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        amountRow.addView(TextView(this@GesturePermissionGuideActivity).apply {
                            text = "0.00"
                            fontFeatureSettings = "tnum"
                            setTextColor(color(R.color.text_primary))
                            textSize = 28f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        amountRow.addView(TextView(this@GesturePermissionGuideActivity).apply {
                            text = getString(R.string.type_expense)
                            setTextColor(color(R.color.brand_primary))
                            textSize = 12f
                            setPadding(dp(10), dp(4), dp(10), dp(4))
                            background = roundedBg(color(R.color.surface_slot), dp(999).toFloat())
                        })
                        addView(amountRow)
                        addView(TextView(this@GesturePermissionGuideActivity).apply {
                            text = getString(R.string.overlay_preview_sample_meta)
                            setTextColor(color(R.color.text_tertiary))
                            textSize = 13f
                            setPadding(0, dp(10), 0, 0)
                        })
                    })
                })
                tryOverlayButton = MaterialButton(this@GesturePermissionGuideActivity).apply {
                    textSize = 13.5f
                    cornerRadius = dp(999)
                    isAllCaps = false
                    insetTop = 0
                    insetBottom = 0
                    styleGuideButton(this, emphasize = true)
                    setOnClickListener { previewOverlay() }
                }
                addView(tryOverlayButton, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(46)
                ).apply { topMargin = dp(12) })
            })
        }
    }

    private fun previewOverlay() {
        val overlayReady = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        if (!overlayReady) {
            openOverlaySettings()
            return
        }
        OverlayService.startCompat(this, Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_SHOW_OVERLAY
        })
    }

    private fun styleGuideButton(button: MaterialButton, emphasize: Boolean) {
        if (emphasize) {
            button.backgroundTintList = android.content.res.ColorStateList.valueOf(color(R.color.brand_primary))
            button.strokeWidth = 0
            button.setTextColor(color(R.color.on_brand_primary))
        } else {
            button.backgroundTintList = android.content.res.ColorStateList.valueOf(color(R.color.surface_slot))
            button.strokeColor = android.content.res.ColorStateList.valueOf(color(R.color.card_stroke))
            button.strokeWidth = dp(1)
            button.setTextColor(color(R.color.text_primary))
        }
    }

    private fun buildGuideItems(): List<GuideItem> {
        val overlayReady = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        val batteryReady = isIgnoringBatteryOptimizations()
        val backgroundRestricted = isBackgroundRestricted()
        val notificationReady = isNotificationPermissionReady()
        val backgroundReady = batteryReady && !backgroundRestricted

        return listOf(
            GuideItem(
                title = getString(R.string.overlay_permission_title),
                desc = getString(R.string.overlay_permission_desc),
                status = if (overlayReady) ready(getString(R.string.ready_label)) else actionNeeded(getString(R.string.pending_label)),
                actionText = if (overlayReady) getString(R.string.view_settings_label) else getString(R.string.go_enable),
                required = true,
                autoDetectable = true,
                onAction = ::openOverlaySettings
            ),
            GuideItem(
                title = getString(R.string.background_run_title),
                desc = getString(R.string.background_run_desc),
                status = when {
                    backgroundReady -> ready(getString(R.string.ready_label))
                    backgroundRestricted -> actionNeeded(getString(R.string.restricted_label))
                    else -> actionNeeded(getString(R.string.pending_setup_label))
                },
                actionText = if (backgroundReady) getString(R.string.view_settings_label) else getString(R.string.go_settings),
                required = true,
                autoDetectable = true,
                onAction = ::openAppDetailsForBattery
            ),
            GuideItem(
                title = getString(R.string.autostart_lock_title),
                desc = getString(R.string.autostart_lock_desc),
                status = manual(getString(R.string.suggest_confirm_label)),
                actionText = getString(R.string.view_steps),
                required = true,
                autoDetectable = false,
                onAction = ::showStartupAndLockGuide
            ),
            GuideItem(
                title = getString(R.string.notification_permission_title),
                desc = getString(R.string.notification_permission_desc),
                status = if (notificationReady) ready(getString(R.string.enabled_label)) else optional(getString(R.string.optional_label)),
                actionText = if (notificationReady) getString(R.string.view_settings_label) else getString(R.string.go_enable),
                required = false,
                autoDetectable = true,
                onAction = ::requestNotificationPermissionOrOpenSettings
            )
        )
    }

    private fun createGuideRow(item: GuideItem): View {
        return warmPaperCard().apply {
            addView(LinearLayout(this@GesturePermissionGuideActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))

                val titleRow = LinearLayout(this@GesturePermissionGuideActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                titleRow.addView(TextView(this@GesturePermissionGuideActivity).apply {
                    text = item.title
                    setTextColor(color(R.color.text_primary))
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                titleRow.addView(TextView(this@GesturePermissionGuideActivity).apply {
                    text = item.status.label
                    setTextColor(item.status.textColor)
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    background = roundedBg(item.status.bgColor, dp(999).toFloat())
                })
                addView(titleRow)

                addView(TextView(this@GesturePermissionGuideActivity).apply {
                    text = item.desc
                    setTextColor(color(R.color.text_secondary))
                    textSize = 12f
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setPadding(0, dp(6), 0, dp(10))
                })

                val needsAction = item.required && item.autoDetectable && !item.status.verified
                addView(MaterialButton(this@GesturePermissionGuideActivity).apply {
                    text = item.actionText
                    textSize = 13.5f
                    cornerRadius = dp(999)
                    isAllCaps = false
                    insetTop = 0
                    insetBottom = 0
                    styleGuideButton(this, emphasize = needsAction)
                    setOnClickListener { item.onAction() }
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(46)
                ))
            })
        }
    }

    private fun ready(label: String) =
        StatusStyle(label, color(R.color.success_color), color(R.color.income_soft), true)

    private fun actionNeeded(label: String) =
        StatusStyle(label, color(R.color.danger_color), color(R.color.expense_soft), false)

    private fun manual(label: String) =
        StatusStyle(label, color(R.color.warning_text_strong), color(R.color.warning_soft), false)

    private fun optional(label: String) =
        StatusStyle(label, color(R.color.text_secondary), color(R.color.surface_secondary), true)

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return runCatching {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        }.getOrDefault(false)
    }

    private fun isBackgroundRestricted(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
                am.isBackgroundRestricted
            } else {
                false
            }
        }.getOrDefault(false)
    }

    private fun openOverlaySettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
        } else {
            appDetailsIntent()
        }
        startSettingsActivity(intent)
    }

    private fun openAppDetailsForBattery() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                runCatching {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName"))
                    startActivity(intent)
                    return
                }
            }
        }
        startSettingsActivity(appDetailsIntent())
    }

    private fun openAutoStartSettings() {
        val intents = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
            Intent().setComponent(ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
            Intent().setComponent(ComponentName("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity"))
        )
        val started = intents.any { intent ->
            runCatching {
                startActivity(intent)
                true
            }.getOrDefault(false)
        }
        if (!started) {
            Utils.toast(this, getString(R.string.autostart_hint))
            startSettingsActivity(appDetailsIntent())
        }
    }

    private fun showStartupAndLockGuide() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.autostart_lock_title))
            .setMessage(getString(R.string.autostart_guide_message))
            .setPositiveButton(getString(R.string.open_autostart_settings)) { _, _ -> openAutoStartSettings() }
            .setNegativeButton(getString(R.string.got_it), null)
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = this,
            widthRatio = 0.88f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }

    private fun requestNotificationPermissionOrOpenSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_POST_NOTIFICATIONS
            )
            return
        }
        openNotificationSettings()
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            appDetailsIntent()
        }
        startSettingsActivity(intent)
    }

    private fun isNotificationPermissionReady(): Boolean {
        val permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val appNotificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val channelEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.getNotificationChannel(OverlayService.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        } else {
            true
        }
        return permissionGranted && appNotificationsEnabled && channelEnabled
    }

    private fun appDetailsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }

    private fun startSettingsActivity(intent: Intent) {
        runCatching { startActivity(intent) }
            .onFailure {
                Utils.toast(this, getString(R.string.cannot_open_settings))
                runCatching { startActivity(appDetailsIntent()) }
            }
    }

    private fun warmPaperCard(): MaterialCardView =
        MaterialCardView(this).apply {
            radius = dp(20).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(color(R.color.surface_card))
            strokeColor = color(R.color.card_stroke)
            strokeWidth = dp(1)
            useCompatPadding = false
        }

    private fun roundedBg(color: Int, radius: Float): android.graphics.drawable.Drawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun roundedBgWithStroke(
        fillColor: Int,
        strokeColor: Int,
        radius: Float
    ): android.graphics.drawable.Drawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = radius
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
