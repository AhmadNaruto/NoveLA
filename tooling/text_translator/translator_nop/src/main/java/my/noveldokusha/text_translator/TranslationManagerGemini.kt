package my.noveldokusha.text_translator

import timber.log.Timber
import my.noveldokusha.text_translator.buildSystemPrompt
import my.noveldokusha.text_translator.DEFAULT_TRANSLATION_PROMPT

import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.appPreferences.AppPreferences
import my.noveldokusha.network.ScraperNetworkClient
import my.noveldokusha.text_translator.domain.GOOGLE_TRANSLATE_LANGUAGES
import my.noveldokusha.text_translator.domain.TranslationManager
import my.noveldokusha.text_translator.domain.TranslationModelState
import my.noveldokusha.text_translator.domain.TranslatorState
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class TranslationManagerGemini(
    private val networkClient: ScraperNetworkClient,
    private val appPreferences: AppPreferences
) : TranslationManager {

    // Ultra-minimal prompt used as fallback when the main prompt triggers a content block.
    // No genre keywords, no register/style hints — pure translation instruction only.
    private val fallbackSystemPrompt = "Translate each numbered item from {source_language} to {target_language}. Output \"N. Text\" only. No notes, no preamble."

    // Keep Gemini translations deterministic.
    private val defaultTemperature = 0.15
    private val defaultTopP = 0.9

    /** 0 = let the model decide (no maxOutputTokens in request). */
    private val maxOutputTokens: Int
        get() = appPreferences.TRANSLATION_MAX_OUTPUT_TOKENS.value

    /** Paragraphs per Gemini batch request. */
    private val maxBatchItemsPerRequest: Int
        get() = appPreferences.TRANSLATION_BATCH_SIZE.value.coerceAtLeast(1)

    private val client by lazy {
        networkClient.apiClient.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private val keyIndex = java.util.concurrent.atomic.AtomicInteger(0)

    private val apiKeys: List<String>
        get() = appPreferences.TRANSLATION_GEMINI_API_KEY.value
            .split("\n", ";", ",")
            .map { it.trim() }
            .filter { it.isNotBlank() }

    private fun getApiEndpoint(key: String): String {
        val model = appPreferences.TRANSLATION_GEMINI_MODEL.value.ifBlank { "gemini-2.5-flash" }
        return "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
    }

    override val available = true
    override val isUsingOnlineTranslation: Boolean
        get() = apiKeys.isNotEmpty()

    override val models = mutableStateListOf<TranslationModelState>().apply {
        addAll(GOOGLE_TRANSLATE_LANGUAGES.map { lang ->
            TranslationModelState(
                language = lang,
                available = true,
                downloading = false,
                downloadingFailed = false
            )
        })
    }

    override suspend fun hasModelDownloaded(language: String): TranslationModelState? {
        return models.firstOrNull { it.language == language }
    }

    override fun getTranslator(
        source: String,
        target: String,
        systemPromptOverride: String?,
        provider: String?
    ): TranslatorState {
        Timber.d( "getTranslator: source=$source, target=$target, apiKeysConfigured=${apiKeys.size}, override=${systemPromptOverride != null}")
        return TranslatorState(
            source = source,
            target = target,
            translate = { input -> translateWithGemini(input, source, target, systemPromptOverride = systemPromptOverride) }
        )
    }

    private suspend fun translateWithGemini(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
        retryCount: Int = 3,
        systemPromptOverride: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val keys = apiKeys
        if (keys.isEmpty()) throw IllegalStateException("Gemini: No API keys configured.")

        val useEnglish = appPreferences.TRANSLATION_PROMPT_USE_ENGLISH_LOCALE.value
        val templatePrompt = resolveTemplatePrompt(appPreferences, systemPromptOverride)
        val systemPrompt = buildSystemPrompt(templatePrompt, sourceLanguage, targetLanguage, useEnglish)
        val builtFallbackPrompt = buildSystemPrompt(fallbackSystemPrompt, sourceLanguage, targetLanguage, useEnglish)

        val startIndex = Math.floorMod(keyIndex.getAndIncrement(), keys.size)
        var lastException: Exception? = null
        var usesFallback = false
        val totalAttempts = retryCount * keys.size

        for (attempt in 0 until totalAttempts) {
            val currentKey = keys[Math.floorMod(startIndex + attempt, keys.size)]
            val keyLabel = "key #${Math.floorMod(startIndex + attempt, keys.size) + 1}"
            val activePrompt = if (usesFallback) builtFallbackPrompt else systemPrompt

            try {
                val startTime = System.currentTimeMillis()
                Timber.d( "🚀 Request start: attempt=${attempt + 1}, textLen=${text.length}, key=$keyLabel, fallback=$usesFallback")

                val response = sendGeminiRequest(activePrompt, text, currentKey)

                when (response.code) {
                    200 -> {
                        val responseBody = readBodyOrThrow(response, "Gemini")
                        val parsed = parseGeminiResponse(responseBody)
                        val totalTime = System.currentTimeMillis() - startTime
                        if (parsed.isBlocked) {
                            if (!usesFallback) {
                                Timber.w( "translateWithGemini: blocked — switching to fallback prompt")
                                usesFallback = true
                            } else {
                                Timber.w( "translateWithGemini: blocked even on fallback prompt, returning original")
                            }
                            lastException = IOException("Gemini: Content blocked")
                            continue
                        }
                        Timber.d( "✅ Success: total=${totalTime}ms, resultLen=${parsed.text.length}")
                        if (parsed.text.isNotBlank()) return@withContext parsed.text
                        Timber.w( "translateWithGemini: empty response after parsing, retrying...")
                        lastException = IOException("Gemini: Empty response after parsing")
                        continue
                    }
                    400 -> {
                        val errorBody = response.body.string()
                        Timber.w( "translateWithGemini: 400 on $keyLabel: $errorBody")
                        lastException = IOException("Gemini: Bad request (400): $errorBody")
                        kotlinx.coroutines.delay(500L * (attempt / keys.size + 1))
                        continue
                    }
                    429 -> {
                        val retryAfterMs = parseRetryAfterMs(response)
                        Timber.w( "translateWithGemini: rate limit (429) on $keyLabel, retryAfterMs=$retryAfterMs")
                        lastException = IOException("Gemini: Rate limit exceeded")
                        if (keys.size == 1 || attempt >= keys.size - 1) {
                            RetryPolicy(totalAttempts, baseDelayMs = 1000L, maxDelayMs = 15_000L)
                                .backoff(attempt / keys.size, retryAfterMs)
                        }
                        continue
                    }
                    in 500..599 -> {
                        val errorBody = response.body.string()
                        Timber.w( "translateWithGemini: server error (${response.code}) on $keyLabel: $errorBody")
                        lastException = IOException("Gemini: Server error (${response.code})")
                        kotlinx.coroutines.delay(500L * (attempt / keys.size + 1))
                    }
                    else -> {
                        val errorBody = response.body.string()
                        Timber.e( "translateWithGemini: API error ${response.code} on $keyLabel: $errorBody")
                        throw IOException("Gemini: API error ${response.code}: $errorBody")
                    }
                }
            } catch (e: Exception) {
                lastException = e
                if (e is IOException && attempt < totalAttempts - 1) continue
                throw e
            }
        }
        // All attempts exhausted — if blocked, return original text to avoid breaking the reader.
        if (lastException?.message?.contains("blocked", ignoreCase = true) == true) {
            Timber.w( "translateWithGemini: all retries blocked, returning original text")
            return@withContext text
        }
        throw lastException ?: IOException("Gemini: All attempts failed")
    }

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
        systemPromptOverride: String?,
        provider: String?,
    ): Map<String, String> = translateBatchInternal(
        texts = texts,
        sourceLanguage = sourceLanguage,
        targetLanguage = targetLanguage,
        systemPromptOverride = systemPromptOverride,
        allowStructured = true,
    )

    private suspend fun translateBatchInternal(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
        systemPromptOverride: String?,
        allowStructured: Boolean,
        contextTail: List<Pair<String, String>> = emptyList(),
    ): Map<String, String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyMap()

        // Filter blank entries before sending — empty strings waste output tokens.
        val normalizedTexts = texts.filter { it.isNotBlank() }
        if (normalizedTexts.isEmpty()) return@withContext emptyMap()
        if (normalizedTexts.size > maxBatchItemsPerRequest) {
            val merged = LinkedHashMap<String, String>(normalizedTexts.size)
            var currentContext = contextTail
            normalizedTexts.chunked(maxBatchItemsPerRequest).forEach { chunk ->
                val chunkResult = translateBatchInternal(
                    texts = chunk,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                    systemPromptOverride = systemPromptOverride,
                    allowStructured = allowStructured,
                    contextTail = currentContext,
                )
                merged.putAll(chunkResult)
                currentContext = extractContextTail(chunk, chunkResult)
            }
            return@withContext merged
        }

        Timber.d( "translateBatch: translating ${normalizedTexts.size} paragraphs, context=${contextTail.size}, override='${systemPromptOverride?.take(200)}'")
        val availableKeys = apiKeys
        if (availableKeys.isEmpty()) throw IllegalStateException("Gemini: No API keys configured.")

        val useEnglish = appPreferences.TRANSLATION_PROMPT_USE_ENGLISH_LOCALE.value
        val templatePrompt = resolveTemplatePrompt(appPreferences, systemPromptOverride)
        val systemPrompt = appendSlidingContext(
            buildSystemPrompt(templatePrompt, sourceLanguage, targetLanguage, useEnglish),
            contextTail,
        )
        Timber.d( "translateBatch: systemPrompt='${systemPrompt.take(200)}'")

        // Structured JSON input/output avoids numbering drift; falls back to plain-text numbered mode on 400.
        var useStructuredOutput = allowStructured
        val jsonInput = JSONArray().apply {
            normalizedTexts.forEachIndexed { index, text ->
                put(JSONObject().apply {
                    put("index", index + 1)
                    put("text", text)
                })
            }
        }.toString()
        val numberedInput = normalizedTexts.mapIndexed { index, text -> "${index + 1}. $text" }.joinToString("\n")

        // Iterate keys sequentially. Switch to next key only on 429 (rate limit) or 401/403 (dead key).
        // Server errors (5xx) retry the same key. Content blocks fail immediately — no retry,
        // no key switch: the content is the problem, not the key.
        var keyIdx = Math.floorMod(keyIndex.getAndIncrement(), availableKeys.size)
        val retryCount = 3
        var lastException: Exception? = null
        val rateLimitPolicy = RetryPolicy(maxAttempts = retryCount, baseDelayMs = 1500L, maxDelayMs = 15_000L)

        for (keyAttempt in 0 until availableKeys.size) {
            val currentApiKey = availableKeys[Math.floorMod(keyIdx + keyAttempt, availableKeys.size)]
            val keyLabel = "key #${Math.floorMod(keyIdx + keyAttempt, availableKeys.size) + 1}"

            for (retry in 0 until retryCount) {
                try {
                    val startTime = System.currentTimeMillis()
                    Timber.d( "🚀 Batch request: key=$keyLabel, retry=${retry + 1}, paragraphs=${normalizedTexts.size}, structured=$useStructuredOutput")

                    val payload = if (useStructuredOutput) jsonInput else numberedInput
                    val response = sendGeminiRequest(systemPrompt, payload, currentApiKey, structuredOutput = useStructuredOutput)
                    val code = response.code

                    when (code) {
                        429 -> {
                            val retryAfterMs = parseRetryAfterMs(response)
                            Timber.w( "translateBatch: rate limit (429) on $keyLabel, retryAfterMs=$retryAfterMs")
                            lastException = IOException("Gemini: Rate limit exceeded on $keyLabel")
                            if (availableKeys.size == 1) {
                                rateLimitPolicy.backoff(retry, retryAfterMs)
                                continue
                            }
                            if (keyAttempt == availableKeys.size - 1) {
                                rateLimitPolicy.backoff(retry, retryAfterMs)
                            }
                            break
                        }
                        401, 403 -> {
                            // Dead/invalid key — move to next key.
                            val errorBody = response.body.string()
                            Timber.w( "translateBatch: auth error ($code) on $keyLabel, switching key: $errorBody")
                            lastException = IOException("Gemini: Auth error ($code) on $keyLabel")
                            break
                        }
                        in 500..599 -> {
                            // Server error — retry same key with backoff.
                            val errorBody = response.body.string()
                            Timber.w( "translateBatch: server error (${code}) on $keyLabel, retry ${retry + 1}")
                            lastException = IOException("Gemini: Server error ($code)")
                            kotlinx.coroutines.delay(2000L * (retry + 1))
                            continue
                        }
                        400 -> {
                            val errorBody = response.body.string()
                            Timber.w( "translateBatch: bad request (400) on $keyLabel: $errorBody")
                            if (useStructuredOutput) {
                                Timber.w( "translateBatch: falling back to plain-text numbered mode after 400")
                                useStructuredOutput = false
                                continue
                            }
                            lastException = IOException("Gemini: Bad request (400): $errorBody")
                            kotlinx.coroutines.delay(1000L * (retry + 1))
                            continue
                        }
                        !in 200..299 -> {
                            val errorBody = response.body.string()
                            Timber.e( "translateBatch: API error $code on $keyLabel: $errorBody")
                            throw IOException("Gemini: API error $code")
                        }
                    }

                    val responseBody = readBodyOrThrow(response, "Gemini")
                    val parsed = parseGeminiResponse(responseBody)
                    val totalTime = System.currentTimeMillis() - startTime

                    if (parsed.isBlocked) {
                        // Content itself is blocked — no retry, no key switch, fail the chapter cleanly.
                        Timber.w( "translateBatch: PROHIBITED_CONTENT — failing chapter immediately")
                        throw ContentBlockedException("Gemini: chapter blocked by content filter (PROHIBITED_CONTENT)")
                    }

                    if (parsed.finishReason == "MAX_TOKENS" && normalizedTexts.size > 1) {
                        Timber.w( "translateBatch: MAX_TOKENS on ${normalizedTexts.size} items, splitting batch in half")
                        return@withContext splitAndTranslateBatch(
                            normalizedTexts, sourceLanguage, targetLanguage, systemPromptOverride, useStructuredOutput, contextTail
                        )
                    }

                    if (parsed.text.isNotEmpty()) {
                        Timber.d( "✅ Batch success: total=${totalTime}ms, resultLen=${parsed.text.length}")
                        if (useStructuredOutput) {
                            val structured = parseStructuredTranslations(parsed.text, normalizedTexts)
                            if (structured != null) {
                                Timber.d( "translateBatch: parsed ${structured.size}/${normalizedTexts.size} structured translations")
                                return@withContext structured
                            }
                            if (normalizedTexts.size > 1) {
                                Timber.w( "translateBatch: incomplete/invalid structured JSON on ${normalizedTexts.size} items, splitting")
                                return@withContext splitAndTranslateBatch(
                                    normalizedTexts, sourceLanguage, targetLanguage, systemPromptOverride, allowStructured = true, contextTail = contextTail
                                )
                            }
                            Timber.w( "translateBatch: structured JSON parse failed on single item, retrying...")
                            lastException = IOException("Gemini: Invalid structured JSON response")
                            kotlinx.coroutines.delay(500L * (retry + 1))
                            continue
                        } else {
                            val translations = parseNumberedTranslations(parsed.text, normalizedTexts)
                            Timber.d( "translateBatch: parsed ${translations.size}/${normalizedTexts.size} numbered translations")
                            return@withContext translations
                        }
                    }

                    Timber.w( "translateBatch: empty response, retry ${retry + 1}")
                    lastException = IOException("Gemini: Empty response after parsing")
                    kotlinx.coroutines.delay(500L * (retry + 1))

                } catch (e: ContentBlockedException) {
                    throw e  // Never swallow content blocks
                } catch (e: Exception) {
                    Timber.e( "translateBatch: exception on $keyLabel retry ${retry + 1}: ${e.message}")
                    lastException = e
                    kotlinx.coroutines.delay(1000L * (retry + 1))
                }
            }
        }
        throw lastException ?: IOException("Gemini: Batch translation failed")
    }

    private suspend fun splitAndTranslateBatch(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
        systemPromptOverride: String?,
        allowStructured: Boolean,
        contextTail: List<Pair<String, String>> = emptyList(),
    ): Map<String, String> {
        val mid = texts.size / 2
        val firstHalf = texts.subList(0, mid)
        val secondHalf = texts.subList(mid, texts.size)
        val merged = LinkedHashMap<String, String>(texts.size)
        val firstResult = translateBatchInternal(
            firstHalf, sourceLanguage, targetLanguage, systemPromptOverride, allowStructured, contextTail
        )
        merged.putAll(firstResult)
        val nextContext = extractContextTail(firstHalf, firstResult).ifEmpty { contextTail }
        merged.putAll(
            translateBatchInternal(
                secondHalf, sourceLanguage, targetLanguage, systemPromptOverride, allowStructured, nextContext
            )
        )
        return merged
    }

    private val leadingIndexPrefixRegex = Regex("""^\*{0,2}[№#]?\s*(\d+)\s*[.)]\*{0,2}\s+""")

    private fun parseStructuredTranslations(
        jsonText: String,
        originalTexts: List<String>
    ): Map<String, String>? {
        return try {
            val array = JSONArray(jsonText.trim())
            val byIndex = HashMap<Int, String>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val idx = obj.optInt("index", -1) - 1
                var text = obj.optString("text", "").trim()
                if (idx in originalTexts.indices && text.isNotEmpty()) {
                    // Strip accidental "N. " prefix added by prompts that mention numbered output
                    val match = leadingIndexPrefixRegex.find(text)
                    if (match != null && match.groupValues[1].toIntOrNull() == idx + 1 &&
                        !leadingIndexPrefixRegex.containsMatchIn(originalTexts[idx])
                    ) {
                        text = text.substring(match.value.length).trimStart()
                    }
                    if (text.isNotEmpty()) byIndex[idx] = text
                }
            }
            if (byIndex.size < originalTexts.size) return null
            val result = LinkedHashMap<String, String>(originalTexts.size)
            originalTexts.forEachIndexed { index, original ->
                result[original] = byIndex[index] ?: return null
            }
            result
        } catch (e: Exception) {
            Timber.w("parseStructuredTranslations: parse failed: ${e.message}")
            null
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    private fun sendGeminiRequest(
        systemPrompt: String,
        userText: String,
        apiKey: String,
        structuredOutput: Boolean = false,
    ): okhttp3.Response {
        val model = appPreferences.TRANSLATION_GEMINI_MODEL.value.ifBlank { "gemini-2.5-flash" }
        val generationConfig = JSONObject().apply {
            put("temperature", defaultTemperature)
            put("topP", defaultTopP)
            if (structuredOutput) {
                put("responseMimeType", "application/json")
                put("responseSchema", JSONObject().apply {
                    put("type", "ARRAY")
                    put("items", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("index", JSONObject().put("type", "INTEGER"))
                            put("text", JSONObject().put("type", "STRING"))
                        })
                        put("required", JSONArray().apply {
                            put("index")
                            put("text")
                        })
                    })
                })
            } else {
                put("responseMimeType", "text/plain")
            }
            // Disable thinking overhead on Gemini 2.5 Flash models (2.5 Pro does not support budget 0).
            if (model.startsWith("gemini-2.5-flash")) {
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
            // 0 = let the model decide; only send the field when the user set a cap.
            val cap = maxOutputTokens
            if (cap > 0) put("maxOutputTokens", cap)
        }

        // ✅ safetySettings = BLOCK_NONE for all known categories, including CIVIC_INTEGRITY (added in Gemini 2.x)
        val safetySettings = JSONArray().apply {
            val categories = listOf(
                "HARM_CATEGORY_HARASSMENT",
                "HARM_CATEGORY_HATE_SPEECH",
                "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                "HARM_CATEGORY_DANGEROUS_CONTENT",
                "HARM_CATEGORY_CIVIC_INTEGRITY"
            )
            for (cat in categories) {
                put(JSONObject().apply {
                    put("category", cat)
                    put("threshold", "BLOCK_NONE")
                })
            }
        }

        val jsonBody = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().apply {
                    put(JSONObject().apply { put("text", systemPrompt) })
                })
            })
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply { put("text", userText) })
                    })
                })
            })
            put("generationConfig", generationConfig)
            put("safetySettings", safetySettings)
            // Disable tool use so Gemini only returns translation text.
            put("tools", JSONArray())
        }

        val requestBody = jsonBody.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(getApiEndpoint(apiKey))
            .addHeader("X-Goog-API-Key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(requestBody)
            .build()

        val response = client.newCall(request).execute()
        // Read the body once for lightweight diagnostics, then restore it for downstream parsing.
        val bodyString = response.body.string()
        Timber.d( "sendGeminiRequest: status=${response.code}, bodyPreview=${bodyString.take(160)}")
        val newBody = bodyString.toResponseBody("application/json".toMediaType())
        return response.newBuilder().body(newBody).build()
    }

    private data class GeminiParseResult(
        val text: String,
        val finishReason: String = "STOP",
        val isBlocked: Boolean = false,
    )

    private fun parseGeminiResponse(responseBody: String): GeminiParseResult {
        val trimmed = responseBody.trim()
        // Gemini usually returns JSON, but the parser keeps a plain-text fallback for resilience.
        Timber.d( "parseGeminiResponse: start length=${responseBody.length}")

        // Try the rare array form first.
        if (trimmed.startsWith("[")) {
            try {
                Timber.d( "parseGeminiResponse: trying array format")
                val jsonArray = JSONArray(trimmed)
                var lastFinishReason = "STOP"
                val text = buildString {
                    for (i in 0 until jsonArray.length()) {
                        val chunk = jsonArray.getJSONObject(i)
                        val candidates = chunk.getJSONArray("candidates")
                        if (candidates.length() > 0) {
                            val candidate = candidates.getJSONObject(0)
                            val finish = candidate.optString("finishReason", "STOP")
                            lastFinishReason = finish
                            if (finish == "SAFETY" || finish == "PROHIBITED_CONTENT") continue
                            val parts = candidate.getJSONObject("content").optJSONArray("parts")
                            if (parts != null) {
                                append(extractNonThoughtText(parts))
                            }
                        }
                    }
                }.trim()
                return GeminiParseResult(text = text, finishReason = lastFinishReason)
            } catch (e: Exception) {
                Timber.w( "parseGeminiResponse: array parse failed", e)
            }
        }

        // Then try the standard object form.
        if (trimmed.startsWith("{")) {
            try {
                Timber.d( "parseGeminiResponse: trying object format")
                val jsonResponse = JSONObject(trimmed)

                // Проверка блокировки промпта
                val promptFeedback = jsonResponse.optJSONObject("promptFeedback")
                val blockReason = promptFeedback?.optString("blockReason")
                if (!blockReason.isNullOrEmpty() && blockReason != "BLOCK_REASON_UNSPECIFIED") {
                    Timber.w( "Prompt blocked: $blockReason")
                    return GeminiParseResult(text = "", finishReason = blockReason, isBlocked = true)
                }

                val candidates = jsonResponse.optJSONArray("candidates")
                if (candidates == null) {
                    Timber.w( "parseGeminiResponse: no candidates array in response")
                    return GeminiParseResult(text = "")
                }
                if (candidates.length() == 0) {
                    Timber.w( "parseGeminiResponse: candidates array is empty")
                    return GeminiParseResult(text = "")
                }

                val candidate = candidates.getJSONObject(0)
                val finishReason = candidate.optString("finishReason", "UNKNOWN")
                Timber.d( "parseGeminiResponse: finishReason=$finishReason")
                if (finishReason == "SAFETY" || finishReason == "PROHIBITED_CONTENT") {
                    val finishMessage = candidate.optString("finishMessage", "")
                    Timber.w( "Response blocked by content filter: $finishReason — $finishMessage")
                    return GeminiParseResult(text = "", finishReason = finishReason, isBlocked = true)
                }

                val content = candidate.optJSONObject("content")
                if (content == null) {
                    Timber.w( "parseGeminiResponse: no content in candidate")
                    return GeminiParseResult(text = "", finishReason = finishReason)
                }
                val parts = content.optJSONArray("parts")
                if (parts == null || parts.length() == 0) {
                    Timber.w( "parseGeminiResponse: no parts in content")
                    return GeminiParseResult(text = "", finishReason = finishReason)
                }

                val resultText = extractNonThoughtText(parts).trim()
                Timber.d( "parseGeminiResponse: parsed from JSON, len=${resultText.length}")
                return GeminiParseResult(text = resultText, finishReason = finishReason)

            } catch (e: Exception) {
                Timber.w( "parseGeminiResponse: object parse failed", e)
            }
        }

        // Fall back to the raw body if the API returned plain text.
        Timber.d( "parseGeminiResponse: returning raw trimmed, length=${trimmed.length}, preview=${trimmed.take(200)}")
        return GeminiParseResult(text = trimmed)
    }

    private fun extractNonThoughtText(parts: JSONArray): String {
        return buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val text = part.optString("text", "")
                if (text.isNotEmpty()) append(text)
            }
        }
    }

    class ContentBlockedException(message: String) : IOException(message)

    companion object {
        private const val TAG = "TranslationGemini"
    }
}