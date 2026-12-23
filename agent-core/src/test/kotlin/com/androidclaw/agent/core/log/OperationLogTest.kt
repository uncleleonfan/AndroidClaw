package com.androidclaw.agent.core.log

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OperationLogTest {

    @Before
    fun setUp() {
        OperationLog.clear()
    }

    @After
    fun tearDown() {
        OperationLog.clear()
    }

    @Test
    fun recordsEntriesInOrderWithCategoryAndDetail() {
        OperationLog.a11y("读取界面", detail = "元素=5")
        OperationLog.model("模型返回", detail = "{\"action\":\"click\"}", level = OperationLogLevel.SUCCESS)
        OperationLog.task("任务完成", level = OperationLogLevel.SUCCESS)

        val entries = OperationLog.snapshot()
        assertEquals(3, entries.size)
        assertEquals(OperationLogCategory.A11Y, entries[0].category)
        assertEquals("读取界面", entries[0].title)
        assertEquals("元素=5", entries[0].detail)
        assertEquals(OperationLogCategory.MODEL, entries[1].category)
        assertEquals(OperationLogLevel.SUCCESS, entries[1].level)
        assertEquals(OperationLogCategory.TASK, entries[2].category)
        assertTrue(entries[0].id < entries[1].id && entries[1].id < entries[2].id)
        assertEquals(entries, OperationLog.entries.value)
    }

    @Test
    fun keepsOnlyLatestEntriesWhenCapacityExceeded() {
        val total = OperationLog.DEFAULT_MAX_ENTRIES + 5
        repeat(total) { index ->
            OperationLog.system("entry-$index")
        }

        val entries = OperationLog.snapshot()
        assertEquals(OperationLog.DEFAULT_MAX_ENTRIES, entries.size)
        assertEquals("entry-5", entries.first().title)
        assertEquals("entry-${total - 1}", entries.last().title)
    }

    @Test
    fun sanitizesSecretsAndTruncatesLongDetail() {
        OperationLog.model(
            title = "模型返回 Bearer secret-token-123",
            detail = "Authorization: Bearer abc.def.ghi\napi_key=sk-test-secret-1234567890\n" +
                "{\"api_key\":\"plain-secret-value\"}\n" + "x".repeat(5_000),
        )

        val entry = OperationLog.snapshot().single()
        assertFalse(entry.title.contains("secret-token-123"))
        assertFalse(entry.detail!!.contains("abc.def.ghi"))
        assertFalse(entry.detail!!.contains("sk-test-secret-1234567890"))
        assertFalse(entry.detail!!.contains("plain-secret-value"))
        assertTrue(entry.detail!!.contains("Bearer ***"))
        assertTrue(entry.detail!!.contains("***"))
        assertTrue(entry.detail!!.contains("截断"))
        assertTrue(entry.detail!!.length <= 4_000 + 32)
    }

    @Test
    fun formatPrintsReadableLinesAndClearEmpties() {
        OperationLog.a11y("无障碍手势成功：Click", detail = "动作：Click(ref=n1)")
        val text = OperationLog.format()

        assertTrue(text.contains("[无障碍][信息] 无障碍手势成功：Click"))
        assertTrue(text.contains("动作：Click(ref=n1)"))

        OperationLog.clear()
        assertTrue(OperationLog.snapshot().isEmpty())
        assertTrue(OperationLog.entries.value.isEmpty())
    }
}
