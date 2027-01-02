package com.mytvb.ui.fragment.main

interface MainTabFocusTarget {
    fun focusEntryFromMainTab(): Boolean

    fun focusEntryFromMainTab(anchorView: android.view.View?, preferSpatialEntry: Boolean): Boolean {
        return focusEntryFromMainTab()
    }

    /**
     * 程序化焦点恢复由 MainActivity 锚点直落（overlay 弹出/外部 Activity 返回的
     * anchor.requestFocus()）前调用。宿主若持有「焦点停留即自动切换」的入口列表
     * （如动态页左 UP 列表的 FocusAutoSwitch），应只抑制恢复那一次落焦的自动切换，
     * 防止被当成用户路过而改写筛选态；只影响 auto-switch，不影响焦点落点。
     * [targetPos] 为预期落点行，取不到传 null（退化为窗内一次性抑制）。默认空实现。
     */
    fun suppressProgrammaticFocusAutoSwitch(reason: String, targetPos: Int? = null) {}

    /**
     * [view] 属于本页左 UP 列表时返回其 adapter position（锚点直落的抑制目标行），
     * 不属于或取不到返回 null。默认 null（宿主无左列表）。
     */
    fun upListAdapterPositionOf(view: android.view.View): Int? = null
}
