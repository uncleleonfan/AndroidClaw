package com.androidclaw.execution.app

import com.androidclaw.agent.core.port.AppResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNameMatcherTest {
    private val matcher = AppNameMatcher()
    private val installed = listOf(
        InstalledApp("美团", "com.sankuai.meituan"),
        InstalledApp("美团外卖", "com.sankuai.meituan.takeout"),
        InstalledApp("瑞幸咖啡", "com.luckincoffee"),
        InstalledApp("星巴克", "com.starbucks.cn"),
        InstalledApp("微信", "com.tencent.mm"),
        InstalledApp("自定义记账App", "com.example.ledger"),
    )

    @Test
    fun resolvesMeituanFromCoffeeUtterance() {
        val result = matcher.resolve("帮我在美团点一杯咖啡", installed)
        assertTrue(result is AppResolution.Resolved)
        assertEquals("com.sankuai.meituan", (result as AppResolution.Resolved).packageName)
    }

    @Test
    fun longestAliasWinsBetweenMeituanAndTakeout() {
        val result = matcher.resolve("打开美团外卖", installed)
        assertTrue(result is AppResolution.Resolved)
        assertEquals("com.sankuai.meituan.takeout", (result as AppResolution.Resolved).packageName)
    }

    @Test
    fun brandAliasResolvesEvenWithoutExactName() {
        val result = matcher.resolve("点杯小蓝杯", installed)
        assertTrue(result is AppResolution.Resolved)
        assertEquals("com.luckincoffee", (result as AppResolution.Resolved).packageName)
    }

    @Test
    fun missingAppNameReturnsAmbiguousWithInstalledCandidates() {
        val result = matcher.resolve("order a cup of coffee", installed)
        assertTrue(result is AppResolution.Ambiguous)
        val names = (result as AppResolution.Ambiguous).candidates.map { it.appName }
        assertTrue(names.isNotEmpty())
        assertTrue(names.contains("美团"))
    }

    @Test
    fun blankUtteranceKeepsEmptyCandidates() {
        val result = matcher.resolve("  ", installed)
        assertTrue(result is AppResolution.Ambiguous)
        assertTrue((result as AppResolution.Ambiguous).candidates.isEmpty())
    }

    @Test
    fun notInstalledBrandReturnsNotInstalled() {
        val result = matcher.resolve("帮我在抖音搜一下咖啡", installed.filter { it.packageName != "com.ss.android.ugc.aweme" })
        assertTrue(result is AppResolution.NotInstalled)
        assertEquals("抖音", (result as AppResolution.NotInstalled).appName)
    }

    @Test
    fun englishClockPromptResolvesSystemClockAcrossRoms() {
        val result = matcher.resolve(
            "open clock app and set clock to 6am",
            installed + InstalledApp("Clock", "com.android.deskclock"),
        )
        assertTrue(result is AppResolution.Resolved)
        assertEquals("com.android.deskclock", (result as AppResolution.Resolved).packageName)
    }

    @Test
    fun shortAsciiAliasDoesNotMatchInsideEnglishWords() {
        val withOnlyReddit = listOf(InstalledApp("Reddit", "com.reddit.frontpage"))
        val result = matcher.resolve("open the reddit app", withOnlyReddit)
        assertTrue(result is AppResolution.Resolved)
        assertEquals("com.reddit.frontpage", (result as AppResolution.Resolved).packageName)
    }

    @Test
    fun installedAppOutsideAliasTableStillResolves() {
        val result = matcher.resolve("打开自定义记账App", installed)
        assertTrue(result is AppResolution.Resolved)
        assertEquals("com.example.ledger", (result as AppResolution.Resolved).packageName)
    }
}
