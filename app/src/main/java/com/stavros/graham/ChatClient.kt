package com.stavros.graham

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

// Stavrobot ignores the model field and keeps its own model, but the OpenAI-compatible request
// shape requires one, so any name will do.
private const val MODEL_NAME = "graham"

// A turn that kept calling tools would leave the user listening to the waiting tone with no way to
// tell that the turn is stuck, and the bot has no reason to make this many requests in one turn.
private const val MAXIMUM_TURN_REQUESTS = 10

/**
 * The reply of a turn, and the ending tool call it made, if any. An ending call is performed by
 * the caller after the reply has been spoken, not by [ChatClient].
 */
class ChatResult(val reply: String, val ending: EndingToolCall?)

class EndingToolCall(val tool: ChatTool, val arguments: JSONObject)

class ChatClient(private val baseUrl: String, private val apiToken: String) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(120, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()
    private val jsonMediaType = "application/json".toMediaType()

    // The base URL is the bot's public address as the user typed it, so a trailing slash must not
    // produce a doubled slash in the endpoint.
    private val endpointUrl = baseUrl.trimEnd('/') + "/v1/chat/completions"

    fun shutdown() {
        httpClient.dispatcher.executorService.shutdown()
        // Evicting the pool closes the sockets that are still live, and closing a TLS socket writes
        // a close_notify, which StrictMode forbids on the main thread. The callers stop from there,
        // so the eviction gets a thread of its own.
        Thread { httpClient.connectionPool.evictAll() }.start()
    }

    /**
     * Sends [text] to the bot and runs the tools it calls until it answers with no tool calls.
     *
     * The server keeps the conversation's history and reads only the last user message, so each
     * turn starts with that one message rather than the whole conversation. A follow-up request
     * carries the assistant message with its tool calls and one tool message per result, as the
     * OpenAI-compatible protocol requires. [onIntermediateText] receives text that arrives in the
     * same message as tool calls: the user sees it, but only the final reply is spoken.
     */
    suspend fun sendMessage(
        text: String,
        tools: List<ChatTool>,
        onIntermediateText: suspend (String) -> Unit,
    ): ChatResult = withContext(Dispatchers.IO) {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", text))
        if (baseUrl.isBlank()) {
            throw IOException("The Stavrobot base URL is not set in Settings.")
        }

        repeat(MAXIMUM_TURN_REQUESTS) {
            // Stop cancels the turn, and a cancellation can land while the previous request is
            // finishing, so no follow-up is sent for a turn nobody is waiting for.
            currentCoroutineContext().ensureActive()
            val message = requestCompletion(messages, tools)
            val toolCalls = message.optJSONArray("tool_calls")
            // Android's org.json turns a JSON null into the string "null" in optString, and
            // Stavrobot sends content: null on a message that only calls tools.
            val content = if (message.isNull("content")) "" else message.optString("content")
            if (toolCalls == null || toolCalls.length() == 0) {
                return@withContext ChatResult(reply = content, ending = null)
            }
            // A response that ends the conversation is shown as the final reply, so its text is
            // not also shown as an intermediate bubble.
            val hasEndingCall = (0 until toolCalls.length()).any { index ->
                val name = toolCalls.getJSONObject(index).getJSONObject("function").optString("name")
                tools.any { it.name == name && it.endsConversation }
            }
            if (content.isNotBlank() && !hasEndingCall) onIntermediateText(content)
            messages.put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", content)
                    .put("tool_calls", toolCalls),
            )

            var ending: EndingToolCall? = null
            for (index in 0 until toolCalls.length()) {
                val call = toolCalls.getJSONObject(index)
                val function = call.getJSONObject("function")
                val name = function.optString("name")
                val tool = tools.firstOrNull { it.name == name }
                if (tool == null) {
                    // The model can name a tool it was not offered. Reporting it as the result
                    // lets it recover instead of failing a turn the user is waiting on.
                    messages.put(toolResult(call, "Unknown tool: $name"))
                    continue
                }
                val arguments = try {
                    parseArguments(function)
                } catch (exception: JSONException) {
                    messages.put(toolResult(call, "Invalid arguments: ${exception.message}"))
                    continue
                }
                if (tool.endsConversation) {
                    // Only one ending action can follow a turn. Two of them in one response would
                    // be a model mistake, so the first one is the one that counts.
                    if (ending == null) ending = EndingToolCall(tool, arguments)
                    continue
                }
                // A tool changes settings or opens another app, so one that arrives after Stop
                // cancelled the turn must not run.
                currentCoroutineContext().ensureActive()
                messages.put(toolResult(call, runTool(tool, arguments)))
            }

            if (ending != null) {
                // Nothing is sent back: the conversation ends before another request could be
                // heard, so the other tools' results are discarded with it.
                return@withContext ChatResult(reply = content, ending = ending)
            }
        }

        // Reached only when every request of the turn was spent on tool calls.
        throw IOException("The bot kept calling tools")
    }

    private suspend fun requestCompletion(messages: JSONArray, tools: List<ChatTool>): JSONObject {
        val toolsJson = JSONArray()
        for (tool in tools) {
            toolsJson.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", tool.parameters),
                    ),
            )
        }
        val body = JSONObject()
            .put("model", MODEL_NAME)
            .put("stream", false)
            .put("messages", messages)
            .put("tools", toolsJson)

        val request = Request.Builder()
            .url(endpointUrl)
            .header("Authorization", "Bearer $apiToken")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        // enqueue rather than execute, so that Stop cancels the call that is in flight instead of
        // leaving a request of an abandoned turn to finish first.
        return httpClient.newCall(request).awaitBody { response ->
            val responseBody = response.body?.string() ?: ""
            val errorMessage = serverErrorMessage(responseBody)
            if (errorMessage != null) throw IOException(errorMessage)
            if (!response.isSuccessful) throw IOException("Server returned ${response.code}")
            val json = try {
                JSONObject(responseBody)
            } catch (_: JSONException) {
                throw IOException("Server returned an unreadable response")
            }
            json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw IOException("Server returned no message")
        }
    }

    // A tool that fails reports its exception message as its result, so the bot can tell the user
    // what went wrong and carry on with the turn instead of the whole reply being lost.
    private suspend fun runTool(tool: ChatTool, arguments: JSONObject): String =
        try {
            tool.run(arguments)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            exception.message ?: exception.toString()
        }

    private fun parseArguments(function: JSONObject): JSONObject {
        val arguments = function.optString("arguments")
        return if (arguments.isBlank()) JSONObject() else JSONObject(arguments)
    }

    private fun toolResult(call: JSONObject, content: String): JSONObject = JSONObject()
        .put("role", "tool")
        .put("tool_call_id", call.optString("id"))
        .put("content", content)

    // Stavrobot reports a failure as {"error": {"message": …}}, which is more useful to the user
    // than the status code alone.
    private fun serverErrorMessage(responseBody: String): String? =
        try {
            val message = JSONObject(responseBody).getJSONObject("error").opt("message") as? String
            message?.ifBlank { null }
        } catch (_: JSONException) {
            null
        }
}
