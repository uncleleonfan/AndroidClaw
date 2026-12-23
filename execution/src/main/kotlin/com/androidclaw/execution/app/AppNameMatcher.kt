package com.androidclaw.execution.app

import com.androidclaw.agent.core.port.AppCandidate
import com.androidclaw.agent.core.port.AppResolution
import com.androidclaw.agent.core.port.MatchSource

data class InstalledApp(val name: String, val packageName: String)

/**
 * 免配置应用名称匹配（纯 Kotlin，可 JVM 单测）。
 * 规则：内置别名精确/包含匹配优先，其次已安装应用名精确/包含匹配，最后对话上下文加权。
 * 同名不同词长时只保留最长命中，避免「美团外卖」被误判为「美团」。
 * ASCII 关键词按词边界匹配，避免 "red"/"mt" 等短词误命中普通英文单词。
 */
class AppNameMatcher(
    private val aliases: List<AppAlias> = BuiltinAppAliases.entries,
) {
    fun resolve(
        utterance: String,
        installed: List<InstalledApp>,
        recentAppNames: List<String> = emptyList(),
    ): AppResolution {
        if (utterance.isBlank()) {
            return AppResolution.Ambiguous(emptyList())
        }
        val installedByPackage = installed.associateBy { it.packageName }
        val hits = mutableListOf<Hit>()
        var notInstalled: AppResolution.NotInstalled? = null

        // 1. 内置别名
        for (alias in aliases) {
            val keyword = alias.keywords
                .filter { key -> isEligibleKeyword(key) }
                .mapNotNull { key -> findLongest(utterance, key) }
                .maxByOrNull { it.length }
                ?: continue
            val candidate = alias.candidatePackages.firstNotNullOfOrNull { installedByPackage[it] }
                ?: installed.firstOrNull { it.name.equals(alias.name, ignoreCase = true) }
            if (candidate != null) {
                hits += Hit(
                    appName = candidate.name,
                    packageName = candidate.packageName,
                    keywordLength = keyword.length,
                    confidence = if (alias.keywords.any { it.equals(keyword, true) }) 0.98f else 0.85f,
                    source = MatchSource.ALIAS,
                )
            } else if (notInstalled == null && keyword.length >= 2) {
                // 记录未安装候选，但先让已安装应用名参与匹配，避免误报未安装。
                notInstalled = AppResolution.NotInstalled(alias.name, alias.packageName)
            }
        }

        // 2. 已安装应用名（覆盖内置别名表以外的应用）
        for (app in installed) {
            val keyword = findLongest(utterance, app.name) ?: continue
            hits += Hit(
                appName = app.name,
                packageName = app.packageName,
                keywordLength = keyword.length,
                confidence = if (app.name.equals(keyword, true)) 0.99f else 0.8f,
                source = MatchSource.EXACT_NAME,
            )
        }

        if (hits.isEmpty()) {
            // 话语未指明任何 App（如「order a cup of coffee」）：不猜测目标，返回本机可选应用供对话澄清。
            return notInstalled ?: AppResolution.Ambiguous(fallbackCandidates(installed))
        }

        val maxLength = hits.maxOf { it.keywordLength }
        var finalists = hits.filter { it.keywordLength == maxLength }
            .distinctBy { it.packageName }
        if (finalists.size > 1) {
            val contextBoosted = finalists.filter { it.appName in recentAppNames }
            if (contextBoosted.size == 1) {
                finalists = contextBoosted.map { it.copy(source = MatchSource.CONTEXT, confidence = 0.9f) }
            }
        }
        val sorted = finalists.sortedByDescending { it.confidence }
        return when {
            sorted.size == 1 -> {
                val top = sorted.first()
                AppResolution.Resolved(
                    appName = top.appName,
                    packageName = top.packageName,
                    confidence = top.confidence,
                    matchedBy = top.source,
                )
            }
            else -> AppResolution.Ambiguous(
                sorted.take(MAX_CANDIDATES).map { AppCandidate(it.appName, it.packageName, it.confidence) },
            )
        }
    }

    private fun isEligibleKeyword(key: String): Boolean =
        key.length >= 2 || isAscii(key)

    /** ASCII 关键词要求词边界，中文关键词按子串包含。 */
    private fun findLongest(utterance: String, key: String): String? {
        if (key.isBlank()) return null
        val lowerText = utterance.lowercase()
        val lowerKey = key.lowercase()
        if (!isAscii(key)) {
            val index = lowerText.indexOf(lowerKey)
            return if (index < 0) null else utterance.substring(index, index + key.length)
        }
        val regex = Regex("(?<![a-z0-9])${Regex.escape(lowerKey)}(?![a-z0-9])")
        val match = regex.find(lowerText) ?: return null
        return utterance.substring(match.range.first, match.range.last + 1)
    }

    private fun isAscii(value: String): Boolean =
        value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }

    /** 未命中任何关键词时给出可选应用：优先本机已安装的内置别名应用，再补充其他已安装应用。 */
    private fun fallbackCandidates(installed: List<InstalledApp>): List<AppCandidate> {
        if (installed.isEmpty()) return emptyList()
        val installedByPackage = installed.associateBy { it.packageName }
        val preferred = aliases.mapNotNull { alias ->
            alias.candidatePackages.firstNotNullOfOrNull { installedByPackage[it] }
                ?: installed.firstOrNull { it.name.equals(alias.name, ignoreCase = true) }
        }
        return (preferred + installed)
            .distinctBy { it.packageName }
            .take(MAX_CLARIFICATION_CANDIDATES)
            .map { AppCandidate(it.name, it.packageName, 0.5f) }
    }

    private data class Hit(
        val appName: String,
        val packageName: String,
        val keywordLength: Int,
        val confidence: Float,
        val source: MatchSource,
    )

    private companion object {
        const val MAX_CANDIDATES = 4
        const val MAX_CLARIFICATION_CANDIDATES = 6
    }
}
