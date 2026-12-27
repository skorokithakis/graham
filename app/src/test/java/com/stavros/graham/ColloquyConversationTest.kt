package com.stavros.graham

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColloquyConversationTest {
    @Test
    fun transcriptReplacesTheWholeUtteranceAndSpeechTurnCommitsIt() {
        val conversation = ColloquyConversation()

        conversation.onTranscript("hello", " wor")
        assertEquals("hello wor", conversation.liveTranscript.value)
        conversation.onTranscript("hello world", "")
        assertEquals("hello world", conversation.liveTranscript.value)

        conversation.onTurnSubmitted("hello world", ColloquyTurnSource.SPEECH)
        assertEquals("", conversation.liveTranscript.value)
        assertEquals(
            listOf(ColloquyMessage(0, "hello world", isUser = true)),
            conversation.messages.value,
        )
    }

    @Test
    fun toolTurnsNeverBecomeMessagesOrRawToolData() {
        val conversation = ColloquyConversation()

        conversation.onTurnSubmitted("", ColloquyTurnSource.TOOL)
        conversation.onTurnSubmitted("typed question", ColloquyTurnSource.TYPED)
        conversation.onReplyDelta(2, "answer")

        assertEquals(
            listOf(
                ColloquyMessage(0, "typed question", isUser = true),
                ColloquyMessage(1, "answer", isUser = false),
            ),
            conversation.messages.value,
        )
    }

    @Test
    fun replyDeltasAccumulatePerTurnEvenAfterInterruption() {
        val conversation = ColloquyConversation()

        conversation.onReplyDelta(1, "first ")
        conversation.onReplyDelta(2, "second ")
        conversation.onReplyDelta(1, "reply")
        conversation.onReplyDelta(1, " interrupted")
        conversation.onReplyDelta(2, "reply")

        val messages = conversation.messages.value
        assertEquals(2, messages.size)
        assertEquals("first reply interrupted", messages[0].text)
        assertEquals("second reply", messages[1].text)
        assertTrue(messages.all { message -> !message.isUser })
    }

    @Test
    fun resetForSessionKeepsHistoryButStartsFreshTurnReplies() {
        val conversation = ColloquyConversation()
        conversation.onTranscript("old", "")
        conversation.onReplyDelta(1, "old reply")

        conversation.resetForSession()
        assertEquals("", conversation.liveTranscript.value)
        assertEquals(1, conversation.messages.value.size)

        conversation.onReplyDelta(1, "new reply")
        assertEquals(
            listOf("old reply", "new reply"),
            conversation.messages.value.map { message -> message.text },
        )
    }
}
