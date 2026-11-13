package com.taostudio.tapaccounting.tap

/**
 * 敲击检测当前处于哪种状态。
 *
 * 存在的意义是让前台服务通知能如实显示"检测现在到底在干什么"。
 */
enum class TapDetectionState {
    /** 检测器没有运行：息屏、横屏屏蔽，或用户关掉了开关。 */
    Off,

    /** 全程 ML：加速度计 + 陀螺仪 + 神经网络。 */
    AlwaysMl,
}
