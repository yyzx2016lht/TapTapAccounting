package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.CurrencyData
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs

object CurrencyUtils {
    /**
     * 多币种金额出口（JPY 等 0 小数币种按 [decimalPlaces] 取整，见 [MoneyConversionService]）。
     * CNY 等 2 小数币种的展示口径与 [AmountFormatHelper.formatMoney] 一致（负号在币种符号前）。
     */
    fun formatAmount(amount: Double, currencyCode: String): String {
        val info = CurrencyData.getInfo(currencyCode)
        val symbol = info?.symbol ?: ""
        val rounded = MoneyConversionService.roundMoneyForCurrency(amount, currencyCode)

        val formatter = NumberFormat.getNumberInstance(Locale.getDefault())
        val decimals = decimalPlaces(currencyCode)
        formatter.minimumFractionDigits = decimals
        formatter.maximumFractionDigits = decimals

        val sign = if (rounded < 0) "-" else ""
        return "$sign$symbol${formatter.format(abs(rounded))}"
    }

    fun decimalPlaces(currencyCode: String): Int {
        return when (currencyCode.uppercase(java.util.Locale.ROOT)) {
            "JPY", "KRW", "VND", "HUF", "CLP", "ISK", "BIF", "DJF", "GNF", "KMF", "MGA", "PYG", "RWF", "UGX", "VUV", "XAF", "XOF", "XPF" -> 0
            else -> 2
        }
    }
}

