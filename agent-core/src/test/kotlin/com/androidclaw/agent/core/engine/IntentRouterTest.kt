package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.SessionId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentRouterTest {
    private val router = IntentRouter(knownAppNames = listOf("美团", "瑞幸咖啡", "星巴克"))

    @Test
    fun conversationalAppRequestRoutesToAppTask() = runBlocking {
        val routed = router.route("帮我在美团点一杯咖啡", activeRun = null)
        assertTrue(routed is RoutedIntent.AppTask)
        assertEquals("美团", (routed as RoutedIntent.AppTask).appHint)
    }

    @Test
    fun englishActionRequestRoutesToAppTask() = runBlocking {
        val router = IntentRouter(knownAppNames = listOf("clock", "alarm", "meituan"))
        val routed = router.route("open clock app and set clock to 6am", activeRun = null)
        assertTrue(routed is RoutedIntent.AppTask)
        assertEquals("clock", (routed as RoutedIntent.AppTask).appHint)
    }

    @Test
    fun englishControlCommandWhileDeviceTaskRunning() = runBlocking {
        val active = ActiveRunView(SessionId("s1"), isDeviceTask = true)
        assertEquals(RoutedIntent.Control(ControlCommand.STOP), router.route("stop", active))
    }

    @Test
    fun plainChatStaysChatEvenWithControlWords() = runBlocking {
        assertEquals(RoutedIntent.Chat("继续"), router.route("继续", activeRun = null))
        assertEquals(
            RoutedIntent.Chat("美团是什么公司？"),
            router.route("美团是什么公司？", activeRun = null),
        )
    }

    @Test
    fun controlCommandWhileDeviceTaskRunning() = runBlocking {
        val active = ActiveRunView(SessionId("s1"), isDeviceTask = true)
        assertEquals(RoutedIntent.Control(ControlCommand.STOP), router.route("停", active))
        assertEquals(RoutedIntent.Control(ControlCommand.TAKE_OVER), router.route("我来操作", active))
        assertEquals(RoutedIntent.Control(ControlCommand.STOP), router.route("换个说法", active))
    }

    @Test
    fun suspendedTaskResumesWithUserAnswer() = runBlocking {
        val active = ActiveRunView(SessionId("s1"), awaitingUser = true, isDeviceTask = true)
        assertEquals(RoutedIntent.ResumeSuspended("美团"), router.route("美团", active))
        assertEquals(RoutedIntent.ResumeSuspended("继续"), router.route("继续", active))
        assertEquals(RoutedIntent.Control(ControlCommand.STOP), router.route("取消", active))
    }
}
