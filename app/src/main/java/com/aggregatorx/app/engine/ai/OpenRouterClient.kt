package com.aggregatorx.app.engine.ai

import com.aggregatorx.app.data.security.SecureKeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Minimal OpenRouter chat-completions client.
 *
 * Tries the primary API key first and automatically fails over to the
 * fallback key on auth errors, rate limits, or network failures. Responses
 * are coerced to a clean JSON payload before being handed back.
 */
class OpenRouterClient(private val keys: SecureKeyStore) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(240, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Sends a chat completion request and returns the model's answer reduced
     * to its outermost JSON object (code fences stripped).
     */
    suspend fun completeJson(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 4096
    ): Result<String> = withContext(Dispatchers.IO) {
        val primary = keys.getPrimaryApiKey()
        val fallback = keys.getFallbackApiKey()
        if (primary.isBlank() && fallback.isBlank()) {
            return@withContext Result.failure(IllegalStateException("No OpenRouter API key configured"))
        }
        val model = keys.getModelName()
        val attempts: List<Pair<String, String>> = listOfNotNull(
            primary.takeIf { it.isNotBlank() }?.let { "primary" to it },
            fallback.takeIf { it.isNotBlank() }?.let { "fallback" to it }
        )
        var lastError: Throwable? = null
        for ((slot, key) in attempts) {
            try {
                val content = call(key, model, systemPrompt, userPrompt, maxTokens)
                val extracted = extractJson(content)
                if (extracted.isNotBlank()) return@withContext Result.success(extracted)
                lastError = IllegalStateException("Empty JSON payload from $slot key")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                lastError = t
            }
        }
        Result.failure(lastError ?: IllegalStateException("OpenRouter request failed"))
    }

    private fun call(
        key: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int
    ): String {
        val body = buildJsonObject {
            put("model", model)
            put("temperature", 0.0)
            put("max_tokens", maxTokens)
            // Ask the router/model for a JSON object when the backend supports it.
            put("response_format", buildJsonObject { put("type", "json_object") })
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                }
            }
        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

        val endpoint = keys.getBaseUrl().trimEnd('/') + "/chat/completions"
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $key")
            .header("HTTP-Referer", "https://github.com/ninjaqtop/JackettProwlarrClient")
            .header("X-Title", "AggregatorX Provider Schema Analyzer")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // Some OpenRouter-compatible backends reject response_format; retry once without it.
                if (response.code in listOf(400, 422) && responseBody.contains("response_format")) {
                    return callWithoutResponseFormat(key, model, systemPrompt, userPrompt, maxTokens, endpoint)
                }
                throw RuntimeException("OpenRouter HTTP ${response.code}: ${responseBody.take(300)}")
            }
            return parseContent(responseBody)
        }
    }

    private fun callWithoutResponseFormat(
        key: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        endpoint: String
    ): String {
        val body = buildJsonObject {
            put("model", model)
            put("temperature", 0.0)
            put("max_tokens", maxTokens)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                }
            }
        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $key")
            .header("HTTP-Referer", "https://github.com/ninjaqtop/JackettProwlarrClient")
            .header("X-Title", "AggregatorX Provider Schema Analyzer")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw RuntimeException("OpenRouter HTTP ${response.code}: ${responseBody.take(300)}")
            }
            return parseContent(responseBody)
        }
    }

    private fun parseContent(responseBody: String): String {
        val root = json.parseToJsonElement(responseBody).jsonObject
        root["error"]?.let { throw RuntimeException("OpenRouter error: $it") }
        val choices = root["choices"]?.jsonArray
            ?: throw RuntimeException("OpenRouter response missing choices")
        val message = choices.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            ?: throw RuntimeException("OpenRouter response missing message")
        return message["content"]?.jsonPrimitive?.content
            ?: throw RuntimeException("OpenRouter response missing content")
    }

    /** Strip code fences and pull out the outermost JSON object. */
    private fun extractJson(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```").trim()
            if (text.endsWith("```")) text = text.removeSuffix("```").trim()
        }
        if (text.startsWith("{") && text.endsWith("}")) return text
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        return if (start >= 0 && end > start) text.substring(start, end + 1) else ""
    }

    }
