package com.aharou.feature.auth.data

import com.aharou.core.util.FileLogger
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthException
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class OAuthHttpResponse(val statusCode: Int, val body: String) {
    val isSuccess: Boolean get() = statusCode in 200..299

    fun jsonOrNull(): JSONObject? = runCatching { JSONObject(body) }.getOrNull()

    fun requireJson(label: String): JSONObject =
        jsonOrNull() ?: throw OAuthException(
            OAuthErrorCode.INVALID_RESPONSE,
            "$label 返回的不是 JSON（HTTP $statusCode）：${OAuthLogRedaction.errorBody(body)}"
        )
}

/**
 * OAuth 专用的轻量 HTTP 封装：所有请求都走同一个 OkHttpClient，网络异常统一重试两次。
 * 不接入全局代理设置（登录请求与聊天请求的代理需求不同，且此处不引用 agent 层）。
 */
@Singleton
class OAuthHttp @Inject constructor() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private companion object {
        const val TAG = "OAuthHttp"
        const val MAX_ATTEMPTS = 3
        const val JSON = "application/json"
        const val FORM = "application/x-www-form-urlencoded"
    }

    suspend fun postForm(
        url: String,
        params: Map<String, String>,
        headers: Map<String, String> = emptyMap()
    ): OAuthHttpResponse {
        val form = params.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
        return execute(url, form, FORM, headers)
    }

    suspend fun postJson(
        url: String,
        params: Map<String, String>,
        headers: Map<String, String> = emptyMap()
    ): OAuthHttpResponse = postJson(url, JSONObject(params), headers)

    suspend fun postJson(
        url: String,
        body: JSONObject,
        headers: Map<String, String> = emptyMap()
    ): OAuthHttpResponse = execute(url, body.toString(), JSON, headers)

    suspend fun getJson(url: String, headers: Map<String, String> = emptyMap()): OAuthHttpResponse =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url).get().apply {
                headers.forEach { (k, v) -> header(k, v) }
                header("Accept", JSON)
            }.build()
            runWithRetry(request, url)
        }

    private suspend fun execute(
        url: String,
        body: String,
        contentType: String,
        headers: Map<String, String>
    ): OAuthHttpResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(contentType.toMediaType()))
            .apply {
                headers.forEach { (k, v) -> header(k, v) }
                header("Accept", JSON)
            }
            .build()
        runWithRetry(request, url)
    }

    private fun runWithRetry(request: Request, url: String): OAuthHttpResponse {
        var lastError: IOException? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    FileLogger.d(TAG, "OAuth POST ${OAuthLogRedaction.url(url)} -> ${response.code}")
                    return OAuthHttpResponse(response.code, text)
                }
            } catch (e: IOException) {
                lastError = e
                FileLogger.w(TAG, "OAuth 请求失败 ${attempt + 1}/$MAX_ATTEMPTS: ${e.javaClass.simpleName}: ${e.message}")
                if (attempt < MAX_ATTEMPTS - 1) Thread.sleep(700L * (attempt + 1))
            }
        }
        throw OAuthException(
            OAuthErrorCode.NETWORK,
            "网络请求失败：${lastError?.message ?: "未知网络错误"}",
            lastError
        )
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
