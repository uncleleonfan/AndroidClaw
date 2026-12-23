package com.androidclaw.execution.core

/** 纯函数：根据界面哈希与动作签名判断是否陷入循环。 */
class LoopDetector(
    private val window: Int = 3,
) {
    data class Sample(val treeHash: String, val actionSignature: String)
    data class Verdict(val repeated: Boolean, val reason: String)

    fun evaluate(samples: List<Sample>): Verdict {
        if (samples.size < window) return Verdict(false, "")
        val tail = samples.takeLast(window)

        if (tail.all { it.treeHash == tail.first().treeHash }) {
            return Verdict(true, "连续 ${window} 步界面无变化")
        }
        if (tail.all { it.actionSignature == tail.first().actionSignature }) {
            return Verdict(true, "连续 ${window} 步动作重复")
        }
        return Verdict(false, "")
    }
}
