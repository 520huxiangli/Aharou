package com.aharou.feature.music.domain

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.music.playback.MusicPlaybackController
import com.aharou.feature.music.playback.MusicPlaybackState
import com.aharou.feature.music.playback.MusicTrack
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 内置音乐播放器的 AI 入口。
 *
 * 歌放给用户听、播放器条出现在聊天界面，与插件音乐能力互不依赖；歌词由调用方给（LRC 文本或 URL）。
 */
class MusicTool @Inject constructor(
    private val controller: MusicPlaybackController,
    private val client: OkHttpClient,
) : AgentTool() {

    private companion object {
        const val TAG = "MusicTool"
        const val MAX_LYRICS_BYTES = 256 * 1024
        const val START_WAIT_MS = 8_000L
    }

    override val name = "music"

    override val description =
        "应用自带音乐播放器：播放歌曲，聊天界面会显示播放器条，点开可看歌词弹幕。" +
            "action=play 播放：source 必填，支持 http(s) 音频直链、content:// 或本地文件绝对路径；" +
            "title、artist 可选；lyrics 可选，传 LRC 歌词文本（带 [mm:ss.xx] 时间戳时歌词按进度同步，纯文本也能显示）；" +
            "lyrics_url 可选，传 LRC 文件的 http(s) 地址由本工具下载；loop=true 单曲循环。" +
            "action=pause/resume/stop 控制当前播放；seek 需要 position_ms（毫秒）；status 查看当前曲目与进度。" +
            "播放的是应用内播放器，不会接管其他音乐 App。"

    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE
    override val capabilities = setOf(ToolCapability.MODIFY_DEVICE_STATE)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            "action", ParameterType.STRING,
            "play=播放；pause=暂停；resume=继续；stop=停止并关闭播放器；seek=跳转；status=查看状态",
            true,
            enum = listOf("play", "pause", "resume", "stop", "seek", "status"),
        ),
        "source" to ToolParameter(
            "source", ParameterType.STRING,
            "play 必填：音频地址，支持 http(s) 直链、content:// 或本地文件绝对路径",
            false,
        ),
        "title" to ToolParameter("title", ParameterType.STRING, "play 可选：曲名，不填取文件名或链接末段", false),
        "artist" to ToolParameter("artist", ParameterType.STRING, "play 可选：歌手", false),
        "lyrics" to ToolParameter(
            "lyrics", ParameterType.STRING,
            "play 可选：歌词文本，LRC 或纯文本；带时间戳时按播放进度同步与弹幕显示", false,
        ),
        "lyrics_url" to ToolParameter(
            "lyrics_url", ParameterType.STRING,
            "play 可选：LRC 歌词文件的 http(s) 地址，与 lyrics 二选一", false,
        ),
        "loop" to ToolParameter("loop", ParameterType.BOOLEAN, "play 可选：是否单曲循环，默认 false", false),
        "position_ms" to ToolParameter("position_ms", ParameterType.INTEGER, "seek 必填：跳转到的位置（毫秒）", false),
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args.str("action")?.trim()?.lowercase()
            ?: return ToolResult.Error("缺少 action（play / pause / resume / stop / seek / status）", "MISSING_ACTION")
        return try {
            when (action) {
                "play" -> play(args)
                "pause" -> control("pause") { controller.pause() }
                "resume" -> control("resume") { controller.resume() }
                "stop" -> {
                    controller.stop()
                    ToolResult.Success(buildJsonObject { put("status", "stopped") })
                }
                "seek" -> seek(args)
                "status" -> status()
                else -> ToolResult.Error("不支持的 action：$action", "INVALID_ACTION")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "music 工具失败：$action ${e.javaClass.simpleName}")
            ToolResult.Error("音乐操作失败：${e.message ?: e.javaClass.simpleName}", "MUSIC_FAILED")
        }
    }

    private suspend fun play(args: Map<String, JsonElement>): ToolResult {
        val source = args.str("source")?.trim().orEmpty()
        if (source.isEmpty()) return ToolResult.Error("play 需要 source", "MISSING_SOURCE")
        validateSource(source)?.let { return ToolResult.Error(it, "INVALID_SOURCE") }
        val lyricsText = args.str("lyrics")?.takeIf { it.isNotBlank() }
        val lyricsUrl = args.str("lyrics_url")?.trim()?.takeIf { it.isNotEmpty() }
        val lyrics = when {
            lyricsText != null -> lyricsText
            lyricsUrl != null -> fetchLyrics(lyricsUrl)
            else -> null
        }
        val title = args.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: defaultTitle(source)
        val track = MusicTrack(
            source = source,
            title = title,
            artist = args.str("artist")?.trim()?.takeIf { it.isNotEmpty() },
            lyrics = lyrics,
        )
        controller.play(track, loop = args.bool("loop"))
        return awaitStart()
    }

    private suspend fun control(label: String, run: suspend () -> Unit): ToolResult {
        if (controller.state.value.track == null) {
            return ToolResult.Error("当前没有播放中的曲目", "NO_TRACK")
        }
        run()
        return ToolResult.Success(stateJson(controller.state.value, label))
    }

    private suspend fun seek(args: Map<String, JsonElement>): ToolResult {
        if (controller.state.value.track == null) return ToolResult.Error("当前没有播放中的曲目", "NO_TRACK")
        val position = args["position_ms"]?.jsonPrimitive?.longOrNull
            ?: return ToolResult.Error("seek 需要 position_ms（毫秒）", "MISSING_POSITION")
        if (position < 0) return ToolResult.Error("position_ms 不能为负", "INVALID_POSITION")
        controller.seekTo(position)
        return ToolResult.Success(stateJson(controller.state.value, "seek"))
    }

    private fun status(): ToolResult {
        val state = controller.state.value
        if (state.track == null) return ToolResult.Error("当前没有播放中的曲目", "NO_TRACK")
        return ToolResult.Success(stateJson(state, "status"))
    }

    private suspend fun awaitStart(): ToolResult {
        val deadline = System.currentTimeMillis() + START_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            val state = controller.state.value
            state.error?.let { return ToolResult.Error("播放失败：$it", "PLAYBACK_FAILED") }
            if (state.isPlaying || state.durationMs > 0) {
                return ToolResult.Success(stateJson(state, "play"))
            }
            delay(100)
        }
        return ToolResult.Success(stateJson(controller.state.value, "loading"))
    }

    private fun validateSource(source: String): String? = when {
        source.startsWith("http://", ignoreCase = true) || source.startsWith("https://", ignoreCase = true) -> null
        source.startsWith("content://", ignoreCase = true) || source.startsWith("file://", ignoreCase = true) -> null
        source.startsWith("/") -> if (File(source).isFile) null else "音源文件不存在：$source"
        else -> "source 需要 http(s) 链接、content:// 或本地文件绝对路径"
    }

    private fun defaultTitle(source: String): String =
        source.substringBefore('?').substringAfterLast('/').ifBlank { "未知曲目" }

    private suspend fun fetchLyrics(url: String): String = withContext(Dispatchers.IO) {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            throw IllegalArgumentException("lyrics_url 只支持 http/https")
        }
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("下载歌词失败：HTTP ${response.code}")
            val body = response.body ?: throw IllegalStateException("下载歌词失败：响应为空")
            if (body.contentLength() > MAX_LYRICS_BYTES) throw IllegalStateException("歌词文件过大")
            val bytes = body.source().readByteArray((MAX_LYRICS_BYTES + 1).toLong())
            if (bytes.size > MAX_LYRICS_BYTES) throw IllegalStateException("歌词文件过大")
            decodeText(bytes)
        }
    }

    private fun decodeText(bytes: ByteArray): String {
        val utf8 = bytes.decodeToString()
        if ('\uFFFD' !in utf8) return utf8
        // 中文站点下载的 LRC 常是 GBK，先按 UTF-8 严格解，失败再退回 GB18030。
        return runCatching { String(bytes, charset("GB18030")) }.getOrDefault(utf8)
    }

    private fun stateJson(state: MusicPlaybackState, action: String) = buildJsonObject {
        put("action", action)
        put("status", when {
            state.error != null -> "error"
            state.isPlaying -> "playing"
            state.isLoading -> "loading"
            else -> "paused"
        })
        put("title", state.track?.title.orEmpty())
        put("artist", state.track?.artist.orEmpty())
        put("position_ms", state.positionMs)
        put("duration_ms", state.durationMs)
        put("has_lyrics", state.lyrics.isNotEmpty())
        put("lyric_lines", state.lyrics.size)
        state.error?.let { put("error", it) }
    }

    private fun Map<String, JsonElement>.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun Map<String, JsonElement>.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
}
