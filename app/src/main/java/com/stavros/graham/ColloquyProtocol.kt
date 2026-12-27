package com.stavros.graham

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// The contract caps a client audio frame at 64 KiB. The capture side sends 20 to 100 ms chunks,
// far below this, and the limit only stops a wrong caller from putting a huge frame on the socket.
internal const val COLLOQUY_MAXIMUM_AUDIO_FRAME_BYTES = 64 * 1024

// A server audio frame starts with a four-byte big-endian segment identifier and the rest is
// 24 kHz mono signed 16-bit little-endian PCM.
private const val AUDIO_FRAME_HEADER_BYTES = 4

/** One OpenAI function tool declared to Colloquy before the first input of a session. */
class ColloquyTool(
    val name: String,
    val description: String,
    val parameters: JSONObject,
) {
    internal fun toJson(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", description)
                .put("parameters", parameters),
        )
}

/** One call from a `tool.calls` message, with `arguments` kept as the JSON string the server sent. */
data class ColloquyToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

/** One result of a pending tool call batch, to be sent once as a `tool.results` message. */
data class ColloquyToolResult(
    val id: String,
    val content: String,
)

enum class ColloquyErrorComponent(internal val wireName: String) {
    RECOGNIZER("recognizer"),
    SYNTHESIZER("synthesizer"),
    RESPONDER("responder"),
    SESSION("session"),
    ;

    internal companion object {
        fun fromWireName(value: String): ColloquyErrorComponent? =
            entries.firstOrNull { component -> component.wireName == value }
    }
}

enum class ColloquyTurnSource(internal val wireName: String) {
    SPEECH("speech"),
    TYPED("typed"),
    TOOL("tool"),
    ;

    internal companion object {
        fun fromWireName(value: String): ColloquyTurnSource? =
            entries.firstOrNull { source -> source.wireName == value }
    }
}

internal sealed interface ColloquyServerMessage {
    data object SessionReady : ColloquyServerMessage

    data class Transcript(val stable: String, val provisional: String) : ColloquyServerMessage

    data class TurnSubmitted(
        val turn: Int,
        val text: String,
        val source: ColloquyTurnSource,
    ) : ColloquyServerMessage

    data class ReplyDelta(val turn: Int, val text: String) : ColloquyServerMessage

    data class ToolCalls(val turn: Int, val calls: List<ColloquyToolCall>) : ColloquyServerMessage

    data class ReplyEnd(val turn: Int) : ColloquyServerMessage

    data class ReplySpoken(val turn: Int) : ColloquyServerMessage

    data class SegmentStart(val turn: Int, val segment: Int, val text: String) : ColloquyServerMessage

    data class SegmentEnd(val segment: Int) : ColloquyServerMessage

    data object PlaybackResume : ColloquyServerMessage

    data class PlaybackCancel(val throughSegment: Int) : ColloquyServerMessage

    data class Error(val component: ColloquyErrorComponent, val message: String) : ColloquyServerMessage
}

internal class ColloquyProtocolException(message: String) : Exception(message)

internal data class ColloquyAudioFrame(val segment: Int, val pcm: ByteArray)

/**
 * Validates the tools and returns the single `tools.declare` message to send, or null when there
 * are no tools to declare. Validation happens before any connection is opened because a second
 * or invalid declaration is a session error on the server.
 */
internal fun colloquyToolsDeclarationJson(tools: List<ColloquyTool>): String? {
    if (tools.isEmpty()) return null
    require(tools.all { tool -> tool.name.isNotBlank() }) { "Colloquy tool name must not be empty" }
    require(tools.map { tool -> tool.name }.toSet().size == tools.size) {
        "Colloquy tool names must be unique"
    }
    val declarations = JSONArray()
    tools.forEach { tool -> declarations.put(tool.toJson()) }
    return JSONObject()
        .put("type", "tools.declare")
        .put("data", JSONObject().put("tools", declarations))
        .toString()
}

private fun clientMessage(type: String, data: JSONObject? = null): String =
    JSONObject().put("type", type).apply {
        if (data != null) put("data", data)
    }.toString()

internal fun colloquyInputTextMessage(text: String): String =
    clientMessage("input.text", JSONObject().put("text", text))

internal fun colloquySpeechStartedMessage(): String = clientMessage("speech.started")

internal fun colloquySpeechEndedMessage(): String = clientMessage("speech.ended")

internal fun colloquyPlaybackProgressMessage(
    segment: Int,
    playedMilliseconds: Long,
    finished: Boolean,
): String = clientMessage(
    "playback.progress",
    JSONObject()
        .put("segment", segment)
        .put("playedMilliseconds", playedMilliseconds)
        .put("finished", finished),
)

internal fun colloquyToolResultsMessage(results: List<ColloquyToolResult>): String {
    val resultArray = JSONArray()
    results.forEach { result ->
        resultArray.put(JSONObject().put("id", result.id).put("content", result.content))
    }
    return clientMessage("tool.results", JSONObject().put("results", resultArray))
}

private fun requireData(root: JSONObject, type: String): JSONObject =
    root.optJSONObject("data")
        ?: throw ColloquyProtocolException("Colloquy $type message has no data")

private fun requirePositive(value: Int, name: String): Int {
    if (value < 1) throw ColloquyProtocolException("Colloquy message has an invalid $name")
    return value
}

private fun requireNonNegative(value: Int, name: String): Int {
    if (value < 0) throw ColloquyProtocolException("Colloquy message has an invalid $name")
    return value
}

/**
 * Parses one server text frame. An unknown message type returns null so a newer server message is
 * ignored instead of ending a live session; a known type with missing or wrong fields throws.
 */
internal fun parseColloquyServerMessage(text: String): ColloquyServerMessage? {
    val root = try {
        JSONObject(text)
    } catch (exception: JSONException) {
        throw ColloquyProtocolException("Colloquy sent malformed JSON")
    }
    val type = try {
        root.getString("type")
    } catch (exception: JSONException) {
        throw ColloquyProtocolException("Colloquy sent a message without a type")
    }

    return try {
        when (type) {
            "session.ready" -> ColloquyServerMessage.SessionReady
            "transcript" -> {
                val data = requireData(root, type)
                ColloquyServerMessage.Transcript(
                    stable = data.getString("stable"),
                    provisional = data.getString("provisional"),
                )
            }
            "turn.submitted" -> {
                val data = requireData(root, type)
                val sourceName = data.getString("source")
                val source = ColloquyTurnSource.fromWireName(sourceName)
                    ?: throw ColloquyProtocolException("Colloquy message has an invalid source")
                ColloquyServerMessage.TurnSubmitted(
                    turn = requirePositive(data.getInt("turn"), "turn"),
                    text = data.getString("text"),
                    source = source,
                )
            }
            "reply.delta" -> {
                val data = requireData(root, type)
                ColloquyServerMessage.ReplyDelta(
                    turn = requirePositive(data.getInt("turn"), "turn"),
                    text = data.getString("text"),
                )
            }
            "tool.calls" -> {
                val data = requireData(root, type)
                val callsArray = data.getJSONArray("calls")
                val calls = buildList {
                    for (index in 0 until callsArray.length()) {
                        val call = callsArray.getJSONObject(index)
                        add(
                            ColloquyToolCall(
                                id = call.getString("id"),
                                name = call.getString("name"),
                                arguments = call.getString("arguments"),
                            ),
                        )
                    }
                }
                val ids = calls.map { call -> call.id }
                if (ids.any { id -> id.isEmpty() } || ids.toSet().size != ids.size) {
                    throw ColloquyProtocolException("Colloquy message has invalid tool calls")
                }
                ColloquyServerMessage.ToolCalls(
                    turn = requirePositive(data.getInt("turn"), "turn"),
                    calls = calls,
                )
            }
            "reply.end" -> {
                val data = requireData(root, type)
                ColloquyServerMessage.ReplyEnd(requirePositive(data.getInt("turn"), "turn"))
            }
            "reply.spoken" -> {
                val data = requireData(root, type)
                ColloquyServerMessage.ReplySpoken(requirePositive(data.getInt("turn"), "turn"))
            }
            "segment.start" -> {
                val data = requireData(root, type)
                ColloquyServerMessage.SegmentStart(
                    turn = requirePositive(data.getInt("turn"), "turn"),
                    segment = requirePositive(data.getInt("segment"), "segment"),
                    text = data.getString("text"),
                )
            }
            "segment.end" -> {
                val data = requireData(root, type)
                ColloquyServerMessage.SegmentEnd(
                    segment = requirePositive(data.getInt("segment"), "segment"),
                )
            }
            "playback.resume" -> ColloquyServerMessage.PlaybackResume
            "playback.cancel" -> {
                val data = requireData(root, type)
                ColloquyServerMessage.PlaybackCancel(
                    throughSegment = requireNonNegative(data.getInt("throughSegment"), "throughSegment"),
                )
            }
            "error" -> {
                val data = requireData(root, type)
                val componentName = data.getString("component")
                val component = ColloquyErrorComponent.fromWireName(componentName)
                    ?: throw ColloquyProtocolException("Colloquy error has an invalid component")
                ColloquyServerMessage.Error(
                    component = component,
                    message = data.getString("message"),
                )
            }
            else -> null
        }
    } catch (exception: JSONException) {
        throw ColloquyProtocolException("Colloquy sent a malformed $type message")
    }
}

internal fun parseColloquyAudioFrame(bytes: ByteArray): ColloquyAudioFrame {
    if (bytes.size < AUDIO_FRAME_HEADER_BYTES) {
        throw ColloquyProtocolException("Colloquy sent a short audio frame")
    }
    val segment = ((bytes[0].toInt() and 0xFF) shl 24) or
        ((bytes[1].toInt() and 0xFF) shl 16) or
        ((bytes[2].toInt() and 0xFF) shl 8) or
        (bytes[3].toInt() and 0xFF)
    if (segment < 1) throw ColloquyProtocolException("Colloquy audio frame has an invalid segment")
    if ((bytes.size - AUDIO_FRAME_HEADER_BYTES) % 2 != 0) {
        throw ColloquyProtocolException("Colloquy sent an odd-length PCM frame")
    }
    return ColloquyAudioFrame(segment, bytes.copyOfRange(AUDIO_FRAME_HEADER_BYTES, bytes.size))
}
