package com.rokidmemo.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class LlmException(msg: String) : Exception(msg)

/**
 * OpenAI 호환 Chat Completions 클라이언트.
 * 기본은 Groq 무료 등급이지만 주소와 모델만 바꾸면 OpenRouter, Gemini(OpenAI 호환) 등도 쓸 수 있다.
 * 무료 등급의 분당 한도를 넘지 않도록 호출을 한 번에 하나씩 보내고, 429면 기다렸다 다시 보낸다.
 */
class LlmClient(private val prefs: Prefs) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    val configured: Boolean get() = prefs.apiKey.isNotBlank()

    suspend fun chat(system: String, user: String, maxTokens: Int = 1500): String =
        lock.withLock { doChat(system, user, maxTokens) }

    private suspend fun doChat(system: String, user: String, maxTokens: Int): String {
        if (!configured) throw LlmException("설정에서 API 키를 먼저 입력해 주세요")
        var attempt = 0
        while (true) {
            attempt++
            val (code, body, retryAfter) = withContext(Dispatchers.IO) { post(system, user, maxTokens) }
            if (code == 200) return parse(body)
            if ((code == 429 || code >= 500) && attempt <= 3) {
                delay(((retryAfter ?: (15L * attempt)).coerceIn(2, 65)) * 1000)
                continue
            }
            throw LlmException("AI 호출 실패 (HTTP $code): ${body.take(200)}")
        }
    }

    private fun post(system: String, user: String, maxTokens: Int): Triple<Int, String, Long?> {
        val payload = JSONObject()
            .put("model", prefs.model)
            .put("temperature", 0.3)
            .put("max_tokens", maxTokens)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
        val req = Request.Builder()
            .url(prefs.baseUrl + "/chat/completions")
            .header("Authorization", "Bearer " + prefs.apiKey)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { r ->
                Triple(r.code, r.body?.string() ?: "", r.header("retry-after")?.toDoubleOrNull()?.toLong())
            }
        } catch (e: Exception) {
            Triple(599, e.message ?: "network error", 5L)
        }
    }

    private fun parse(body: String): String {
        val msg = JSONObject(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val content = msg.optString("content", "")
        return stripThinking(content).trim()
    }

    companion object {
        private val lock = Mutex()

        private fun stripThinking(s: String): String =
            s.replace(Regex("(?s)<think>.*?</think>"), "")

        /** 답변 속에서 첫 JSON 객체를 꺼낸다 (모델이 ```json 으로 감싸도 처리). */
        fun extractJson(s: String): JSONObject? {
            val start = s.indexOf('{')
            val end = s.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return runCatching { JSONObject(s.substring(start, end + 1)) }.getOrNull()
        }
    }
}
