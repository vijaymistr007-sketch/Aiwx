package com.aiwx.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import com.aiwx.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

private val Context.videoGenModelDataStore by preferencesDataStore(
    name = "video_gen_model_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化「视频模型」选择（providerId + model 两字符串）。
 *
 * 视频生成（generateVideo）必须使用支持视频输出的模型（如 OpenAI 兼容的 sora 系列、
 * Gemini 的 Veo），不跟随当前聊天模型。未配置时视频工具返回带设置指引的错误提示。
 * DataStore 用法与 [ImageGenModelSettingsRepository] 一致。
 */
@Singleton
class VideoGenModelSettingsRepository @Inject constructor(
    @ApplicationContext context: Context
) : ModelSelectionSettingsRepository(
    context.videoGenModelDataStore, "video_gen_provider_id", "video_gen_model"
) {

    /** 写入视频专用模型（设空字符串即等同 [clear]）。 */
    suspend fun setVideoGenModel(providerId: String, model: String) = setSelection(providerId, model)

    /** 清空配置——视频模型回到未配置状态。 */
    suspend fun clear() = clearSelection()

    /** 读取一次当前视频专用 providerId（冷读用）。 */
    suspend fun getVideoGenProviderId(): String = readProviderId()

    /** 读取一次当前视频专用 model（冷读用）。 */
    suspend fun getVideoGenModel(): String = readModel()
}
