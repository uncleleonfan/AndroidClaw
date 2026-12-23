package com.androidclaw.execution.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
import com.androidclaw.agent.core.port.AppResolution
import com.androidclaw.agent.core.port.AppResolverPort
import com.androidclaw.agent.core.port.ResolutionContext

/** 基于本机已安装可启动应用构建索引，配合内置别名做零配置目标 App 解析。 */
class AndroidAppResolver(
    private val context: Context,
    private val matcher: AppNameMatcher = AppNameMatcher(),
) : AppResolverPort {
    private val packageManager: PackageManager = context.packageManager
    private var cachedApps: List<InstalledApp>? = null

    override suspend fun resolve(
        utterance: String,
        context: ResolutionContext,
    ): AppResolution {
        val result = matcher.resolve(utterance, installedApps(), context.recentAppNames)
        val (title, detail, level) = when (result) {
            is AppResolution.Resolved -> Triple(
                "应用解析成功：${result.appName}",
                "原文：$utterance\n包名：${result.packageName}, 置信度=${result.confidence}, 匹配方式=${result.matchedBy}",
                OperationLogLevel.SUCCESS,
            )

            is AppResolution.Ambiguous -> Triple(
                "应用解析存在歧义",
                "原文：$utterance\n候选：${result.candidates.joinToString("、") { "${it.appName}(${it.packageName}, ${it.confidence})" }.ifBlank { "无" }}",
                OperationLogLevel.WARN,
            )

            is AppResolution.NotInstalled -> Triple(
                "未找到目标应用：${result.appName}",
                "原文：$utterance" + (result.suggestedPackage?.let { "\n建议包名：$it" } ?: ""),
                OperationLogLevel.WARN,
            )
        }
        OperationLog.task(title, detail = detail, level = level)
        return result
    }

    fun installedApps(): List<InstalledApp> = cachedApps ?: loadInstalledApps().also { cachedApps = it }

    fun invalidateCache() {
        cachedApps = null
    }

    private fun loadInstalledApps(): List<InstalledApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = packageManager.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()
        return resolveInfos.mapNotNull { info ->
            val packageName = info.activityInfo.packageName
            if (!seen.add(packageName)) return@mapNotNull null
            val label = runCatching { info.loadLabel(packageManager)?.toString() }.getOrNull()
                ?: packageName.substringAfterLast('.')
            InstalledApp(name = label, packageName = packageName)
        }
    }
}
