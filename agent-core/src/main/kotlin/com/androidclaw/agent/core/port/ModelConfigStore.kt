package com.androidclaw.agent.core.port

import com.androidclaw.agent.core.model.ModelConfig
import com.androidclaw.agent.core.model.ModelConfigForm
import com.androidclaw.agent.core.model.ModelConfigView
import kotlinx.coroutines.flow.Flow

/**
 * 模型配置端口。实现方负责 API Key 的静态加密存储；
 * getConfig 返回含密钥的完整配置，仅供 providers 网关与设置保存逻辑使用。
 */
interface ModelConfigStore {
    fun observeConfigView(): Flow<ModelConfigView>
    suspend fun getConfigView(): ModelConfigView
    suspend fun getConfig(): ModelConfig?

    /** apiKey 为空时保留已保存密钥；首次配置缺少密钥返回 false。 */
    suspend fun saveConfig(form: ModelConfigForm): Boolean
    suspend fun clearConfig()
}
