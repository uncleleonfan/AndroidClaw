package com.androidclaw.agent.core.port

/** 免配置目标 App 解析与自动启动端口（纯领域类型，Android 实现位于 :execution）。 */

data class AppCandidate(
    val appName: String,
    val packageName: String,
    val confidence: Float = 1f,
)

enum class MatchSource { EXACT_NAME, ALIAS, PINYIN, FUZZY, CONTEXT, MODEL }

data class ResolutionContext(
    val recentAppNames: List<String> = emptyList(),
    val installedPackages: List<String> = emptyList(),
)

sealed interface AppResolution {
    data class Resolved(
        val appName: String,
        val packageName: String,
        val confidence: Float,
        val matchedBy: MatchSource,
    ) : AppResolution

    data class Ambiguous(val candidates: List<AppCandidate>) : AppResolution

    data class NotInstalled(
        val appName: String,
        val suggestedPackage: String? = null,
    ) : AppResolution
}

enum class SetupAction { OPEN_ACCESSIBILITY_SETTINGS }

sealed interface AppLaunchResult {
    data class Ready(val appName: String, val packageName: String) : AppLaunchResult
    data class NeedsUserAction(val reason: String) : AppLaunchResult
    data class NeedsSetup(val reason: String, val setup: SetupAction) : AppLaunchResult
    data class Failed(val reason: String) : AppLaunchResult
}

interface AppResolverPort {
    suspend fun resolve(utterance: String, context: ResolutionContext = ResolutionContext()): AppResolution
}

interface AppLauncherPort {
    suspend fun launch(packageName: String): AppLaunchResult
}
