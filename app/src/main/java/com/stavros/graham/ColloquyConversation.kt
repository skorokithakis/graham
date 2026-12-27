package com.stavros.graham

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One bubble of the native Colloquy conversation. Replies never offer replay. */
data class ColloquyMessage(
    val id: Int,
    val text: String,
    val isUser: Boolean,
    val isItalic: Boolean = false,
)

/**
 * The displayed conversation of one Colloquy session: committed turns, streaming replies by turn
 * and the current utterance as it replaces the previous `transcript` message.
 *
 * Tool calls and their results are deliberately not part of this model, because the server sends
 * tool wiring separately and raw tool data never appears in the conversation.
 */
internal class ColloquyConversation {
    private val _messages = MutableStateFlow<List<ColloquyMessage>>(emptyList())
    val messages: StateFlow<List<ColloquyMessage>> = _messages.asStateFlow()

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    private var nextMessageId = 0
    private val replyMessageIds = mutableMapOf<Int, Int>()

    fun addMessage(text: String, isUser: Boolean, isItalic: Boolean = false): Int {
        val id = nextMessageId++
        _messages.value = _messages.value + ColloquyMessage(
            id = id,
            text = text,
            isUser = isUser,
            isItalic = isItalic,
        )
        return id
    }

    fun clearMessages() {
        _messages.value = emptyList()
        _liveTranscript.value = ""
        replyMessageIds.clear()
    }

    fun resetForSession() {
        _liveTranscript.value = ""
        replyMessageIds.clear()
    }

    fun onTranscript(stable: String, provisional: String) {
        _liveTranscript.value = stable + provisional
    }

    fun onTurnSubmitted(text: String, source: ColloquyTurnSource) {
        if (source == ColloquyTurnSource.SPEECH) _liveTranscript.value = ""
        if (source != ColloquyTurnSource.TOOL && text.isNotEmpty()) {
            addMessage(text, isUser = true)
        }
    }

    fun onReplyDelta(turn: Int, text: String) {
        if (text.isEmpty()) return
        val existingId = replyMessageIds[turn]
        if (existingId == null) {
            replyMessageIds[turn] = addMessage(text, isUser = false)
        } else {
            val current = _messages.value
            val index = current.indexOfFirst { message -> message.id == existingId }
            if (index == -1) return
            _messages.value = current.toMutableList().also { list ->
                val message = list[index]
                list[index] = message.copy(text = message.text + text)
            }
        }
    }
}
