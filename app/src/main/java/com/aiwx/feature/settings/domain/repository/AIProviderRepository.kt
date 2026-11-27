package com.aiwx.feature.settings.domain.repository

import com.aiwx.feature.settings.domain.model.AIProviderConfig
import kotlinx.coroutines.flow.Flow

interface AIProviderRepository {
    fun getAllProviders(): Flow<List<AIProviderConfig>>
    suspend fun getProviderById(id: String): AIProviderConfig?
    suspend fun saveProvider(provider: AIProviderConfig)
    suspend fun deleteProvider(id: String)

    /** 批量删除（列表多选批量操作）。 */
    suspend fun deleteProviders(ids: Collection<String>)

    /** 从多 Key 列表里移除一个 Key（用完即删）；Key 不存在时无操作。 */
    suspend fun removeApiKey(id: String, key: String)

    suspend fun setSelectedModel(id: String, model: String)
    suspend fun updateModels(id: String, models: List<String>)
    suspend fun setProviderEnabled(id: String, isEnabled: Boolean)

    /** 批量启用 / 停用（列表多选批量操作）。 */
    suspend fun setProvidersEnabled(ids: Collection<String>, isEnabled: Boolean)

    /** 按传入顺序重排提供商（重分配 sortOrder 并整体保存）。 */
    suspend fun reorderProviders(providers: List<AIProviderConfig>)
}
