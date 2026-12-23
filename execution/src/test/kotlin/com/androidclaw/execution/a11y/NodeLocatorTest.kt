package com.androidclaw.execution.a11y

import com.androidclaw.execution.api.Bounds
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeLocatorTest {
    private val locator = NodeLocator()
    private val nodes = listOf(
        UiNode(
            ref = "n1", text = "搜索", viewId = "com.tencent.mm:id/search_bar",
            className = "Button", bounds = Bounds(0, 0, 100, 50), clickable = true,
        ),
        UiNode(
            ref = "n2", contentDesc = "发送消息", viewId = "com.tencent.mm:id/send",
            className = "Button", bounds = Bounds(900, 1400, 1000, 1460), clickable = true,
        ),
        UiNode(
            ref = "n3", text = "张三", className = "TextView",
            bounds = Bounds(0, 200, 200, 240),
        ),
    )

    @Test
    fun locatesByRef() {
        val result = locator.locate(Target.ByRef("n2"), nodes) as LocateResult.Found
        assertEquals("n2", result.node.ref)
    }

    @Test
    fun locatesByViewIdIncludingSuffix() {
        val result = locator.locate(Target.ByViewId("search_bar"), nodes) as LocateResult.Found
        assertEquals("n1", result.node.ref)
    }

    @Test
    fun exactTextWinsOverContains() {
        val result = locator.locate(Target.ByText("发送"), nodes) as LocateResult.Found
        assertEquals("n2", result.node.ref)
    }

    @Test
    fun locatesByRegex() {
        val result = locator.locate(Target.ByText("^张.*$", regex = true), nodes) as LocateResult.Found
        assertEquals("n3", result.node.ref)
    }

    @Test
    fun locatesByFuzzyText() {
        val result = locator.locate(Target.ByText("搜索联系人"), nodes) as LocateResult.Found
        assertEquals("n1", result.node.ref)
    }

    @Test
    fun locatesByCoordsPreferringSmallestNode() {
        val result = locator.locate(Target.ByCoords(40, 20), nodes) as LocateResult.Found
        assertEquals("n1", result.node.ref)
    }

    @Test
    fun returnsNotFoundWhenNothingMatches() {
        assertTrue(locator.locate(Target.ByRef("n99"), nodes) is LocateResult.NotFound)
        assertTrue(locator.locate(Target.ByText("不存在的按钮"), nodes) is LocateResult.NotFound)
    }
}
