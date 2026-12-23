package com.androidclaw.core.data.repository

import android.content.Context
import com.androidclaw.agent.core.model.ModelConfig
import com.androidclaw.agent.core.model.ModelConfigForm
import com.androidclaw.agent.core.model.ModelConfigView
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelProviderKind
import com.androidclaw.agent.core.port.ModelConfigStore
import com.androidclaw.core.data.security.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/**
 * 模型配置存储：非敏感字段保存在独立 SharedPreferences 中，API Key 仅以 Keystore 加密密文落盘，
 * 且只在 Data 层解密后交给网关。View/Form 均不携带已保存密钥。
 */
class SharedPrefsModelConfigStore(
    context: Context,
    private val secureStore: SecureStore,
) : ModelConfigStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val viewState = MutableStateFlow(readView())

    override fun observeConfigView(): Flow<ModelConfigView> = viewState

    override suspend fun getConfigView(): ModelConfigView = viewState.value

    override suspend fun getConfig(): ModelConfig? = withContext(Dispatchers.IO) {
        if (!prefs.contains(KEY_PROVIDER) && !prefs.contains(KEY_API_KEY_CIPHER)) return@withContext null
        val view = readView()
        val apiKey = prefs.getString(KEY_API_KEY_CIPHER, null)
            ?.let { secureStore.decrypt(it) }
            .orEmpty()
        ModelConfig(
            provider = view.provider,
            displayName = view.displayName,
            baseUrl = view.baseUrl,
            apiKey = apiKey,
            chatModelId = view.chatModelId,
            summaryModelId = view.summaryModelId,
            supportsVision = view.supportsVision,
            contextWindow = ModelReadiness.DEFAULT_CONTEXT_WINDOW,
            maxOutputTokens = ModelReadiness.DEFAULT_MAX_OUTPUT_TOKENS,
        )
    }

    override suspend fun saveConfig(form: ModelConfigForm): Boolean = withContext(Dispatchers.IO) {
        val newKey = form.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val existingCipher = prefs.getString(KEY_API_KEY_CIPHER, null)
        val existingKey = existingCipher?.let { secureStore.decrypt(it) }.orEmpty()
        if (newKey == null && existingKey.isBlank()) return@withContext false
        val cipher = if (newKey != null) {
            secureStore.encrypt(newKey)
        } else {
            requireNotNull(existingCipher)
        }
        val ok = prefs.edit()
            .putString(KEY_PROVIDER, form.provider.name)
            .putString(KEY_DISPLAY_NAME, form.displayName.trim())
            .putString(KEY_BASE_URL, form.baseUrl.trim())
            .putString(KEY_CHAT_MODEL, form.chatModelId.trim())
            .putString(KEY_SUMMARY_MODEL, form.summaryModelId?.trim()?.takeIf { it.isNotEmpty() })
            .putBoolean(KEY_SUPPORTS_VISION, form.supportsVision)
            .putString(KEY_API_KEY_CIPHER, cipher)
            .commit()
        if (ok) viewState.value = readView()
        ok
    }

    override suspend fun clearConfig() = withContext(Dispatchers.IO) {
        prefs.edit().clear().commit()
        viewState.value = readView()
    }

    private fun readView(): ModelConfigView {
        val provider = prefs.getString(KEY_PROVIDER, null)
            ?.let { runCatching { ModelProviderKind.valueOf(it) }.getOrNull() }
            ?: ModelProviderKind.DEEPSEEK
        val hasApiKey = !prefs.getString(KEY_API_KEY_CIPHER, null).isNullOrBlank()
        val chatModelId = prefs.getString(KEY_CHAT_MODEL, null).orEmpty()
        val baseUrl = prefs.getString(KEY_BASE_URL, null).orEmpty()
        return ModelConfigView(
            configured = hasApiKey && chatModelId.isNotBlank() && baseUrl.isNotBlank(),
            provider = provider,
            displayName = prefs.getString(KEY_DISPLAY_NAME, null).orEmpty(),
            baseUrl = baseUrl,
            chatModelId = chatModelId,
            summaryModelId = prefs.getString(KEY_SUMMARY_MODEL, null),
            supportsVision = prefs.getBoolean(KEY_SUPPORTS_VISION, false),
            hasApiKey = hasApiKey,
        )
    }

    companion object {
        const val PREFS_NAME = "model_config"

        private const val KEY_PROVIDER = "provider"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_CHAT_MODEL = "chat_model_id"
        private const val KEY_SUMMARY_MODEL = "summary_model_id"
        private const val KEY_SUPPORTS_VISION = "supports_vision"
        private const val KEY_API_KEY_CIPHER = "api_key_cipher"
    }
}
