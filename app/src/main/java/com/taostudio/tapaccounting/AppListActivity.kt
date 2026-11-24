package com.taostudio.tapaccounting

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView
import kotlinx.coroutines.*

class AppListActivity : AppCompatActivity() {

    private data class AppEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable?
    )

    private val selectedPackageNames = mutableSetOf<String>()
    private var allFilteredApps: List<AppEntry> = emptyList() // 保存完整列表用于搜索恢复
    private var currentDisplayingApps: List<AppEntry> = emptyList()
    private lateinit var adapter: AppCardAdapter
    private val uiScope = kotlinx.coroutines.MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_list)

        findViewById<SecondaryPageHeaderView>(R.id.secondary_header).applyEdgeToEdge(window)
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        EdgeToEdgeInsets.applyBottomNavPadding(findViewById(R.id.layout_bottom_save_bar))

        checkShizukuStatus()

        val listView = findViewById<ListView>(R.id.lv_apps)
        val etSearch = findViewById<EditText>(R.id.et_search_app)
        val pbLoading = findViewById<ProgressBar>(R.id.pb_loading)
        val pm = packageManager

        // 1. 初始化白名单数据
        selectedPackageNames.addAll(Prefs.getAppWhiteList(this))

        // 2. 设置卡片适配器
        adapter = AppCardAdapter()
        listView.adapter = adapter

        // 3. 异步获取并排序应用
        pbLoading.visibility = View.VISIBLE
        listView.visibility = View.GONE

        // P1-29: 可取消的 UI 作用域
        uiScope.launch {
            val allApps = withContext(Dispatchers.IO) {
                pm.getInstalledApplications(PackageManager.GET_META_DATA).filter { app ->
                    val isSystemApp = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val hasLauncher = pm.getLaunchIntentForPackage(app.packageName) != null
                    app.packageName != packageName && (hasLauncher || !isSystemApp)
                }.map { app ->
                    AppEntry(
                        packageName = app.packageName,
                        label = app.loadLabel(pm).toString(),
                        icon = runCatching { app.loadIcon(pm) }.getOrNull()
                    )
                }.sortedWith(
                    compareByDescending<AppEntry> {
                        selectedPackageNames.contains(it.packageName)
                    }.thenBy { it.label }
                )
            }

            allFilteredApps = allApps
            pbLoading.visibility = View.GONE
            listView.visibility = View.VISIBLE
            updateListView(allFilteredApps)
        }

        // 4. 点击事件
        listView.setOnItemClickListener { _, _, position, _ ->
            val app = currentDisplayingApps.getOrNull(position) ?: return@setOnItemClickListener
            val pkg = app.packageName
            if (selectedPackageNames.contains(pkg)) {
                selectedPackageNames.remove(pkg)
            } else {
                selectedPackageNames.add(pkg)
            }
            adapter.notifyDataSetChanged()
        }

        // 5. 搜索逻辑
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val keyword = s.toString().lowercase()
                val searchResult = allFilteredApps.filter {
                    it.label.lowercase().contains(keyword) ||
                        it.packageName.lowercase().contains(keyword)
                }
                updateListView(searchResult)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // 6. 保存逻辑
        findViewById<MaterialButton>(R.id.btn_save).setOnClickListener {
            Prefs.setAppWhiteList(this, selectedPackageNames)
            Utils.toast(this, getString(R.string.whitelist_saved_fmt, selectedPackageNames.size))
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, this)
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun updateListView(list: List<AppEntry>) {
        currentDisplayingApps = list
        adapter.notifyDataSetChanged()
    }

    private inner class AppCardAdapter : BaseAdapter() {
        override fun getCount(): Int = currentDisplayingApps.size
        override fun getItem(position: Int): AppEntry = currentDisplayingApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: RowHolder
            val wrapper: FrameLayout
            if (convertView == null) {
                wrapper = FrameLayout(this@AppListActivity).apply {
                    setPadding(0, dp(4), 0, dp(4))
                }
                val card = MaterialCardView(this@AppListActivity).apply {
                    radius = dp(14).toFloat()
                    cardElevation = 0f
                    strokeWidth = dp(1)
                    strokeColor = ContextCompat.getColor(this@AppListActivity, R.color.card_stroke)
                    setCardBackgroundColor(ContextCompat.getColor(this@AppListActivity, R.color.surface_card))
                    val outValue = android.util.TypedValue()
                    if (theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                        foreground = ContextCompat.getDrawable(this@AppListActivity, outValue.resourceId)
                    }
                }
                val row = LinearLayout(this@AppListActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                val icon = ImageView(this@AppListActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                }
                val textCol = LinearLayout(this@AppListActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(12)
                        marginEnd = dp(8)
                    }
                }
                val tvLabel = TextView(this@AppListActivity).apply {
                    setTextColor(ContextCompat.getColor(this@AppListActivity, R.color.text_primary))
                    textSize = 15f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                }
                val tvPkg = TextView(this@AppListActivity).apply {
                    setTextColor(ContextCompat.getColor(this@AppListActivity, R.color.text_tertiary))
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                textCol.addView(tvLabel)
                textCol.addView(tvPkg)
                val check = CheckBox(this@AppListActivity).apply {
                    isClickable = false
                    isFocusable = false
                    buttonTintList = ColorStateList.valueOf(ContextCompat.getColor(this@AppListActivity, R.color.brand_primary))
                }
                row.addView(icon)
                row.addView(textCol)
                row.addView(check)
                card.addView(row)
                wrapper.addView(card, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ))
                holder = RowHolder(icon, tvLabel, tvPkg, check)
                wrapper.tag = holder
            } else {
                wrapper = convertView as FrameLayout
                holder = wrapper.tag as RowHolder
            }

            val item = getItem(position)
            holder.icon.setImageDrawable(item.icon)
            holder.label.text = item.label
            holder.pkg.text = item.packageName
            holder.check.isChecked = selectedPackageNames.contains(item.packageName)
            return wrapper
        }
    }

    private data class RowHolder(
        val icon: ImageView,
        val label: TextView,
        val pkg: TextView,
        val check: CheckBox
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ... checkShizukuStatus 保持不变 ...
    private fun checkShizukuStatus() {
        if (!ShizukuSafe.isBinderAlive()) {
            Utils.toast(this, getString(R.string.shizuku_not_running))
        } else if (!ShizukuSafe.hasPermission(this)) {
            Utils.toast(this, getString(R.string.shizuku_unauthorized))
        }
    }
}

