package com.aiwx.feature.agent.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aiwx.R
import com.aiwx.core.ui.LocalImageViewer
import com.aiwx.core.ui.MARKDOWN_MAX_EDGE
import com.aiwx.core.ui.decodeSampledBitmap
import com.aiwx.core.util.FileLogger
import com.aiwx.feature.workspace.domain.FileAccessProvider
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Markdown 图片 transformer 的 CompositionLocal。
 * 默认空实现（返回 null）不渲染图片节点，与引入本功能前的行为一致。
 */
internal val LocalMarkdownImageTransformer = staticCompositionLocalOf<ImageTransformer> { NoOpImageTransformer }

private object NoOpImageTransformer : ImageTransformer {
    @Composable
    override fun transform(link: String): ImageData? = null
}

/**
 * 只加载本地图片的 markdown 图片渲染器。
 *
 * 支持 AI 容器视角的本地路径（`~/workspace/...`、容器绝对路径、相对路径）与 `file://`，
 * 经 [FileAccessProvider.copyToLocal] 落到宿主文件（远程模式自动下载到临时文件）；
 * 网络协议（http/https/data/content 等）一律不渲染。
 *
 * 正文里按 [MARKDOWN_MAX_EDGE] 采样、限高等比缩放（GIF 只显示首帧）；点一下拉起全屏查看器
 * 看原图，那边会按屏幕尺寸重新解码一份更清晰的。
 */
internal class MarkdownImageTransformer(
    private val fileAccess: FileAccessProvider,
    /** 网络图片落盘缓存；为 null 时退回「只渲染本地图」的旧行为。 */
    private val remoteCache: RemoteImageCache? = null
) : ImageTransformer {

    /** 供正文里的视频播放器复用同一个文件访问器（内嵌播放器需要它把容器路径落成真实文件）。 */
    internal fun fileAccess(): FileAccessProvider = fileAccess

    private sealed interface LoadState {
        object Loading : LoadState
        object Failed : LoadState
        data class Ready(val painter: Painter) : LoadState
    }

    @Composable
    override fun transform(link: String): ImageData? {
        if (!canRender(link)) return null
        // 视频不归这里管：MarkdownComponents.image 回调会接管，那里能放真正的播放器。
        // 若不管而落到 BitmapFactory，解 mp4 必然失败，正文就是一片空白。
        if (isVideoLink(link)) return null
        val state by produceState<LoadState>(LoadState.Loading, key1 = link) {
            value = withContext(Dispatchers.IO) {
                decode(link)?.let { LoadState.Ready(it) } ?: LoadState.Failed
            }
        }
        // 加载中保持空白（避免闪烁）；远端图片失败时给一张占位，否则用户只会看到一片空白。
        if (state is LoadState.Loading) return null
        if (state is LoadState.Failed) {
            return if (isRemoteUrl(link)) failureImageData() else null
        }
        val p = (state as LoadState.Ready).painter
        val viewer = LocalImageViewer.current
        val clickLabel = stringResource(R.string.common_image_preview)
        // remember 住 modifier：ImageData 是 data class，每帧换一个新 Modifier 实例会让它的
        // equals 恒不成立，白白触发下游重组。
        val modifier = remember(link, viewer, clickLabel) {
            Modifier
                .fillMaxWidth()
                .heightIn(max = MAX_HEIGHT_DP)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClickLabel = clickLabel) { viewer.show(markdownViewerRequest(link)) }
        }
        return ImageData(painter = p, modifier = modifier, contentScale = ContentScale.Fit)
    }

    /** 加载失败占位：画一张带文字的灰底图，尺寸固定，避免撑坏排版。 */
    @Composable
    private fun failureImageData(): ImageData {
        val context = androidx.compose.ui.platform.LocalContext.current
        val label = stringResource(R.string.markdown_image_failed)
        val bitmap = remember(context, label) { renderFailureBitmap(context, label) }
        val modifier = remember { Modifier.fillMaxWidth() }
        return ImageData(
            painter = BitmapPainter(bitmap),
            modifier = modifier,
            contentScale = ContentScale.Fit
        )
    }

    private fun renderFailureBitmap(
        context: android.content.Context,
        label: String
    ): androidx.compose.ui.graphics.ImageBitmap {
        val density = context.resources.displayMetrics.density
        val width = (360 * density).toInt().coerceAtLeast(240)
        val height = (140 * density).toInt().coerceAtLeast(96)
        val bitmap = android.graphics.Bitmap.createBitmap(
            width, height, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(bitmap)
        val bg = android.graphics.Paint().apply {
            color = 0xFF2A2A2E.toInt()
            isAntiAlias = true
        }
        canvas.drawRoundRect(
            0f, 0f, width.toFloat(), height.toFloat(),
            8 * density, 8 * density, bg
        )
        val text = android.graphics.Paint().apply {
            color = 0xFFB9B9C0.toInt()
            textSize = 14 * density
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        val baseline = height / 2f - (text.descent() + text.ascent()) / 2f
        canvas.drawText(label, width / 2f, baseline, text)
        return bitmap.asImageBitmap()
    }

    private suspend fun decode(url: String): Painter? {
        return try {
            if (isRemoteUrl(url)) {
                val cached = remoteCache?.localFile(url) ?: return null
                return decodeSampledBitmap(cached.absolutePath, MARKDOWN_MAX_EDGE)
                    ?.let { BitmapPainter(it) }
            }
            val file = fileAccess.copyToLocal(url)
            if (!file.isFile || file.length() <= 0L) return null
            decodeSampledBitmap(file.absolutePath, MARKDOWN_MAX_EDGE)?.let { BitmapPainter(it) }
        } catch (e: Exception) {
            FileLogger.w(TAG, "markdown 本地图片解码失败: $url", e)
            null
        }
    }

    /** 能否渲染：本地路径、file:// 与 http(s) 网络图片；其余协议（data/content/ftp）仍不处理。 */
    private fun canRender(url: String): Boolean {
        val u = url.trim()
        if (u.isEmpty()) return false
        if (u.startsWith("file://")) return true
        if (isRemoteUrl(u)) return remoteCache != null
        return !u.contains("://")
    }

    companion object {
        const val TAG = "MarkdownImage"
        /** 显示最大高度（dp），超长图等比缩放。 */
        val MAX_HEIGHT_DP = 320.dp

        /** 视频扩展名（与 AgentAttachment.isVideo 保持一致）。 */
        private val VIDEO_EXTS = listOf(".mp4", ".webm", ".mov", ".mkv", ".avi", ".m4v", ".3gp")

        /** 链接是否指向视频文件。视频由播放器渲染，不能交给图片解码器。 */
        internal fun isVideoLink(url: String): Boolean {
            val path = url.trim().substringBefore('?').substringBefore('#').lowercase()
            return VIDEO_EXTS.any { path.endsWith(it) }
        }
    }
}
