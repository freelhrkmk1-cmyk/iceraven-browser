/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mozilla.components.support.base.log.logger.Logger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Who sent a chat message. */
enum class AiRole {
    User,
    Assistant,
}

/** A single chat message. */
data class AiMessage(
    val role: AiRole,
    val text: String,
)

/** Which provider answered. */
enum class AiProvider {
    CLAUDE,
    GEMINI,
}

/** Result of one [AiChatClient.chat] call. */
sealed interface AiChatResult {
    /** The provider answered. [provider] says which one, so the UI can label the reply. */
    data class Success(val text: String, val provider: AiProvider) : AiChatResult

    /**
     * No provider answered.
     *
     * @property noKeysConfigured true when the user has not entered any API key yet, so the UI can
     *   point at the key settings instead of showing a generic error.
     */
    data class Failure(val noKeysConfigured: Boolean = false) : AiChatResult
}

/**
 * Direct HTTPS chat client for the YX AI assistant.
 *
 * Calls the provider APIs with the user's own keys from [AiApiKeys] — no proxy, no bundled key:
 * - Primary: Muse (Anthropic Messages API).
 * - Fallback: Gemini (Google AI generateContent API), used when the Muse call fails for any
 *   reason (network error, non-2xx status, unparsable response) or when no Muse key is stored.
 *
 * Only the last [MAX_HISTORY_MESSAGES] messages are sent, keeping requests small.
 * All network I/O runs on [Dispatchers.IO]; nothing here runs at app startup — the client is only
 * created when the user opens the AI panel.
 */
class AiChatClient(
    private val apiKeys: AiApiKeys,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build(),
) {

    private val logger = Logger("AiChatClient")

    /**
     * Sends the conversation [history] and returns the assistant's reply.
     *
     * Tries Muse first, then Gemini. Returns [AiChatResult.Failure] when neither provider
     * answers.
     */
    suspend fun chat(history: List<AiMessage>): AiChatResult = withContext(Dispatchers.IO) {
        val trimmedHistory = history.takeLast(MAX_HISTORY_MESSAGES)

        if (!apiKeys.hasAnyKey) {
            return@withContext AiChatResult.Failure(noKeysConfigured = true)
        }

        apiKeys.claudeApiKey?.let { claudeKey ->
            runCatching { callClaude(claudeKey, trimmedHistory) }
                .onSuccess { return@withContext AiChatResult.Success(it, AiProvider.CLAUDE) }
                .onFailure { logger.warn("Muse request failed, falling back to Gemini", it) }
        }

        apiKeys.geminiApiKey?.let { geminiKey ->
            runCatching { callGemini(geminiKey, trimmedHistory) }
                .onSuccess { return@withContext AiChatResult.Success(it, AiProvider.GEMINI) }
                .onFailure { logger.warn("Gemini request failed", it) }
        }

        AiChatResult.Failure(noKeysConfigured = false)
    }

    /**
     * Muse Messages API: POST https://api.anthropic.com/v1/messages
     * Headers: x-api-key, anthropic-version: 2023-06-01.
     * Reply text: response.content[] entries with type "text".
     */
    private fun callClaude(apiKey: String, history: List<AiMessage>): String {
        val messages = JSONArray()
        for (message in history) {
            messages.put(
                JSONObject().apply {
                    put("role", if (message.role == AiRole.User) "user" else "assistant")
                    put("content", message.text)
                },
            )
        }
        val body = JSONObject().apply {
            put("model", CLAUDE_MODEL)
            put("max_tokens", MAX_OUTPUT_TOKENS)
            put("messages", messages)
        }

        val request = Request.Builder()
            .url(CLAUDE_URL)
            .header("x-api-key", apiKey)
            .header("anthropic-version", CLAUDE_API_VERSION)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw AiApiException("Muse HTTP ${response.code}: ${responseBody.take(ERROR_SNIPPET_LENGTH)}")
            }
            val content = JSONObject(responseBody).optJSONArray("content")
                ?: throw AiApiException("Muse response has no content array")
            val text = StringBuilder()
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                if (block.optString("type") == "text") {
                    text.append(block.optString("text"))
                }
            }
            return text.toString().ifBlank {
                throw AiApiException("Muse response contained no text")
            }
        }
    }

    /**
     * Gemini API: POST https://generativelanguage.googleapis.com/v1beta/models/<model>:generateContent
     * Header: x-goog-api-key.
     * Reply text: response.candidates[0].content.parts[] entries with a "text" field.
     */
    private fun callGemini(apiKey: String, history: List<AiMessage>): String {
        val contents = JSONArray()
        for (message in history) {
            contents.put(
                JSONObject().apply {
                    // Gemini calls the assistant role "model".
                    put("role", if (message.role == AiRole.User) "user" else "model")
                    put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", message.text)),
                    )
                },
            )
        }
        val body = JSONObject().apply {
            put("contents", contents)
            put(
                "generationConfig",
                JSONObject().put("maxOutputTokens", MAX_OUTPUT_TOKENS),
            )
        }

        val request = Request.Builder()
            .url("$GEMINI_BASE_URL/models/$GEMINI_MODEL:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw AiApiException("Gemini HTTP ${response.code}: ${responseBody.take(ERROR_SNIPPET_LENGTH)}")
            }
            val candidates = JSONObject(responseBody).optJSONArray("candidates")
                ?: throw AiApiException("Gemini response has no candidates")
            val firstCandidate = candidates.optJSONObject(0)
                ?: throw AiApiException("Gemini response has no candidates")
            val parts = firstCandidate.optJSONObject("content")?.optJSONArray("parts")
                ?: throw AiApiException("Gemini response has no content parts")
            val text = StringBuilder()
            for (i in 0 until parts.length()) {
                text.append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
            return text.toString().ifBlank {
                throw AiApiException("Gemini response contained no text")
            }
        }
    }

    /** A provider call failed (network, HTTP error, or unparsable response). */
    class AiApiException(message: String) : Exception(message)

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val CLAUDE_URL = "https://api.anthropic.com/v1/messages"
        private const val CLAUDE_MODEL = "claude-sonnet-4-5"
        private const val CLAUDE_API_VERSION = "2023-06-01"

        private const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        private const val GEMINI_MODEL = "gemini-2.0-flash"

        private const val MAX_OUTPUT_TOKENS = 1024
        private const val MAX_HISTORY_MESSAGES = 20
        private const val ERROR_SNIPPET_LENGTH = 200

        private const val CONNECT_TIMEOUT_SECONDS = 30L
        private const val READ_TIMEOUT_SECONDS = 120L
        private const val WRITE_TIMEOUT_SECONDS = 30L
    }
}
