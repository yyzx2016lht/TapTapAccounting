package com.taostudio.tapaccounting.logic

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ImageView
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import kotlin.math.abs

/**
 * Resolves category icon foreground tint & circular badge background colors.
 *
 * Supports two display modes:
 * - Mode A (`semantic`): expense red / income green / neutral refund & transfer.
 * - Mode B (`category`): 5 low-saturation Morandi pastel pairs by top-level expense category,
 *   while preserving semantic green for income and subtle neutral for refund/transfer.
 */
object CategoryIconPalette {

    data class IconColors(
        @ColorInt val iconTint: Int,
        @ColorInt val badgeBg: Int
    )

    enum class ColorBucket {
        NEUTRAL,
        EXPENSE_SEMANTIC,
        INCOME_SEMANTIC,
        PASTEL_TERRACOTTA,
        PASTEL_SLATE_BLUE,
        PASTEL_AMBER,
        PASTEL_PLUM,
        PASTEL_SAGE
    }

    private val PASTEL_BUCKETS = arrayOf(
        ColorBucket.PASTEL_TERRACOTTA,
        ColorBucket.PASTEL_SLATE_BLUE,
        ColorBucket.PASTEL_AMBER,
        ColorBucket.PASTEL_PLUM,
        ColorBucket.PASTEL_SAGE
    )

    private val TOP_SEGMENT_SPLIT_REGEX = Regex("\\s*(?:/:::/|/::/| > | - |·|>|-)\\s*")

    private val TERRACOTTA_KEYWORDS = listOf(
        "餐饮", "饮食", "美食", "三餐", "早餐", "午餐", "晚餐", "夜宵",
        "零食", "咖啡", "奶茶", "饮品", "茶饮", "酒水", "买菜", "蔬菜",
        "水果", "外卖", "食堂", "聚餐", "烘焙", "甜品"
    )

    private val SLATE_BLUE_KEYWORDS = listOf(
        "交通", "出行", "汽车", "养车", "打车", "公交", "地铁", "高铁",
        "火车", "飞机", "机票", "停车", "加油", "充电", "旅行", "旅游",
        "差旅", "通讯", "话费", "网络", "网费", "宽带", "数码", "电子",
        "手机", "电脑"
    )

    private val AMBER_KEYWORDS = listOf(
        "住房", "居住", "房租", "租房", "房贷", "水电", "水费", "电费",
        "燃气", "取暖", "家居", "居家", "装修", "日用", "百货", "物业",
        "办公", "文具", "维修", "保险", "税费"
    )

    private val PLUM_KEYWORDS = listOf(
        "购物", "消费", "网购", "服饰", "衣服", "鞋包", "美妆", "护肤",
        "丽人", "美发", "母婴", "育儿", "孩子", "宠物", "礼金", "人情",
        "红包", "礼物", "送礼", "社交", "鲜花"
    )

    private val SAGE_KEYWORDS = listOf(
        "娱乐", "休闲", "电影", "游戏", "会员", "订阅", "运动", "健身",
        "体育", "学习", "教育", "培训", "书籍", "买书", "医疗", "健康",
        "看病", "买药", "体检", "牙科", "慈善", "公益", "捐赠"
    )

    private val BUCKET_KEYWORDS: List<Pair<ColorBucket, List<String>>> = listOf(
        ColorBucket.PASTEL_TERRACOTTA to TERRACOTTA_KEYWORDS,
        ColorBucket.PASTEL_SLATE_BLUE to SLATE_BLUE_KEYWORDS,
        ColorBucket.PASTEL_AMBER to AMBER_KEYWORDS,
        ColorBucket.PASTEL_PLUM to PLUM_KEYWORDS,
        ColorBucket.PASTEL_SAGE to SAGE_KEYWORDS
    )

    /** Extracts the trimmed top-level category segment before any hierarchy separator. */
    fun extractTopLevelCategory(categoryName: String): String {
        val cleaned = CategoryNameNormalizer.stripRefundPrefix(categoryName).trim()
        if (cleaned.isEmpty()) return ""
        val first = cleaned.split(TOP_SEGMENT_SPLIT_REGEX, limit = 2).firstOrNull()?.trim().orEmpty()
        return first.ifEmpty { cleaned }
    }

    /** Pure-JVM bucket resolution for unit testing and color lookup. */
    fun resolveBucket(
        categoryName: String,
        billType: Int,
        isRefund: Boolean = false,
        isTransfer: Boolean = false,
        useCategoryPastel: Boolean
    ): ColorBucket {
        if (isRefund || isTransfer || billType == Bill.TYPE_TRANSFER || billType == Bill.TYPE_REPAYMENT) {
            return ColorBucket.NEUTRAL
        }
        if (billType == Bill.TYPE_INCOME) {
            return ColorBucket.INCOME_SEMANTIC
        }
        if (!useCategoryPastel) {
            return ColorBucket.EXPENSE_SEMANTIC
        }

        val topName = extractTopLevelCategory(categoryName)
        if (topName.isNotEmpty()) {
            for ((bucket, keywords) in BUCKET_KEYWORDS) {
                if (keywords.any { kw -> topName.contains(kw, ignoreCase = true) }) {
                    return bucket
                }
            }
        }
        val bucketIndex = (abs(topName.hashCode().toLong()) % PASTEL_BUCKETS.size).toInt()
        return PASTEL_BUCKETS[bucketIndex]
    }

    fun resolve(
        ctx: Context,
        categoryName: String,
        billType: Int,
        isRefund: Boolean = false,
        isTransfer: Boolean = false
    ): IconColors {
        val useCategoryPastel = Prefs.isCategoryPastelColorMode(ctx)
        return resolveForMode(ctx, categoryName, billType, isRefund, isTransfer, useCategoryPastel)
    }

    fun resolveForMode(
        ctx: Context,
        categoryName: String,
        billType: Int,
        isRefund: Boolean = false,
        isTransfer: Boolean = false,
        useCategoryPastel: Boolean
    ): IconColors {
        val bucket = resolveBucket(
            categoryName = categoryName,
            billType = billType,
            isRefund = isRefund,
            isTransfer = isTransfer,
            useCategoryPastel = useCategoryPastel
        )
        val (fgRes, bgRes) = when (bucket) {
            ColorBucket.NEUTRAL -> R.color.text_secondary to R.color.surface_slot
            ColorBucket.EXPENSE_SEMANTIC -> R.color.expense_color to R.color.expense_soft
            ColorBucket.INCOME_SEMANTIC -> R.color.income_color to R.color.income_soft
            ColorBucket.PASTEL_TERRACOTTA -> R.color.cat_pastel_terracotta_fg to R.color.cat_pastel_terracotta_bg
            ColorBucket.PASTEL_SLATE_BLUE -> R.color.cat_pastel_slate_blue_fg to R.color.cat_pastel_slate_blue_bg
            ColorBucket.PASTEL_AMBER -> R.color.cat_pastel_amber_fg to R.color.cat_pastel_amber_bg
            ColorBucket.PASTEL_PLUM -> R.color.cat_pastel_plum_fg to R.color.cat_pastel_plum_bg
            ColorBucket.PASTEL_SAGE -> R.color.cat_pastel_sage_fg to R.color.cat_pastel_sage_bg
        }
        return IconColors(
            iconTint = ContextCompat.getColor(ctx, fgRes),
            badgeBg = ContextCompat.getColor(ctx, bgRes)
        )
    }

    /** Applies a circular badge background color and icon foreground tint cleanly for ViewHolders. */
    fun applyBadgeAndIconTint(iconContainer: View?, iconView: ImageView, colors: IconColors) {
        if (iconContainer != null) {
            iconContainer.backgroundTintList = null
            val existing = iconContainer.background as? GradientDrawable
            if (existing != null && existing.shape == GradientDrawable.OVAL) {
                existing.mutate()
                existing.setColor(colors.badgeBg)
            } else {
                iconContainer.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colors.badgeBg)
                }
            }
        }
        iconView.imageTintList = null
        iconView.setColorFilter(colors.iconTint)
    }
}
