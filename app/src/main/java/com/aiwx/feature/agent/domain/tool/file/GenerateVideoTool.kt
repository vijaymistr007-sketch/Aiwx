package com.aiwx.feature.agent.domain.tool.file

import com.aiwx.core.util.AILogger
import com.aiwx.core.util.FileLogger
import com.aiwx.feature.agent.domain.model.AgentContext
import com.aiwx.feature.agent.domain.provider.enrichWithHttpErrorBody
import com.aiwx.feature.agent.domain.provider.isKeySwitchFailure
import com.aiwx.feature.agent.domain.provider.joinUrl
import com.aiwx.feature.agent.domain.provider.resolveCustomHeaders
import com.aiwx.feature.agent.domain.tool.AbstractContextualTool
import com.aiwx.feature.agent.domain.tool.ParameterType
import com.aiwx.feature.agent.domain.tool.ToolCapability
import com.aiwx.feature.agent.domain.tool.ToolParameter
import com.aiwx.feature.agent.domain.tool.ToolPermissionPolicy
import com.aiwx.feature.agent.domain.tool.ToolResult
import com.aiwx.feature.settings.data.repository.ProviderKeyRotator
import com.aiwx.feature.settings.data.repository.VideoGenModelSettingsRepository
import com.aiwx.feature.settings.domain.model.AIProviderConfig
import com.aiwx.feature.settings.domain.model.ProviderType
import com.aiwx.feature.settings.domain.repository.AIProviderRepository
import com.aiwx.feature.workspace.domain.FileAccessProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * 视频生成工具：按提示词生成视频并落盘。
 *
 * 使用「设置 → 默认模型 → 视频模型」配置的 provider + 模型；未配置时返回带设置指引的错误。
 * 两条通道：
 * - OpenAI 兼容：`POST /v1/videos` 建任务 → 轮询 `GET /v1/videos/{id}` → `GET /v1/videos/{id}/content` 下载；
 * - Gemini / Veo：`POST /v1beta/models/{model}:predictLongRunning` → 轮询 operation → 下载返回的 uri。
 *
 * 视频体积大，默认落盘到 `~/.aicode/generated-videos/`，不内联进聊天消息。
 */
class GenerateVideoTool @Inject constructor(
    private val fileAccess: FileAccessProvider,
    private val videoGenModelSettingsRepository: VideoGenModelSettingsRepository,
    private val aiProviderRepository: AIProviderRepository,
    private val httpClient: OkHttpClient,
    private val keyRotator: ProviderKeyRotator
) : AbstractContextualTool() {

    override val name = "generateVideo"
    override val description = "根据文本描述生成视频并保存为工作区文件。支持指定尺寸与时长，可选通过 output_path 指定保存路径。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.NETWORK_WRITE, ToolCapability.WRITE_WORKSPACE)
    override val parameters = mapOf(
        "prompt" to ToolParameter(
            name = "prompt",
            type = ParameterType.STRING,
            description = "视频内容的详细描述（主体、动作、镜头、风格、光线、氛围等）。",
            required = true
        ),
        "size" to ToolParameter(
            name = "size",
            type = ParameterType.STRING,
            description = "视频分辨率，如 1280x720、720x1280。不传由模型决定。",
            required = false
        ),
        "seconds" to ToolParameter(
            name = "seconds",
            type = ParameterType.STRING,
            description = "视频时长（秒），常见 4 或 8。不传由模型决定。",
            required = false
        ),
        "output_path" to ToolParameter(
            name = "output_path",
            type = ParameterType.STRING,
            description = "保存路径（工作区相对路径或绝对路径）。不传则保存到 ~/.aicode/generated-videos/。",
            required = false
        )
    )

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult = withContext(Dispatchers.IO) {
        val prompt = args["prompt"]?.let { (it as? JsonPrimitive)?.content }?.trim().orEmpty()
        if (prompt.isEmpty()) {
            return@withContext ToolResult.Error("缺少必需参数：prompt", "MISSING_PROMPT")
        }
        val size = args["size"]?.let { (it as? JsonPrimitive)?.content }?.trim()?.ifBlank { null }
        val seconds = args["seconds"]?.let { (it as? JsonPrimitive)?.content }?.trim()?.ifBlank { null }
        val outputPath = args["output_path"]?.let { (it as? JsonPrimitive)?.content }?.trim()?.ifBlank { null }

        var lastProviderId = ""
        var activeApiKey = ""
        var deleteKeyAfterSwitch = false
        return@withContext try {
            val provider = resolveVideoGenProvider()
            lastProviderId = provider.id
            deleteKeyAfterSwitch = provider.deleteKeyAfterSwitch
            activeApiKey = keyRotator.activeKey(provider, context.sessionId) ?: provider.firstUsableApiKey
            if (activeApiKey.isBlank()) {
                return@withContext ToolResult.Error("「${provider.name}」没有可用的 API Key", "NO_API_KEY")
            }
            FileLogger.i(TAG, "generateVideo provider=${provider.id} model=${provider.effectiveModel} prompt=$prompt")

            val bytes = if (provider.type == ProviderType.GEMINI) {
                generateViaGemini(provider, activeApiKey, prompt, size, seconds, context.sessionId)
            } else {
                generateViaOpenAi(provider, activeApiKey, prompt, size, seconds, context.sessionId)
            }
            if (bytes.isEmpty()) {
                return@withContext ToolResult.Error("视频接口返回空内容", "EMPTY_RESULT")
            }
            if (bytes.size.toLong() > MAX_VIDEO_BYTES) {
                return@withContext ToolResult.Error(
                    "视频体积 ${bytes.size / 1024 / 1024}MB 超过上限 ${MAX_VIDEO_BYTES / 1024 / 1024}MB",
                    "VIDEO_TOO_LARGE"
                )
            }

            val targetPath = outputPath ?: defaultOutputPath()
            fileAccess.writeBytes(targetPath, bytes, overwrite = true)
            val displayPath = fileAccess.toDisplayPath(targetPath)
            val localFile = fileAccess.copyToLocal(targetPath)
            val fileName = targetPath.substringAfterLast('/')

            ToolResult.Success(kotlinx.serialization.json.JsonObject(
                mapOf(
                    "status" to JsonPrimitive("generated"),
                    "path" to JsonPrimitive(displayPath),
                    "local_path" to JsonPrimitive(localFile.absolutePath),
                    "name" to JsonPrimitive(fileName),
                    "mime_type" to JsonPrimitive(MIME_MP4),
                    "size_bytes" to JsonPrimitive(bytes.size.toLong()),
                    "model" to JsonPrimitive(provider.effectiveModel),
                    "message" to JsonPrimitive("已生成视频并保存至 $displayPath")
                )
            ))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            if (activeApiKey.isNotEmpty() && enriched.isKeySwitchFailure()) {
                val switched = keyRotator.reportFailure(lastProviderId, context.sessionId, activeApiKey)
                if (switched != null && deleteKeyAfterSwitch) {
                    keyRotator.forgetKey(lastProviderId, activeApiKey)
                    runCatching { aiProviderRepository.removeApiKey(lastProviderId, activeApiKey) }
                        .onFailure { FileLogger.w(TAG, "用完即删：移除 Key 失败 provider=$lastProviderId", it) }
                }
            }
            FileLogger.e(TAG, "generateVideo 失败", enriched)
            AILogger.logError(context.sessionId, lastProviderId, enriched, 0)
            ToolResult.Error(enriched.message ?: "视频生成失败", "VIDEO_GEN_FAILED")
        }
    }

    /** OpenAI 兼容通道：建任务 → 轮询状态 → 下载 content。 */
    private suspend fun generateViaOpenAi(
        provider: AIProviderConfig,
        apiKey: String,
        prompt: String,
        size: String?,
        seconds: String?,
        sessionId: String?
    ): ByteArray {
        val base = provider.baseUrl.trimEnd('/')
        val createUrl = if (provider.useFullUrl) base else joinUrl(base, "v1/videos")
        val body = JsonObject().apply {
            addProperty("model", provider.effectiveModel)
            addProperty("prompt", prompt)
            size?.let { addProperty("size", it) }
            seconds?.let { addProperty("seconds", it.toIntOrNull() ?: it) }
        }
        val created = postJson(createUrl, apiKey, provider, sessionId, body.toString())
        val videoId = created.get("id")?.asString
            ?: throw IOException("视频接口未返回任务 id：${created.take(300)}")
        FileLogger.i(TAG, "视频任务已创建 id=$videoId")

        val statusUrl = if (provider.useFullUrl) base else joinUrl(base, "v1/videos/$videoId")
        var lastStatus = ""
        val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_INTERVAL_MS)
            val statusJson = getJson(statusUrl, apiKey, provider, sessionId)
            lastStatus = statusJson.get("status")?.asString.orEmpty()
            when (lastStatus) {
                "completed", "succeeded" -> {
                    val contentUrl = joinUrl(base, "v1/videos/$videoId/content")
                    return downloadBytes(contentUrl, apiKey, provider, sessionId)
                }
                "failed", "cancelled", "error" -> {
                    val reason = statusJson.get("error")?.toString() ?: lastStatus
                    throw IOException("视频任务失败：$reason")
                }
            }
        }
        throw IOException("视频生成超时（${POLL_TIMEOUT_MS / 1000}s，最后状态：$lastStatus）")
    }

    /** Gemini / Veo 通道：predictLongRunning → 轮询 operation → 下载 uri。 */
    private suspend fun generateViaGemini(
        provider: AIProviderConfig,
        apiKey: String,
        prompt: String,
        size: String?,
        seconds: String?,
        sessionId: String?
    ): ByteArray {
        val base = provider.baseUrl.trimEnd('/')
        val model = provider.effectiveModel
        val startUrl = joinUrl(base, "v1beta/models/$model:predictLongRunning")
        val body = JsonObject().apply {
            add("instances", com.google.gson.JsonArray().apply {
                add(JsonObject().apply { addProperty("prompt", prompt) })
            })
            add("parameters", JsonObject().apply {
                size?.let { addProperty("aspectRatio", it.replace('x', ':')) }
                seconds?.let { addProperty("durationSeconds", it.toIntOrNull() ?: it) }
            })
        }
        val started = postJson(startUrl, apiKey, provider, sessionId, body.toString())
        val operationName = started.get("name")?.asString
            ?: throw IOException("Veo 未返回 operation name：${started.take(300)}")

        val pollUrl = joinUrl(base, "v1beta/$operationName")
        val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_INTERVAL_MS)
            val op = getJson(pollUrl, apiKey, provider, sessionId)
            if (op.get("done")?.asBoolean == true) {
                op.get("error")?.let { throw IOException("Veo 任务失败：$it") }
                val uri = findVideoUri(op)
                    ?: throw IOException("Veo 任务完成但未找到视频 uri：${op.toString().take(400)}")
                val downloadUrl = if (uri.contains("alt=media")) uri else "$uri?alt=media"
                return downloadBytes(downloadUrl, apiKey, provider, sessionId)
            }
        }
        throw IOException("视频生成超时（${POLL_TIMEOUT_MS / 1000}s）")
    }

    /** 从 operation 结果里递归找 video.uri / videoUri。 */
    private fun findVideoUri(node: com.google.gson.JsonElement): String? {
        if (node.isJsonObject) {
            val obj = node.asJsonObject
            obj.get("uri")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
            obj.get("videoUri")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
            for ((_, v) in obj.entrySet()) findVideoUri(v)?.let { return it }
        } else if (node.isJsonArray) {
            for (v in node.asJsonArray) findVideoUri(v)?.let { return it }
        }
        return null
    }

    private suspend fun resolveVideoGenProvider(): AIProviderConfig {
        val providerId = videoGenModelSettingsRepository.getVideoGenProviderId().trim()
        val model = videoGenModelSettingsRepository.getVideoGenModel().trim()
        if (providerId.isBlank() || model.isBlank()) {
            throw IOException("未配置视频模型：请到「设置 → 默认模型 → 视频模型」选择支持视频输出的模型")
        }
        val config = aiProviderRepository.getProviderById(providerId)
            ?: throw IOException("视频模型对应的供应商已不存在，请重新配置")
        return config.copy(selectedModel = model)
    }

    private fun postJson(
        url: String,
        apiKey: String,
        provider: AIProviderConfig,
        sessionId: String?,
        json: String
    ): JsonObject {
        val request = Request.Builder()
            .url(url)
            .post(json.toRequestBody(JSON_MEDIA))
            .applyAuth(apiKey, provider, sessionId)
            .build()
        httpClient.newBuilder().readTimeout(120, TimeUnit.SECONDS).build().newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${text.take(500)}")
                return JsonParser.parseString(text).asJsonObject
            }
        }
    }

    private fun getJson(
        url: String,
        apiKey: String,
        provider: AIProviderConfig,
        sessionId: String?
    ): JsonObject {
        val request = Request.Builder()
            .url(url)
            .get()
            .applyAuth(apiKey, provider, sessionId)
            .build()
        httpClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).build().newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${text.take(500)}")
                return JsonParser.parseString(text).asJsonObject
            }
        }
    }

    private fun downloadBytes(
        url: String,
        apiKey: String,
        provider: AIProviderConfig,
        sessionId: String?
    ): ByteArray {
        val request = Request.Builder()
            .url(url)
            .get()
            .applyAuth(apiKey, provider, sessionId)
            .build()
        httpClient.newBuilder().readTimeout(300, TimeUnit.SECONDS).build().newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    throw IOException("下载视频失败 HTTP ${resp.code}: ${text.take(300)}")
                }
                return resp.body?.bytes() ?: ByteArray(0)
            }
        }
    }

    private fun Request.Builder.applyAuth(
        apiKey: String,
        provider: AIProviderConfig,
        sessionId: String?
    ): Request.Builder {
        if (provider.type == ProviderType.GEMINI) {
            header("x-goog-api-key", apiKey)
        } else {
            header("Authorization", "Bearer $apiKey")
        }
        resolveCustomHeaders(provider.customHeaders, sessionId, apiKey).forEach { (k, v) ->
            header(k, v)
        }
        return this
    }

    private fun defaultOutputPath(): String =
        "$DEFAULT_OUTPUT_DIR/video_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.mp4"

    internal companion object {
        const val TAG = "GenerateVideoTool"
        const val DEFAULT_OUTPUT_DIR = "~/.aicode/generated-videos"
        const val MIME_MP4 = "video/mp4"
        const val MAX_VIDEO_BYTES = 200L * 1024 * 1024
        const val POLL_INTERVAL_MS = 5_000L
        const val POLL_TIMEOUT_MS = 600_000L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
