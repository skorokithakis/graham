package com.stavros.graham

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val INTEGRATION_ADDRESS = "https://colloquy.example"
private const val INTEGRATION_TOKEN = "synthetic-test-token-0123456789abcdef"

private class IntegrationConnection : ColloquyTransportConnection {
    val textFrames = mutableListOf<String>()
    val binaryFrames = mutableListOf<ByteArray>()
    var closeCount = 0
    var cancelCount = 0

    override fun sendText(text: String): Boolean {
        textFrames.add(text)
        return true
    }

    override fun sendBinary(bytes: ByteArray): Boolean {
        binaryFrames.add(bytes.copyOf())
        return true
    }

    override fun close() {
        closeCount++
    }

    override fun cancel() {
        cancelCount++
    }
}

private class IntegrationTransport : ColloquyTransport {
    val connection = IntegrationConnection()
    lateinit var listener: ColloquyTransportListener

    override fun open(
        request: ColloquyConnectionRequest,
        listener: ColloquyTransportListener,
    ): ColloquyTransportConnection {
        this.listener = listener
        return connection
    }
}

private class IntegrationAudioSink(override val bufferSizeBytes: Int) : ColloquyAudioSink {
    val output = ByteArrayOutputStream()
    var headFrames = 0L
    var pauseCalls = 0
    var resumeCalls = 0
    val discarded = mutableListOf<Boolean>()

    override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
        output.write(bytes, offset, length)
        return length
    }

    override fun playbackHeadFrames(): Long = headFrames

    override fun pause() {
        pauseCalls++
    }

    override fun resume() {
        resumeCalls++
    }

    override fun discardBuffered(remainPaused: Boolean) {
        discarded.add(remainPaused)
    }

    override fun setSpeechSpeed(speed: Float): Boolean = true

    override fun release() {}
}

private fun integrationParameters(): JSONObject =
    JSONObject().put("type", "object").put("properties", JSONObject())

private fun integrationTool(name: String, run: suspend (JSONObject) -> String): ColloquyToolDefinition =
    ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = name,
            description = "Synthetic $name.",
            parameters = integrationParameters(),
        ),
        run = run,
    )

private fun integrationPcm(byteCount: Int, seed: Int): ByteArray =
    ByteArray(byteCount) { index -> ((index * 7 + seed) and 0xFF).toByte() }

private fun integrationAudioFrame(segment: Int, pcm: ByteArray): ByteArray {
    val frame = ByteArray(4 + pcm.size)
    frame[0] = (segment ushr 24).toByte()
    frame[1] = (segment ushr 16).toByte()
    frame[2] = (segment ushr 8).toByte()
    frame[3] = segment.toByte()
    pcm.copyInto(frame, 4)
    return frame
}

/**
 * Wires the real session, tool coordinator and playback engine together the way the view model does,
 * with only the socket, audio output and tool implementations replaced by synthetic fakes.
 */
private class IntegrationFixture(
    definitions: List<ColloquyToolDefinition>,
    release: suspend () -> Boolean = { true },
) {
    val transport = IntegrationTransport()
    val sink = IntegrationAudioSink(bufferSizeBytes = 4800)
    val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)
    val events = mutableListOf<String>()
    val progressEvents = mutableListOf<ColloquyPlaybackEvent.Progress>()
    val resultBatches = mutableListOf<List<ColloquyToolResult>>()
    val callbacks = ArrayDeque<() -> Unit>()
    var releaseCount = 0

    lateinit var session: ColloquySession
    lateinit var tools: ColloquyTools

    private val listener = object : ColloquySessionListener {
        private fun dispatch(action: () -> Unit) {
            callbacks.addLast(action)
        }

        override fun onReady() = dispatch { events.add("ready") }

        override fun onTranscript(stable: String, provisional: String) = dispatch {
            events.add("transcript:$stable|$provisional")
        }

        override fun onTurnSubmitted(turn: Int, text: String, source: ColloquyTurnSource) = dispatch {
            events.add("turn:$turn:${source.name}:$text")
        }

        override fun onReplyDelta(turn: Int, text: String) = dispatch {
            events.add("delta:$turn:$text")
        }

        override fun onToolCalls(turn: Int, calls: List<ColloquyToolCall>) = dispatch {
            events.add("calls:$turn:" + calls.joinToString(",") { call -> call.id })
            tools.onToolCalls(turn, calls)
        }

        override fun onReplyEnd(turn: Int) = dispatch {
            events.add("end:$turn")
        }

        override fun onReplySpoken(turn: Int) = dispatch {
            events.add("spoken:$turn")
            tools.onReplySpoken(turn)
        }

        override fun onSegmentStart(turn: Int, segment: Int, text: String) = dispatch {
            events.add("segment:$turn:$segment")
            dispatchPlaybackEvents(engine.segmentStart(turn, segment))
        }

        override fun onSegmentEnd(segment: Int) = dispatch {
            events.add("segmentEnd:$segment")
            dispatchPlaybackEvents(engine.segmentEnd(segment))
        }

        override fun onAudio(segment: Int, pcm: ByteArray) = dispatch {
            events.add("audio:$segment:${pcm.size}")
            dispatchPlaybackEvents(engine.addAudio(segment, pcm))
        }

        override fun onPlaybackResume() = dispatch {
            events.add("resume")
            dispatchPlaybackEvents(engine.resume())
        }

        override fun onPlaybackCancel(throughSegment: Int) = dispatch {
            events.add("cancel:$throughSegment")
            dispatchPlaybackEvents(engine.cancel(throughSegment))
        }

        override fun onError(component: ColloquyErrorComponent, message: String) = dispatch {
            events.add("error:${component.name}:$message")
        }

        override fun onClosed(reason: ColloquyCloseReason) = dispatch {
            events.add("closed:${reason::class.simpleName}")
        }
    }

    init {
        session = ColloquySession(
            request = colloquyConnectionRequest(INTEGRATION_ADDRESS, INTEGRATION_TOKEN),
            declarationJson = colloquyToolsDeclarationJson(
                definitions.map { definition -> definition.declaration },
            ),
            listener = listener,
            transport = transport,
        )
        tools = ColloquyTools.fromDefinitions(
            definitions = definitions,
            scope = CoroutineScope(Dispatchers.Unconfined),
            sendToolResults = { results ->
                val accepted = session.sendToolResults(results)
                if (accepted) resultBatches.add(results.toList())
                accepted
            },
            releaseSession = {
                releaseCount++
                events.add("release")
                release()
            },
            onEndingFailure = { message -> events.add("failure:$message") },
        )
    }

    fun sendReady() {
        deliverText("""{"type":"session.ready"}""")
    }

    fun drain() {
        while (callbacks.isNotEmpty()) {
            callbacks.removeFirst().invoke()
        }
    }

    fun deliverText(text: String) {
        transport.listener.onMessage(text)
        drain()
    }

    fun deliverAudio(segment: Int, pcm: ByteArray) {
        transport.listener.onBinary(integrationAudioFrame(segment, pcm))
        drain()
    }

    fun pumpUntilIdle() {
        var calls = 0
        while (calls < 10_000) {
            val outcome = engine.pump()
            dispatchPlaybackEvents(outcome.events)
            calls++
            if (!outcome.wrote) return
        }
        throw AssertionError("Playback pump did not settle")
    }

    fun poll(nowMillis: Long) {
        dispatchPlaybackEvents(engine.poll(nowMillis))
    }

    fun clientMessageTypes(): List<String> =
        transport.connection.textFrames.map { frame -> JSONObject(frame).getString("type") }

    fun resultFrames(): List<JSONObject> =
        transport.connection.textFrames
            .map { frame -> JSONObject(frame) }
            .filter { message -> message.getString("type") == "tool.results" }

    private fun dispatchPlaybackEvents(playbackEvents: List<ColloquyPlaybackEvent>) {
        playbackEvents.forEach { event ->
            when (event) {
                is ColloquyPlaybackEvent.Progress -> {
                    progressEvents.add(event)
                    events.add("progress:${event.segment}:${event.playedMilliseconds}:${event.finished}")
                    check(session.sendPlaybackProgress(event.segment, event.playedMilliseconds, event.finished))
                }
                is ColloquyPlaybackEvent.Error -> events.add("playback-error:${event.message}")
            }
        }
    }
}

class ColloquyIntegrationTest {
    @Test
    fun quickToolResultDuringPlaybackIsSentOnceWithoutInterruptingAudio() {
        val fixture = IntegrationFixture(
            definitions = listOf(
                integrationTool("clock") { "12:00" },
            ),
        )
        fixture.sendReady()
        assertEquals(listOf("tools.declare"), fixture.clientMessageTypes())

        val firstPcm = integrationPcm(1920, seed = 1)
        val secondPcm = integrationPcm(960, seed = 2)

        fixture.deliverText(
            """{"type":"turn.submitted","data":{"turn":1,"text":"what time","source":"speech"}}""",
        )
        fixture.deliverText("""{"type":"reply.delta","data":{"turn":1,"text":"It is "}}""")
        fixture.deliverText(
            """{"type":"segment.start","data":{"turn":1,"segment":1,"text":"It is"}}""",
        )
        fixture.deliverAudio(1, firstPcm)
        fixture.pumpUntilIdle()
        fixture.poll(nowMillis = 0)
        assertEquals(
            listOf(ColloquyPlaybackEvent.Progress(1, 0, false)),
            fixture.progressEvents,
        )
        val outputBeforeTool = fixture.sink.output.toByteArray().size
        assertTrue(outputBeforeTool > 0)

        fixture.deliverText(
            """{"type":"tool.calls","data":{"turn":1,"calls":[{"id":"clock-1","name":"clock","arguments":"{}"}]}}""",
        )
        val resultFrames = fixture.resultFrames()
        assertEquals(1, resultFrames.size)
        val results = resultFrames.single().getJSONObject("data").getJSONArray("results")
        assertEquals(1, results.length())
        assertEquals("clock-1", results.getJSONObject(0).getString("id"))
        assertEquals("12:00", results.getJSONObject(0).getString("content"))

        assertEquals(0, fixture.sink.pauseCalls)
        assertEquals(0, fixture.sink.resumeCalls)
        assertTrue(fixture.sink.discarded.isEmpty())
        assertEquals(outputBeforeTool, fixture.sink.output.toByteArray().size)
        assertFalse(fixture.clientMessageTypes().contains("speech.started"))
        assertFalse(fixture.clientMessageTypes().contains("playback.cancel"))

        fixture.deliverText("""{"type":"reply.delta","data":{"turn":1,"text":"12:00."}}""")
        fixture.deliverAudio(1, secondPcm)
        fixture.pumpUntilIdle()
        fixture.deliverText("""{"type":"segment.end","data":{"segment":1}}""")
        fixture.deliverText("""{"type":"reply.end","data":{"turn":1}}""")
        fixture.sink.headFrames = fixture.sink.output.toByteArray().size / 2L
        fixture.poll(nowMillis = 1_000)
        fixture.deliverText("""{"type":"reply.spoken","data":{"turn":1}}""")

        assertArrayEquals(firstPcm + secondPcm, fixture.sink.output.toByteArray())
        assertEquals(
            listOf(
                ColloquyPlaybackEvent.Progress(1, 0, false),
                ColloquyPlaybackEvent.Progress(1, 60, true),
            ),
            fixture.progressEvents,
        )
        assertEquals(
            listOf("delta:1:It is ", "delta:1:12:00."),
            fixture.events.filter { event -> event.startsWith("delta:") },
        )
        assertTrue(fixture.events.contains("spoken:1"))
        assertEquals(0, fixture.releaseCount)
        assertEquals(1, fixture.resultBatches.size)
        assertEquals(1, fixture.resultFrames().size)
        assertEquals(
            2,
            fixture.clientMessageTypes().count { type -> type == "playback.progress" },
        )
        val progressMessages = fixture.transport.connection.textFrames
            .map { frame -> JSONObject(frame) }
            .filter { message -> message.getString("type") == "playback.progress" }
        val finished = progressMessages.last()
        assertEquals(1, finished.getJSONObject("data").getInt("segment"))
        assertEquals(60L, finished.getJSONObject("data").getLong("playedMilliseconds"))
        assertTrue(finished.getJSONObject("data").getBoolean("finished"))
        assertTrue(fixture.transport.connection.binaryFrames.isEmpty())
        assertFalse(fixture.clientMessageTypes().contains("playback.cancel"))
        assertFalse(fixture.clientMessageTypes().contains("speech.started"))
        assertFalse(fixture.clientMessageTypes().contains("speech.ended"))
    }

    @Test
    fun delayedToolResultAfterReplySpokenDoesNotInterruptAnotherTurn() {
        val gate = CompletableDeferred<Unit>()
        var toolRuns = 0
        val fixture = IntegrationFixture(
            definitions = listOf(
                integrationTool("slow") {
                    toolRuns++
                    gate.await()
                    "late result"
                },
            ),
        )
        fixture.sendReady()

        val firstPcm = integrationPcm(1920, seed = 3)
        val secondPcm = integrationPcm(960, seed = 4)
        val thirdPcm = integrationPcm(960, seed = 5)

        fixture.deliverText(
            """{"type":"turn.submitted","data":{"turn":1,"text":"what time","source":"speech"}}""",
        )
        fixture.deliverText("""{"type":"reply.delta","data":{"turn":1,"text":"One moment."}}""")
        fixture.deliverText(
            """{"type":"tool.calls","data":{"turn":1,"calls":[{"id":"slow-1","name":"slow","arguments":"{}"}]}}""",
        )
        fixture.deliverText("""{"type":"reply.end","data":{"turn":1}}""")
        fixture.deliverText("""{"type":"reply.spoken","data":{"turn":1}}""")
        assertEquals(1, toolRuns)
        assertTrue(fixture.resultFrames().isEmpty())
        assertTrue(fixture.events.contains("spoken:1"))

        assertTrue(fixture.session.sendText("and today?"))
        fixture.deliverText(
            """{"type":"turn.submitted","data":{"turn":2,"text":"and today?","source":"typed"}}""",
        )
        fixture.deliverText("""{"type":"reply.delta","data":{"turn":2,"text":"Today is"}}""")
        fixture.deliverText(
            """{"type":"segment.start","data":{"turn":2,"segment":1,"text":"Today is"}}""",
        )
        fixture.deliverAudio(1, firstPcm)
        fixture.pumpUntilIdle()
        fixture.poll(nowMillis = 0)
        val outputBeforeResult = fixture.sink.output.toByteArray().size

        gate.complete(Unit)
        fixture.drain()
        val resultFramesAtGate = fixture.resultFrames()
        assertEquals(1, resultFramesAtGate.size)
        val results = resultFramesAtGate.single().getJSONObject("data").getJSONArray("results")
        assertEquals(1, results.length())
        assertEquals("slow-1", results.getJSONObject(0).getString("id"))
        assertEquals("late result", results.getJSONObject(0).getString("content"))
        assertEquals(1, toolRuns)
        assertEquals(outputBeforeResult, fixture.sink.output.toByteArray().size)
        assertEquals(0, fixture.sink.pauseCalls)
        assertEquals(0, fixture.sink.resumeCalls)
        assertTrue(fixture.sink.discarded.isEmpty())
        assertFalse(fixture.clientMessageTypes().contains("speech.started"))
        assertFalse(fixture.clientMessageTypes().contains("playback.cancel"))

        fixture.deliverText("""{"type":"reply.delta","data":{"turn":2,"text":" Wednesday."}}""")
        fixture.deliverAudio(1, secondPcm)
        fixture.pumpUntilIdle()
        fixture.deliverText("""{"type":"segment.end","data":{"segment":1}}""")
        fixture.deliverText("""{"type":"reply.end","data":{"turn":2}}""")
        fixture.sink.headFrames = fixture.sink.output.toByteArray().size / 2L
        fixture.poll(nowMillis = 1_000)
        fixture.deliverText("""{"type":"reply.spoken","data":{"turn":2}}""")

        fixture.deliverText(
            """{"type":"turn.submitted","data":{"turn":3,"text":"","source":"tool"}}""",
        )
        fixture.deliverText("""{"type":"reply.delta","data":{"turn":3,"text":"It is 12:00."}}""")
        fixture.deliverText(
            """{"type":"segment.start","data":{"turn":3,"segment":2,"text":"It is 12:00."}}""",
        )
        fixture.deliverAudio(2, thirdPcm)
        fixture.pumpUntilIdle()
        fixture.poll(nowMillis = 2_000)
        fixture.deliverText("""{"type":"segment.end","data":{"segment":2}}""")
        fixture.deliverText("""{"type":"reply.end","data":{"turn":3}}""")
        fixture.sink.headFrames = fixture.sink.output.toByteArray().size / 2L
        fixture.poll(nowMillis = 3_000)
        fixture.deliverText("""{"type":"reply.spoken","data":{"turn":3}}""")

        assertArrayEquals(firstPcm + secondPcm + thirdPcm, fixture.sink.output.toByteArray())
        assertEquals(
            listOf(
                ColloquyPlaybackEvent.Progress(1, 0, false),
                ColloquyPlaybackEvent.Progress(1, 60, true),
                ColloquyPlaybackEvent.Progress(2, 0, false),
                ColloquyPlaybackEvent.Progress(2, 20, true),
            ),
            fixture.progressEvents,
        )
        assertEquals(
            listOf(
                "delta:1:One moment.",
                "delta:2:Today is",
                "delta:2: Wednesday.",
                "delta:3:It is 12:00.",
            ),
            fixture.events.filter { event -> event.startsWith("delta:") },
        )
        assertEquals(1, fixture.resultFrames().size)
        assertEquals(1, fixture.resultBatches.size)
        assertEquals(0, fixture.releaseCount)
        assertEquals(0, fixture.sink.pauseCalls)
        assertEquals(0, fixture.sink.resumeCalls)
        assertTrue(fixture.sink.discarded.isEmpty())
        assertEquals(
            listOf(
                "tools.declare",
                "input.text",
                "playback.progress",
                "tool.results",
                "playback.progress",
                "playback.progress",
                "playback.progress",
            ),
            fixture.clientMessageTypes(),
        )
        val input = fixture.transport.connection.textFrames
            .map { frame -> JSONObject(frame) }
            .single { message -> message.getString("type") == "input.text" }
        assertEquals("and today?", input.getJSONObject("data").getString("text"))
        assertFalse(fixture.clientMessageTypes().contains("playback.cancel"))
        assertFalse(fixture.clientMessageTypes().contains("speech.started"))
        assertFalse(fixture.clientMessageTypes().contains("speech.ended"))
        assertTrue(fixture.events.contains("turn:3:TOOL:"))
        assertTrue(fixture.events.contains("spoken:3"))
    }
}
