package com.taostudio.tapaccounting.ui.main.home

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.github.mikephil.charting.animation.ChartAnimator
import com.github.mikephil.charting.charts.BarChart
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.interfaces.datasets.IBarDataSet
import com.github.mikephil.charting.renderer.BarChartRenderer
import com.github.mikephil.charting.utils.Utils
import com.github.mikephil.charting.utils.ViewPortHandler
import kotlin.math.min

/**
 * 首页趋势卡柱状渲染器：
 * - 所有模式统一「仅顶部两角圆角」，不再 7 日全圆 / 15 日半圆来回跳；
 * - 极小非零金额保底 6dp 可见柱高；
 * - 柱顶金额（含收&支分组）按实际文本宽度做全局防重叠绘制。
 */
class RoundedBarChartRenderer(
    chart: BarChart,
    animator: ChartAnimator,
    viewPortHandler: ViewPortHandler
) : BarChartRenderer(chart, animator, viewPortHandler) {

    /**
     * 柱顶金额防重叠：7日/15日/收&支分组模式都启用，
     * 跨数据集统一收集候选标签后按 x 排序贪心放置。
     */
    var denseValueLabels: Boolean = false

    private val barRect = RectF()
    private val maxCornerRadiusPx = Utils.convertDpToPixel(6f)
    private val minBarHeightPx = Utils.convertDpToPixel(4.5f)

    private class LabelCandidate(
        val label: String,
        val x: Float,
        val y: Float,
        val color: Int
    ) {
        var halfWidth: Float = 0f
    }

    override fun drawDataSet(c: Canvas, dataSet: IBarDataSet, index: Int) {
        val trans = mChart.getTransformer(dataSet.axisDependency)
        val buffer = mBarBuffers[index]
        mBarBorderPaint.color = dataSet.barBorderColor
        mBarBorderPaint.strokeWidth = Utils.convertDpToPixel(dataSet.barBorderWidth)

        buffer.setPhases(mAnimator.phaseX, mAnimator.phaseY)
        buffer.setDataSet(index)
        buffer.setInverted(mChart.isInverted(dataSet.axisDependency))
        buffer.setBarWidth(mChart.barData.barWidth)
        buffer.feed(dataSet)
        trans.pointValuesToPixel(buffer.buffer)

        val isSingleColor = dataSet.colors.size == 1
        if (isSingleColor) {
            mRenderPaint.color = dataSet.color
        }

        var j = 0
        while (j < buffer.size()) {
            val left = buffer.buffer[j]
            val top = buffer.buffer[j + 1]
            val right = buffer.buffer[j + 2]
            val bottom = buffer.buffer[j + 3]

            if (!mViewPortHandler.isInBoundsLeft(right)) {
                j += 4
                continue
            }
            if (!mViewPortHandler.isInBoundsRight(left)) break

            if (!isSingleColor) {
                mRenderPaint.color = dataSet.getColor(j / 4)
            }

            val entry = dataSet.getEntryForIndex(j / 4) as? BarEntry
            if (entry == null || entry.y <= 0f) {
                j += 4
                continue
            }

            val rawHeight = bottom - top
            if (rawHeight <= 0f) {
                j += 4
                continue
            }

            barRect.set(left, top, right, bottom)
            if (barRect.height() < minBarHeightPx) {
                barRect.top = barRect.bottom - minBarHeightPx
            }

            // 圆角半径随实际柱宽收敛，窄柱也不会变成胶囊。
            val radius = min(
                maxCornerRadiusPx,
                min(barRect.width() * 0.42f, min(barRect.width() / 2f, barRect.height()))
            )
            val radii = floatArrayOf(
                radius, radius, // Top-left
                radius, radius, // Top-right
                0f, 0f,         // Bottom-right
                0f, 0f          // Bottom-left
            )

            val path = Path().apply {
                reset()
                addRoundRect(barRect, radii, Path.Direction.CW)
            }

            c.drawPath(path, mRenderPaint)

            if (dataSet.barBorderWidth > 0f) {
                c.drawPath(path, mBarBorderPaint)
            }

            j += 4
        }
    }

    override fun drawValues(c: Canvas) {
        val barData = mChart.barData ?: return
        if (barData.dataSetCount == 0) return
        if (barData.dataSets.any { it.isStacked }) {
            // 本卡片不使用堆叠柱；若未来出现则回退库默认逻辑，保证兼容。
            super.drawValues(c)
            return
        }
        if (!denseValueLabels) {
            super.drawValues(c)
            return
        }

        val valueOffsetPlus = Utils.convertDpToPixel(4.5f)
        val labelGap = Utils.convertDpToPixel(2f)
        val edgeTolerance = Utils.convertDpToPixel(2f)
        val drawAbove = mChart.isDrawValueAboveBarEnabled
        val contentLeft = mViewPortHandler.contentLeft()
        val contentRight = mViewPortHandler.contentRight()

        val candidates = mutableListOf<LabelCandidate>()

        for (i in 0 until barData.dataSetCount) {
            val dataSet = barData.dataSets[i]
            if (!dataSet.isDrawValuesEnabled && !dataSet.isDrawIconsEnabled) continue

            applyValueTextStyle(dataSet)
            mValuePaint.textAlign = Paint.Align.CENTER

            val isInverted = mChart.isInverted(dataSet.axisDependency)
            val valueTextHeight = Utils.calcTextHeight(mValuePaint, "8")
            var posOffset = if (drawAbove) -valueOffsetPlus else valueTextHeight + valueOffsetPlus
            var negOffset = if (drawAbove) valueTextHeight + valueOffsetPlus else -valueOffsetPlus
            if (isInverted) {
                posOffset = -posOffset - valueTextHeight
                negOffset = -negOffset - valueTextHeight
            }

            val buffer = mBarBuffers[i]
            val phaseX = mAnimator.phaseX

            var j = 0
            while (j < buffer.buffer.size * phaseX) {
                val x = (buffer.buffer[j] + buffer.buffer[j + 2]) / 2f
                if (!mViewPortHandler.isInBoundsRight(x)) break
                if (!mViewPortHandler.isInBoundsY(buffer.buffer[j + 1]) ||
                    !mViewPortHandler.isInBoundsLeft(x)
                ) {
                    j += 4
                    continue
                }

                val entry = dataSet.getEntryForIndex(j / 4) as? BarEntry
                if (entry != null && dataSet.isDrawValuesEnabled && entry.y > 0f) {
                    val label = dataSet.valueFormatter.getBarLabel(entry)
                    if (label.isNotEmpty()) {
                        val candidate = LabelCandidate(
                            label = label,
                            x = x,
                            y = if (entry.y >= 0f) {
                                buffer.buffer[j + 1] + posOffset
                            } else {
                                buffer.buffer[j + 3] + negOffset
                            },
                            color = dataSet.getValueTextColor(j / 4)
                        )
                        mValuePaint.color = candidate.color
                        candidate.halfWidth = mValuePaint.measureText(label) / 2f
                        candidates.add(candidate)
                    }
                }
                j += 4
            }
        }

        // 跨数据集（支出/收入）全局按 x 排序后贪心放置，避免同组两柱标签互相压盖。
        candidates.sortBy { it.x }
        var lastLabelRight = Float.NEGATIVE_INFINITY
        candidates.forEach { candidate ->
            val left = candidate.x - candidate.halfWidth
            val right = candidate.x + candidate.halfWidth
            if (left > lastLabelRight + labelGap &&
                left >= contentLeft - edgeTolerance &&
                right <= contentRight + edgeTolerance
            ) {
                lastLabelRight = right
                mValuePaint.color = candidate.color
                c.drawText(candidate.label, candidate.x, candidate.y, mValuePaint)
            }
        }
    }
}
