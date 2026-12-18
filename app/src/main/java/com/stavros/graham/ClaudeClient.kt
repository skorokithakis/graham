package com.stavros.graham

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val ANTHROPIC_VERSION = "2023-06-01"

// The answer is read aloud by Gemini in a short turn, so an essay would only delay the user.
private const val MAXIMUM_TOKENS = 1024

// A search-heavy question can take a while, so the timeout matches the chat client's rather than
// the faster Symphony calls'.
private const val REQUEST_TIMEOUT_SECONDS = 120L

// A question that needs a search should finish in a few rounds; past that the API is pausing an
// unusually long turn and the user is better told than kept waiting on the waiting tone.
private const val MAXIMUM_PAUSE_TURN_CONTINUATIONS = 3

// The web search tool has a small cap because the answer is
// meant to be brief and each search adds latency and cost. Direct callers skip dynamic filtering,
// which the API otherwise defaults this version to and which some models reject.
private const val WEB_SEARCH_TOOL_TYPE = "web_search_20260318"
private const val MAXIMUM_WEB_SEARCH_USES = 3

// The range of printable ASCII characters, without the space. The key travels as an HTTP header,
// where a control character or anything outside ASCII makes the request invalid, and OkHttp
// refuses such a header with an exception that includes the value.
private const val PRINTABLE_ASCII_FIRST = 0x21
private const val PRINTABLE_ASCII_LAST = 0x7E

private const val INVALID_KEY_MESSAGE = "Invalid Anthropic API key"

// The path added to the base URL setting, which may point at the API directly or at a proxy that
// forwards the same path, including a plain-http local proxy.
private const val MESSAGES_PATH = "/v1/messages"

private const val INVALID_BASE_URL_MESSAGE = "Invalid Anthropic base URL"

// Claude's text is handed to Gemini to read aloud, and the Live system instruction also forbids
// Markdown in speech; asking here keeps the answer short even though citations and search results
// are not forwarded.
private const val CLAUDE_SYSTEM_PROMPT =
    "You answer questions for a voice assistant that reads your answer aloud. Reply briefly in " +
        "plain spoken prose, without Markdown, lists, bullet points or headings. Use web search " +
        "when the answer needs current information or facts you are not sure of."

/**
 * The Anthropic Messages API, for Live mode's `ask_claude` tool.
 *
 * One question is one turn: the request always carries the web search server tool, and a
 * `pause_turn` response is continued by resending the paused assistant content unchanged, as the
 * API requires. Only the text blocks of the final response are concatenated into the answer. The
 * API key is only ever put in the `x-api-key` header, never in a URL or a log.
 *
 * @param apiKey the Anthropic API key from Settings, already known to be non-blank.
 * @param model the Claude model name from Settings, sent unchanged with no alias resolution.
 * @param baseUrl the Anthropic API base URL from Settings; trailing slashes are trimmed and
 * `/v1/messages` is appended. Http and https are accepted, since a local proxy may be plain http.
 */
class ClaudeClient(
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String,
) {
    // Redirects are not followed, so the API key cannot be carried to another host by a 3xx from
    // the API, which answers the messages path itself. Connection failures are not retried either:
    // every response is paid for and may have already reached the API, and the request body is
    // one-shot as well so OkHttp cannot replay it for any other reason.
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json".toMediaType()

    fun shutdown() {
        httpClient.dispatcher.executorService.shutdown()
        // Evicting the pool closes the sockets that are still live, and closing a TLS socket writes
        // a close_notify, which StrictMode forbids on the main thread. The callers stop from there,
        // so the eviction gets a thread of its own.
        Thread { httpClient.connectionPool.evictAll() }.start()
    }

    /**
     * Sends [question] to Claude and returns the text answer to be read back to the user.
     *
     * A `pause_turn` stop reason means the server-side search loop was paused, so the paused
     * assistant content is appended unchanged and the request is repeated. After
     * [MAXIMUM_PAUSE_TURN_CONTINUATIONS] continuations the request fails instead of looping.
     */
    suspend fun ask(question: String): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() ||
            apiKey.any { character -> character.code !in PRINTABLE_ASCII_FIRST..PRINTABLE_ASCII_LAST }
        ) {
            throw IOException(INVALID_KEY_MESSAGE)
        }
        val url = messagesUrl()
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", question))
        askUntilComplete(url, messages)
    }

    private fun messagesUrl(): HttpUrl =
        (baseUrl.trim().trimEnd('/') + MESSAGES_PATH).toHttpUrlOrNull()
            ?: throw IOException(INVALID_BASE_URL_MESSAGE)

    private suspend fun askUntilComplete(url: HttpUrl, messages: JSONArray): String {
        var continuations = 0
        while (true) {
            val response = requestMessage(url, messages)
            val content = response.optJSONArray("content")
                ?: throw IOException("Claude returned no content")
            when (response.optString("stop_reason")) {
                "max_tokens" -> throw IOException("Claude's answer was cut off")
                "pause_turn" -> {
                    if (continuations >= MAXIMUM_PAUSE_TURN_CONTINUATIONS) {
                        throw IOException("Claude kept pausing its answer")
                    }
                    messages.put(JSONObject().put("role", "assistant").put("content", content))
                    continuations++
                }
                else -> return textOf(content)
            }
        }
    }

    private fun oneShotJsonBody(json: String): RequestBody {
        val bytes = json.toByteArray(Charsets.UTF_8)
        return object : RequestBody() {
            override fun contentType() = jsonMediaType

            override fun contentLength(): Long = bytes.size.toLong()

            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }

            override fun isOneShot(): Boolean = true
        }
    }

    private suspend fun requestMessage(url: HttpUrl, messages: JSONArray): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", MAXIMUM_TOKENS)
            .put("system", CLAUDE_SYSTEM_PROMPT)
            .put("messages", messages)
            .put(
                "tools",
                JSONArray().put(
                    JSONObject()
                        .put("type", WEB_SEARCH_TOOL_TYPE)
                        .put("name", "web_search")
                        .put("max_uses", MAXIMUM_WEB_SEARCH_USES)
                        .put("allowed_callers", JSONArray().put("direct")),
                ),
            )
        val request = Request.Builder()
            .url(url)
            .header("x-api-key", apiKey)
            .header("anthropic-version", ANTHROPIC_VERSION)
            .post(oneShotJsonBody(body.toString()))
            .build()
        return httpClient.newCall(request).awaitBody { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(claudeErrorMessage(response.code, responseBody))
            }
            try {
                JSONObject(responseBody)
            } catch (_: JSONException) {
                throw IOException("Claude returned an unreadable response")
            }
        }
    }

    // The spaces between blocks are kept as one separator so two adjacent text blocks do not run
    // together when they are read aloud.
    private fun textOf(content: JSONArray): String {
        val parts = (0 until content.length()).mapNotNull { index ->
            val block = content.optJSONObject(index) ?: return@mapNotNull null
            if (block.optString("type") != "text") return@mapNotNull null
            (block.opt("text") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (parts.isEmpty()) throw IOException("Claude returned no answer")
        return parts.joinToString(" ")
    }

    // The Messages API reports a failure as {"error": {"type": …, "message": …}}, which is more
    // useful to the user than the status code alone.
    private fun claudeErrorMessage(code: Int, responseBody: String): String {
        val message = try {
            JSONObject(responseBody).optJSONObject("error")?.opt("message") as? String
        } catch (_: JSONException) {
            null
        }
        return message?.takeIf { it.isNotBlank() } ?: "Claude answered $code"
    }
}
