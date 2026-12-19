package com.potaperper.wereadtv.ui

import android.view.KeyEvent

/**
 * 遥控器按键状态机（纯状态逻辑，无 View / Handler 依赖）。
 *
 * 解决的问题：
 * 1. 忽略孤立 ACTION_UP（浮层关闭、失焦恢复、蓝牙/红外重发 UP 时不误触翻页或跳章）。
 * 2. 丢 UP 后下一次按键超过 [REPEAT_CONTINUATION_MAX_GAP_MS] 自动视为新按键，不再卡死在旧按下时间。
 * 3. 统一使用硬件单调时间戳（event.downTime / event.eventTime），避免主线程卡顿/GC 误判长按。
 * 4. 长按需同时满足最小连发次数与真实按住时长，避免短按爆发多次 repeatCount=0 的遥控器误跳章。
 * 5. 关闭长按跳章模式时，短按做防抖，长按只产出 [Action.RepeatStep] 供快进翻页。
 */
class RemoteKeyController {

    sealed class Action {
        data object None : Action()
        data class ShortTap(val keyCode: Int) : Action()
        data class LongPress(val keyCode: Int) : Action()
        data class RepeatStep(val keyCode: Int) : Action()
    }

    companion object {
        const val LONG_PRESS_MS = 750L
        const val REPEAT_CONTINUATION_MAX_GAP_MS = 350L
        const val SHORT_TAP_DEBOUNCE_MS = 140L
        const val FAST_REPEAT_INTERVAL_MS = 260L
        const val LONG_PRESS_MIN_REPEATS = 4
    }

    private var activeKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    private var downEventTime: Long = 0L
    private var downKeyEventDownTime: Long = 0L
    private var lastDownEventTime: Long = 0L
    private var downPackets: Int = 0
    private var longPressFired: Boolean = false
    private var lastTriggerEventTime: Long = 0L
    private var swallowUpKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN

    /** 清空全部按键状态（切模式、弹/关浮层、失焦、切章、释放时调用） */
    fun reset() {
        activeKeyCode = KeyEvent.KEYCODE_UNKNOWN
        downEventTime = 0L
        downKeyEventDownTime = 0L
        lastDownEventTime = 0L
        downPackets = 0
        longPressFired = false
        lastTriggerEventTime = 0L
        swallowUpKeyCode = KeyEvent.KEYCODE_UNKNOWN
    }

    /** 浮层在 ACTION_DOWN 关闭时调用，吞掉紧随其后同 keyCode 的 ACTION_UP */
    fun swallowNextUp(keyCode: Int) {
        swallowUpKeyCode = keyCode
    }

    fun onKeyEvent(event: KeyEvent, longPressEnabled: Boolean): Action = onKeyEvent(
        action = event.action,
        keyCode = event.keyCode,
        repeatCount = event.repeatCount,
        downTime = event.downTime,
        eventTime = event.eventTime,
        canceled = event.isCanceled,
        longPressEnabled = longPressEnabled,
    )

    fun onKeyEvent(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        downTime: Long,
        eventTime: Long,
        canceled: Boolean,
        longPressEnabled: Boolean,
    ): Action {
        if (action == KeyEvent.ACTION_UP) {
            if (swallowUpKeyCode == keyCode) {
                swallowUpKeyCode = KeyEvent.KEYCODE_UNKNOWN
                if (activeKeyCode == keyCode) clearActive()
                return Action.None
            }
            if (activeKeyCode != keyCode) {
                // 孤立 UP：直接丢弃，绝不触发翻页或跳章
                return Action.None
            }
            val savedDownEventTime = downEventTime
            val savedDownKeyEventDownTime = downKeyEventDownTime
            val alreadyFired = longPressFired
            clearActive()

            if (canceled || alreadyFired || !longPressEnabled) {
                return Action.None
            }
            val heldMs = if (
                downTime > 0L &&
                eventTime >= downTime &&
                (savedDownKeyEventDownTime <= 0L || downTime == savedDownKeyEventDownTime)
            ) {
                eventTime - downTime
            } else {
                (eventTime - savedDownEventTime).coerceAtLeast(0L)
            }
            return if (heldMs >= LONG_PRESS_MS) {
                lastTriggerEventTime = eventTime
                Action.LongPress(keyCode)
            } else if (canTrigger(eventTime, SHORT_TAP_DEBOUNCE_MS)) {
                lastTriggerEventTime = eventTime
                Action.ShortTap(keyCode)
            } else {
                Action.None
            }
        }

        if (action != KeyEvent.ACTION_DOWN) {
            return Action.None
        }

        if (swallowUpKeyCode == keyCode) {
            swallowUpKeyCode = KeyEvent.KEYCODE_UNKNOWN
        }

        val isContinuation = (activeKeyCode == keyCode) && (
            (repeatCount > 0 && (downKeyEventDownTime <= 0L || downTime == downKeyEventDownTime)) ||
                (repeatCount == 0 && (eventTime - lastDownEventTime) in 0L..REPEAT_CONTINUATION_MAX_GAP_MS)
            )

        if (!isContinuation) {
            activeKeyCode = keyCode
            downEventTime = eventTime
            downKeyEventDownTime = downTime
            lastDownEventTime = eventTime
            downPackets = 1
            longPressFired = false

            if (!longPressEnabled) {
                return if (canTrigger(eventTime, SHORT_TAP_DEBOUNCE_MS)) {
                    lastTriggerEventTime = eventTime
                    Action.ShortTap(keyCode)
                } else {
                    Action.None
                }
            }
            return Action.None
        }

        lastDownEventTime = eventTime
        downPackets++

        if (!longPressEnabled) {
            return if (repeatCount > 0 && canTrigger(eventTime, FAST_REPEAT_INTERVAL_MS)) {
                lastTriggerEventTime = eventTime
                Action.RepeatStep(keyCode)
            } else {
                Action.None
            }
        }

        if (!longPressFired && downPackets >= LONG_PRESS_MIN_REPEATS && (eventTime - downEventTime) >= LONG_PRESS_MS) {
            longPressFired = true
            lastTriggerEventTime = eventTime
            return Action.LongPress(keyCode)
        }
        return Action.None
    }

    private fun clearActive() {
        activeKeyCode = KeyEvent.KEYCODE_UNKNOWN
        downEventTime = 0L
        downKeyEventDownTime = 0L
        lastDownEventTime = 0L
        downPackets = 0
        longPressFired = false
    }

    private fun canTrigger(eventTime: Long, minGapMs: Long): Boolean =
        lastTriggerEventTime == 0L || eventTime < lastTriggerEventTime || (eventTime - lastTriggerEventTime) >= minGapMs
}
