package com.androidclaw.execution.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopDetectorTest {
    private val detector = LoopDetector(window = 3)

    @Test
    fun detectsUnchangedScreen() {
        val samples = List(3) { LoopDetector.Sample("same-hash", "click:n1") }
        val verdict = detector.evaluate(samples)

        assertTrue(verdict.repeated)
        assertTrue(verdict.reason.contains("无变化"))
    }

    @Test
    fun detectsRepeatedAction() {
        val samples = listOf(
            LoopDetector.Sample("h1", "click:n1"),
            LoopDetector.Sample("h2", "click:n1"),
            LoopDetector.Sample("h3", "click:n1"),
        )
        assertTrue(detector.evaluate(samples).repeated)
    }

    @Test
    fun acceptsNormalProgress() {
        val samples = listOf(
            LoopDetector.Sample("h1", "click:n1"),
            LoopDetector.Sample("h2", "input:n2"),
            LoopDetector.Sample("h3", "click:n3"),
        )
        assertFalse(detector.evaluate(samples).repeated)
    }

    @Test
    fun doesNotJudgeBeforeWindowIsFull() {
        assertFalse(detector.evaluate(listOf(LoopDetector.Sample("h1", "a"))).repeated)
        assertFalse(detector.evaluate(emptyList()).repeated)
    }
}
