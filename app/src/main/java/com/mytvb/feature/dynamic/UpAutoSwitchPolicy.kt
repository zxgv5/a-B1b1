package com.mytvb.feature.dynamic

/**
 * 动态页左 UP 列表「焦点自动切换」（FocusAutoSwitch）触发判定。纯 Kotlin 抽出，
 * 供 JVM 单测直接覆盖（独立于 DynamicUpAdapter，不背 RecyclerView 类依赖）。
 */
internal enum class UpAutoSwitchDecision {
    /** 开关关 / 无效行 / 焦点落在选中行：什么都不做 */
    IDLE,

    /** 程序化焦点恢复抑制窗内：不排 dwell（防止恢复落焦被当成用户路过而改写筛选态） */
    SUPPRESSED,

    /** 排 dwell，停留 [com.mytvb.core.ui.focus.FocusAutoSwitch.DWELL_DELAY_MS] 后触发 */
    SCHEDULED,
}

internal object UpAutoSwitchPolicy {
    /** 与 RecyclerView.NO_POSITION 同值；抽常量避免单测依赖 Android 类。 */
    const val NO_POSITION = -1

    /**
     * 焦点落到某条 UP 条目时 auto-switch 的处理决策。
     * [suppressReason] 非空表示处于程序化恢复抑制窗内
     * （[DynamicUpAdapter.beginProgrammaticFocusRestore] 置窗）。
     * [suppressTargetPos] 为抑制目标行：null 表示「窗内一次性」（首次左列表焦点回调即
     * 抑制，由调用方消费清除）；非 null 时只抑制落到目标行的那次恢复落焦，落到别的行
     * 说明用户已接管导航，按无抑制的原逻辑判定，避免吞掉恢复后紧随的连按导航。
     */
    fun decide(
        enabled: Boolean,
        suppressReason: String?,
        suppressTargetPos: Int?,
        pos: Int,
        selectedPosition: Int,
    ): UpAutoSwitchDecision {
        if (!enabled) {
            return UpAutoSwitchDecision.IDLE
        }
        val suppressed = suppressReason != null &&
            (suppressTargetPos == null || pos == suppressTargetPos)
        if (suppressed) {
            return UpAutoSwitchDecision.SUPPRESSED
        }
        return naturalDecision(pos, selectedPosition)
    }

    /** 无抑制时的原逻辑：无效行/选中行无事发生，用户导航到非选中行排 dwell。 */
    private fun naturalDecision(pos: Int, selectedPosition: Int): UpAutoSwitchDecision =
        if (pos == NO_POSITION || pos == selectedPosition) {
            UpAutoSwitchDecision.IDLE
        } else {
            UpAutoSwitchDecision.SCHEDULED
        }
}
