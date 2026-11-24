package com.taostudio.tapaccounting.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.CurrencyData
import com.taostudio.tapaccounting.CurrencyInfo
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView

class CurrencyManagerActivity : AppCompatActivity() {

    private companion object {
        /** 主币种：默认启用且不可取消。 */
        const val PRIMARY_CURRENCY = "CNY"
        val COMMON_CURRENCY_PRIORITY = listOf(
            "USD", "HKD", "JPY", "EUR", "GBP",
            "TWD", "KRW", "SGD", "AUD", "CAD",
            "MYR", "THB", "NZD", "CHF", "RUB", "INR"
        ).withIndex().associate { (idx, code) -> code to idx }
    }

    private lateinit var rvList: RecyclerView
    private lateinit var etSearch: EditText
    private lateinit var tvSelectedSummary: TextView
    private lateinit var tvPageHint: TextView
    private lateinit var layoutLoading: View
    private lateinit var layoutEmpty: View
    private lateinit var adapter: CurrencyAdapter
    private var allCurrencies: List<CurrencyInfo> = emptyList()
    
    // Memory cache of enabled currencies code
    private val enabledSet = HashSet<String>()

    private fun openExchangeRatePage() {
        val intent = android.content.Intent(this, ExchangeRateActivity::class.java)
        startActivity(intent)
    }

    /** 点击主币种尝试取消时给出明确提示，而不是让复选框静默翻转。 */
    private fun showPrimaryCurrencyLockedHint(item: CurrencyInfo) {
        Toast.makeText(
            this,
            getString(R.string.currency_primary_locked_hint, item.nameZh),
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_currency_manager)
        
        // Load initial state
        enabledSet.addAll(CurrencyManager.getEnabledCurrencies(this))
        // Ensure CNY is always there
        enabledSet.add("CNY")

        initViews()
    }

    private fun initViews() {
        findViewById<SecondaryPageHeaderView>(R.id.secondary_header).applyEdgeToEdge(window)
        findViewById<ImageView>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<ImageView>(R.id.btn_header_action).setOnClickListener { openExchangeRatePage() }
        findViewById<View>(R.id.layout_rate_settings_entry).setOnClickListener { openExchangeRatePage() }
        etSearch = findViewById(R.id.et_search)
        tvSelectedSummary = findViewById(R.id.tv_selected_summary)
        tvPageHint = findViewById(R.id.tv_page_hint)
        layoutLoading = findViewById(R.id.layout_loading)
        layoutEmpty = findViewById(R.id.layout_empty)
        rvList = findViewById(R.id.rv_currency_list)
        rvList.layoutManager = LinearLayoutManager(this)
        EdgeToEdgeInsets.applyBottomNavPadding(rvList)

        updateSummary()
        loadCurrenciesAsync()

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (::adapter.isInitialized) {
                    adapter.filter(s.toString())
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
    }

    private fun loadCurrenciesAsync() {
        layoutLoading.visibility = View.VISIBLE
        rvList.visibility = View.INVISIBLE
        layoutEmpty.visibility = View.GONE

        lifecycleScope.launch(Dispatchers.Default) {
            val rateCodes = CurrencyManager.getSupportedCurrencies()
            val currencies = CurrencyData.getAllCurrencies(rateCodes)
            withContext(Dispatchers.Main) {
                allCurrencies = currencies
                adapter = CurrencyAdapter(allCurrencies)
                rvList.adapter = adapter
                layoutLoading.visibility = View.GONE
                rvList.visibility = View.VISIBLE
                updateSummary()
                updateEmptyState(adapter.itemCount == 0)
            }
        }
    }

    private fun updateSummary() {
        val selectedCount = enabledSet.size
        tvSelectedSummary.text = getString(R.string.enabled_currency_count, selectedCount)
        tvPageHint.text = if (selectedCount <= 1) {
            "仅使用主币种 · 点击查看与调整汇率"
        } else {
            "点击查看与调整汇率"
        }
    }

    override fun onResume() {
        super.onResume()
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, this)
    }

    private fun updateEmptyState(isEmpty: Boolean) {
        layoutEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    override fun onPause() {
        super.onPause()
        // Save whenever leaving this screen
        CurrencyManager.setEnabledCurrencies(this, enabledSet.toList())
        CurrencyManager.updateRates(this)
    }

    inner class CurrencyAdapter(private val originalList: List<CurrencyInfo>) : RecyclerView.Adapter<CurrencyAdapter.ViewHolder>() {
        
        // We want to show:
        // 1. Enabled items at the top (sorted roughly)
        // 2. Disabled items below
        // But the user requested search. Search usually filters the whole list.
        // Let's implement this: 
        // If search is empty: Show "My Currencies" section (Implicitly at top) then others
        // Actually, a single list with Checked state is simplest. 
        // Let's just sort: Enabled first, then others. Both alphabetical.
        
        private var displayedList: List<CurrencyInfo> = sortList(originalList)

        private fun sortList(list: List<CurrencyInfo>): List<CurrencyInfo> {
            return list.sortedWith(
                compareByDescending<CurrencyInfo> { enabledSet.contains(it.code) }
                    .thenBy { COMMON_CURRENCY_PRIORITY[it.code] ?: Int.MAX_VALUE }
                    .thenBy { it.code }
            )
        }

        fun filter(query: String) {
            val q = query.trim()
            displayedList = if (q.isEmpty()) {
                sortList(originalList)
            } else {
                // When searching, we just show matches, but keeping checked ones visually checked
                sortList(originalList.filter { it.matches(q) })
            }
            notifyDataSetChanged()
            updateEmptyState(displayedList.isEmpty())
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_currency_select, parent, false)
            (view as? CardView)?.setCardBackgroundColor(ContextCompat.getColor(parent.context, R.color.surface_card))
            return ViewHolder(view)
        }

        override fun getItemCount(): Int = displayedList.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = displayedList[position]
            holder.bind(item)
        }

        inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvFlag: TextView = itemView.findViewById(R.id.tv_currency_flag)
            val tvCode: TextView = itemView.findViewById(R.id.tv_currency_code)
            val tvSymbol: TextView = itemView.findViewById(R.id.tv_currency_symbol)
            val tvName: TextView = itemView.findViewById(R.id.tv_currency_name)
            val cbSelect: CheckBox = itemView.findViewById(R.id.cb_select)
            val tvPrimaryBadge: TextView = itemView.findViewById(R.id.tv_primary_badge)

            fun bind(item: CurrencyInfo) {
                val ctx = itemView.context
                tvFlag.text = item.flagEmoji
                tvFlag.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                tvCode.text = item.code
                tvCode.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                tvSymbol.text = item.symbol
                tvSymbol.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                tvName.text = "${item.nameZh} · ${item.countryZh}"
                tvName.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))

                val isChecked = enabledSet.contains(item.code)
                cbSelect.isChecked = isChecked
                tvPrimaryBadge.visibility =
                    if (item.code == PRIMARY_CURRENCY) View.VISIBLE else View.GONE

                // CNY 是主币种，不可取消。
                // 不再设 alpha / isEnabled：变暗 + 灰勾在 Android 上等于「不可用」的通用信号，
                // 而主币种恰恰是默认且必须开启的那一个。现在整行保持正常对比度、勾保持品牌色，
                // 由「主币种」徽章解释它为什么点不动（勾本身不挂监听，XML 里也是 clickable=false）。
                cbSelect.isEnabled = true
                if (item.code == PRIMARY_CURRENCY) {
                    // 必须显式把 isClickable 复位为 false：ViewHolder 复用后，
                    // 上一次绑定其他币种时已把 CheckBox 置为 clickable=true，
                    // 仅 setOnClickListener(null) 无法撤销，CheckBox 仍会自行翻转动效，
                    // 看起来像被取消（实际未保存，重进页面又勾上）。
                    cbSelect.setOnClickListener(null)
                    cbSelect.isClickable = false
                    itemView.setOnClickListener {
                        showPrimaryCurrencyLockedHint(item)
                    }
                } else {
                    itemView.setOnClickListener {
                        toggleSelection(item)
                    }
                    // Allow clicking checkbox directly too, but better just item click
                    cbSelect.setOnClickListener {
                        toggleSelection(item)
                    }
                }
            }

            private fun toggleSelection(item: CurrencyInfo) {
                // 双保险：任何路径都不允许取消主币种。
                if (item.code == PRIMARY_CURRENCY) {
                    cbSelect.isChecked = true
                    showPrimaryCurrencyLockedHint(item)
                    return
                }
                if (enabledSet.contains(item.code)) {
                    enabledSet.remove(item.code)
                } else {
                    enabledSet.add(item.code)
                }
                notifyItemChanged(adapterPosition)
                updateSummary()
            }
        }
    }
}

