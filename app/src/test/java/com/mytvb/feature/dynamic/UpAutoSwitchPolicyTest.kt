package com.mytvb.feature.dynamic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 动态页左 UP 列表 FocusAutoSwitch 触发判定的单元测试。
 *
 * 背景：进详情页返回等程序化焦点恢复会把焦点落回左列表，FocusAutoSwitch 开启时
 * 落焦停留 300ms 即被当成「用户路过」自动 selectUp，把 UP 筛选态改写成落点行
 * （如 pos 0 的「全部动态」）。修复核心：程序化恢复置抑制窗，但「只抑制恢复那一次
 * 落焦」——窗内焦点落到目标行（targetPos）才 SUPPRESSED，落到别的行说明用户已
 * 接管导航，按无抑制原逻辑走，不吞恢复后紧随的连按。
 * 与 DynamicUpAdapter 的映射：adapter 读端判定 SUPPRESSED 或窗内其它焦点变化后调
 * consumeProgrammaticSuppress() 清抑制（reason/targetPos 置 null），对应下方
 * 「一次性消费」用例中把 suppressReason 传回 null 的第二次 decide。
 */
class UpAutoSwitchPolicyTest {

    // ---- 窗内落目标行：抑制（bug 修复核心）----

    @Test
    fun targetRowSuppressed() {
        // 恢复落「全部动态」行（pos 0）而选中态在行 3：抑制，筛选态不被改写
        assertEquals(
            UpAutoSwitchDecision.SUPPRESSED,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = "overlay_anchor_restore",
                suppressTargetPos = 0,
                pos = 0,
                selectedPosition = 3
            )
        )
        // 恢复落选中行：同样按抑制口径记日志并消费（行为上本就无事发生）
        assertEquals(
            UpAutoSwitchDecision.SUPPRESSED,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = "preferred_left_up_list",
                suppressTargetPos = 3,
                pos = 3,
                selectedPosition = 3
            )
        )
    }

    // ---- 窗内落到别的行：用户已接管，按原逻辑判定（连按导航不被吞）----

    @Test
    fun windowRowOtherThanTargetSchedules() {
        // target=3，用户 200ms 内 DOWN 到行 4：正常排 dwell（修复前该路径能切）
        assertEquals(
            UpAutoSwitchDecision.SCHEDULED,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = "nearest_from_right",
                suppressTargetPos = 3,
                pos = 4,
                selectedPosition = 3
            )
        )
        // 落到别的行且恰为选中行：原逻辑 IDLE（选中行本就不排 dwell）
        assertEquals(
            UpAutoSwitchDecision.IDLE,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = "nearest_from_right",
                suppressTargetPos = 3,
                pos = 1,
                selectedPosition = 1
            )
        )
    }

    // ---- targetPos=null：窗内一次性，消费后再导航正常 ----

    @Test
    fun nullTargetIsOneShotConsumedThenSchedules() {
        // 第一次左列表焦点回调：抑制
        assertEquals(
            UpAutoSwitchDecision.SUPPRESSED,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = "overlay_anchor_restore",
                suppressTargetPos = null,
                pos = 2,
                selectedPosition = 0
            )
        )
        // adapter consumeProgrammaticSuppress() 把 reason/targetPos 清掉，第二次判定
        // （用户 200ms 内按 DOWN 到行 3）不再受抑制，正常排 dwell
        assertEquals(
            UpAutoSwitchDecision.SCHEDULED,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = null,
                suppressTargetPos = null,
                pos = 3,
                selectedPosition = 0
            )
        )
    }

    // ---- 开关关：功能整体关闭 ----

    @Test
    fun disabledSwitchIsIdle() {
        assertEquals(
            UpAutoSwitchDecision.IDLE,
            UpAutoSwitchPolicy.decide(
                enabled = false,
                suppressReason = null,
                suppressTargetPos = null,
                pos = 5,
                selectedPosition = 0
            )
        )
    }

    // ---- 无抑制时：选中行/无效行不排 dwell ----

    @Test
    fun selectedOrInvalidPositionIsIdle() {
        assertEquals(
            UpAutoSwitchDecision.IDLE,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = null,
                suppressTargetPos = null,
                pos = 3,
                selectedPosition = 3
            )
        )
        assertEquals(
            UpAutoSwitchDecision.IDLE,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = null,
                suppressTargetPos = null,
                pos = UpAutoSwitchPolicy.NO_POSITION,
                selectedPosition = 0
            )
        )
    }

    // ---- 无抑制时：用户方向键导航到非选中行排 dwell ----

    @Test
    fun userNavigationToOtherRowSchedules() {
        assertEquals(
            UpAutoSwitchDecision.SCHEDULED,
            UpAutoSwitchPolicy.decide(
                enabled = true,
                suppressReason = null,
                suppressTargetPos = null,
                pos = 0,
                selectedPosition = 3
            )
        )
    }
}
