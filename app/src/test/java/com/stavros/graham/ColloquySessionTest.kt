package com.stavros.graham

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val ADDRESS = "https://colloquy.example"
private const val TOKEN = "synthetic-test-token-0123456789abcdef"

class ColloquySessionTest {
    private class FakeConnection : ColloquyTransportConnection {
        val textFrames = mutableListOf<String>()
        val binaryFrames = mutableListOf<ByteArray>()
        var closeCount = 0
        var cancelCount = 0
        val acknowledgedCodes = mutableListOf<Int>()
        var acceptSends = true
        var startAction: (() -> Unit)? = null

        override fun start() {
            startAction?.invoke()
        }

        override fun sendText(text: String): Boolean {
            if (!acceptSends) return false
            textFrames.add(text)
            return true
        }

        override fun sendBinary(bytes: ByteArray): Boolean {
            if (!acceptSends) return false
            binaryFrames.add(bytes.copyOf())
            return true
        }

        override fun close() {
            closeCount++
        }

        override fun cancel() {
            cancelCount++
        }

        override fun acknowledgeClose(code: Int, reason: String) {
            acknowledgedCodes.add(code)
        }
    }

    private class FakeTransport : ColloquyTransport {
        val connection = FakeConnection()
        var openCount = 0
        lateinit var request: ColloquyConnectionRequest
        lateinit var listener: ColloquyTransportListener

        override fun open(
            request: ColloquyConnectionRequest,
            listener: ColloquyTransportListener,
        ): ColloquyTransportConnection {
            openCount++
            this.request = request
            this.listener = listener
            return connection
        }
    }

    private class RecordingListener : ColloquySessionListener {
        val events = mutableListOf<String>()
        val closes = mutableListOf<ColloquyCloseReason>()
        val audioSegments = mutableListOf<Int>()
        val audioChunks = mutableListOf<ByteArray>()
        var readyCount = 0
        var readyAction: (() -> Unit)? = null
        var closedAction: (() -> Unit)? = null

        override fun onReady() {
            readyCount++
            events.add("ready")
            readyAction?.invoke()
        }

        override fun onTranscript(stable: String, provisional: String) {
            events.add("transcript:$stable|$provisional")
        }

        override fun onTurnSubmitted(turn: Int, text: String, source: ColloquyTurnSource) {
            events.add("turn:$turn:${source.name}:$text")
        }

        override fun onReplyDelta(turn: Int, text: String) {
            events.add("delta:$turn:$text")
        }

        override fun onToolCalls(turn: Int, calls: List<ColloquyToolCall>) {
            events.add("calls:$turn:" + calls.joinToString(",") { call -> "${call.id}/${call.name}/${call.arguments}" })
        }

        override fun onReplyEnd(turn: Int) {
            events.add("end:$turn")
        }

        override fun onReplySpoken(turn: Int) {
            events.add("spoken:$turn")
        }

        override fun onSegmentStart(turn: Int, segment: Int, text: String) {
            events.add("segment:$turn:$segment:$text")
        }

        override fun onSegmentEnd(segment: Int) {
            events.add("segmentEnd:$segment")
        }

        override fun onAudio(segment: Int, pcm: ByteArray) {
            audioSegments.add(segment)
            audioChunks.add(pcm)
            events.add("audio:$segment:${pcm.size}")
        }

        override fun onPlaybackResume() {
            events.add("resume")
        }

        override fun onPlaybackCancel(throughSegment: Int) {
            events.add("cancel:$throughSegment")
        }

        override fun onError(component: ColloquyErrorComponent, message: String) {
            events.add("error:${component.name}:$message")
        }

        override fun onClosed(reason: ColloquyCloseReason) {
            closes.add(reason)
            events.add("closed:${reason::class.simpleName}")
            closedAction?.invoke()
        }
    }

    private class Fixture(
        val transport: FakeTransport,
        val listener: RecordingListener,
        val session: ColloquySession,
    )

    private fun fixture(tools: List<ColloquyTool> = emptyList()): Fixture {
        val transport = FakeTransport()
        val listener = RecordingListener()
        val session = ColloquySession(
            request = colloquyConnectionRequest(ADDRESS, TOKEN),
            declarationJson = colloquyToolsDeclarationJson(tools),
            listener = listener,
            transport = transport,
        )
        return Fixture(transport, listener, session)
    }

    private fun ready(fixture: Fixture) {
        fixture.transport.listener.onMessage("""{"type":"session.ready"}""")
    }

    private fun audioFrame(segment: Int, pcm: ByteArray): ByteArray {
        val frame = ByteArray(4 + pcm.size)
        frame[0] = (segment ushr 24).toByte()
        frame[1] = (segment ushr 16).toByte()
        frame[2] = (segment ushr 8).toByte()
        frame[3] = segment.toByte()
        pcm.copyInto(frame, 4)
        return frame
    }

    private fun assertIllegalArgument(expected: String, block: () -> Unit): String {
        val exception = try {
            block()
            null
        } catch (error: IllegalArgumentException) {
            error
        }
        assertNotNull("expected IllegalArgumentException", exception)
        assertEquals(expected, exception!!.message)
        return exception.message!!
    }

    @Test
    fun readyDeclaresToolsOnceBeforeAnyInput() {
        val tools = listOf(
            ColloquyTool(
                name = "get_current_time",
                description = "Get the time.",
                parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
            ),
        )
        val fixture = fixture(tools)

        assertEquals(1, fixture.transport.openCount)
        assertEquals("wss://colloquy.example/session", fixture.transport.request.url)
        assertFalse(fixture.transport.request.url.contains(TOKEN))
        assertFalse(fixture.transport.request.toString().contains(TOKEN))

        assertFalse(fixture.session.sendText("/stop"))
        assertFalse(fixture.session.sendAudio(byteArrayOf(1, 0)))
        assertFalse(fixture.session.sendSpeechStarted())
        assertFalse(fixture.session.sendPlaybackProgress(1, 0, false))
        assertTrue(fixture.transport.connection.textFrames.isEmpty())

        var framesAtReady = -1
        fixture.listener.readyAction = { framesAtReady = fixture.transport.connection.textFrames.size }
        ready(fixture)

        assertEquals(1, framesAtReady)
        assertEquals(1, fixture.listener.readyCount)
        val declaration = JSONObject(fixture.transport.connection.textFrames.single())
        assertEquals("tools.declare", declaration.getString("type"))
        val declaredTool = declaration.getJSONObject("data").getJSONArray("tools").getJSONObject(0)
        assertEquals("function", declaredTool.getString("type"))
        assertEquals("get_current_time", declaredTool.getJSONObject("function").getString("name"))
        assertEquals("Get the time.", declaredTool.getJSONObject("function").getString("description"))

        ready(fixture)
        assertEquals(1, fixture.transport.connection.textFrames.size)
        assertEquals(1, fixture.listener.readyCount)

        assertTrue(fixture.session.sendText("/stop"))
        val input = JSONObject(fixture.transport.connection.textFrames.last())
        assertEquals("input.text", input.getString("type"))
        assertEquals("/stop", input.getJSONObject("data").getString("text"))
    }

    @Test
    fun immediateReadyDuringStartDeclaresTools() {
        val tools = listOf(
            ColloquyTool(
                name = "get_current_time",
                description = "Get the time.",
                parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
            ),
        )
        val transport = FakeTransport()
        val listener = RecordingListener()
        var framesAtReady = -1
        listener.readyAction = { framesAtReady = transport.connection.textFrames.size }
        transport.connection.startAction = {
            transport.listener.onMessage("""{"type":"session.ready"}""")
        }

        val session = ColloquySession(
            request = colloquyConnectionRequest(ADDRESS, TOKEN),
            declarationJson = colloquyToolsDeclarationJson(tools),
            listener = listener,
            transport = transport,
        )

        assertEquals(1, listener.readyCount)
        assertEquals(1, framesAtReady)
        assertTrue(listener.closes.isEmpty())
        assertEquals(1, transport.connection.textFrames.size)
        val declaration = JSONObject(transport.connection.textFrames.single())
        assertEquals("tools.declare", declaration.getString("type"))
        assertEquals(
            "get_current_time",
            declaration.getJSONObject("data").getJSONArray("tools").getJSONObject(0)
                .getJSONObject("function").getString("name"),
        )
        assertTrue(session.sendText("/stop"))
    }

    @Test
    fun startupDeadlineCoversSessionReady() {
        val transport = FakeTransport()
        val listener = RecordingListener()
        val closedLatch = CountDownLatch(1)
        listener.closedAction = { closedLatch.countDown() }
        ColloquySession(
            request = colloquyConnectionRequest(ADDRESS, TOKEN),
            declarationJson = null,
            listener = listener,
            transport = transport,
            startupTimeoutMillis = 80,
        )

        assertTrue("session did not time out", closedLatch.await(2, TimeUnit.SECONDS))
        assertEquals(
            listOf(ColloquyCloseReason.Disconnected("Colloquy did not become ready in time")),
            listener.closes,
        )
        assertEquals(1, transport.connection.cancelCount)
        transport.listener.onMessage("""{"type":"session.ready"}""")
        assertEquals(0, listener.readyCount)
        assertTrue(transport.connection.textFrames.isEmpty())
    }

    @Test
    fun sessionWithoutToolsReportsReadyWithoutDeclaring() {
        val fixture = fixture()
        ready(fixture)

        assertEquals(1, fixture.listener.readyCount)
        assertTrue(fixture.transport.connection.textFrames.isEmpty())
    }

    @Test
    fun handlesOverlappingTurnsAndLateEvents() {
        val fixture = fixture()
        ready(fixture)
        fixture.listener.events.clear()

        fixture.transport.listener.onMessage(
            """{"type":"transcript","data":{"stable":"hel","provisional":"lo"}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"turn.submitted","data":{"turn":1,"text":"hello","source":"speech"}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"turn.submitted","data":{"turn":2,"text":"world","source":"typed"}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"reply.delta","data":{"turn":1,"text":"one "}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"reply.delta","data":{"turn":2,"text":"two"}}""",
        )
        fixture.transport.listener.onMessage("""{"type":"reply.end","data":{"turn":1}}""")
        fixture.transport.listener.onMessage(
            """{"type":"reply.delta","data":{"turn":1,"text":"late"}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"tool.calls","data":{"turn":1,"calls":[{"id":"x","name":"n","arguments":"{}"}]}}""",
        )
        fixture.transport.listener.onMessage("""{"type":"reply.spoken","data":{"turn":1}}""")
        fixture.transport.listener.onMessage(
            """{"type":"reply.delta","data":{"turn":2,"text":" more"}}""",
        )
        fixture.transport.listener.onMessage("""{"type":"reply.end","data":{"turn":2}}""")
        fixture.transport.listener.onMessage("""{"type":"reply.end","data":{"turn":2}}""")
        fixture.transport.listener.onMessage("""{"type":"reply.spoken","data":{"turn":2}}""")
        fixture.transport.listener.onMessage("""{"type":"reply.spoken","data":{"turn":2}}""")

        assertEquals(
            listOf(
                "transcript:hel|lo",
                "turn:1:SPEECH:hello",
                "turn:2:TYPED:world",
                "delta:1:one ",
                "delta:2:two",
                "end:1",
                "spoken:1",
                "delta:2: more",
                "end:2",
                "spoken:2",
            ),
            fixture.listener.events,
        )
        assertFalse(
            fixture.session.sendToolResults(listOf(ColloquyToolResult("x", "result"))),
        )
    }

    @Test
    fun dropsAudioAndSegmentEventsForCancelledSegments() {
        val fixture = fixture()
        ready(fixture)
        fixture.listener.events.clear()

        fixture.transport.listener.onMessage(
            """{"type":"playback.cancel","data":{"throughSegment":2}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"segment.start","data":{"turn":1,"segment":2,"text":"two"}}""",
        )
        fixture.transport.listener.onMessage("""{"type":"segment.end","data":{"segment":2}}""")
        fixture.transport.listener.onBinary(audioFrame(2, byteArrayOf(1, 0)))

        fixture.transport.listener.onMessage(
            """{"type":"segment.start","data":{"turn":1,"segment":3,"text":"three"}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"segment.start","data":{"turn":1,"segment":4,"text":"four"}}""",
        )
        fixture.transport.listener.onBinary(audioFrame(3, byteArrayOf(4, 0, 5, 0)))
        fixture.transport.listener.onMessage("""{"type":"segment.end","data":{"segment":3}}""")
        fixture.transport.listener.onMessage(
            """{"type":"playback.cancel","data":{"throughSegment":4}}""",
        )
        fixture.transport.listener.onMessage("""{"type":"segment.end","data":{"segment":4}}""")
        fixture.transport.listener.onBinary(audioFrame(4, byteArrayOf(6, 0)))
        fixture.transport.listener.onMessage(
            """{"type":"segment.start","data":{"turn":1,"segment":5,"text":"five"}}""",
        )
        fixture.transport.listener.onBinary(audioFrame(5, byteArrayOf(7, 0)))
        fixture.transport.listener.onMessage("""{"type":"playback.resume"}""")

        assertEquals(
            listOf(
                "cancel:2",
                "segment:1:3:three",
                "segment:1:4:four",
                "audio:3:4",
                "segmentEnd:3",
                "cancel:4",
                "segment:1:5:five",
                "audio:5:2",
                "resume",
            ),
            fixture.listener.events,
        )
        assertEquals(listOf(3, 5), fixture.listener.audioSegments)
        assertArrayEquals(byteArrayOf(4, 0, 5, 0), fixture.listener.audioChunks[0])
        assertArrayEquals(byteArrayOf(7, 0), fixture.listener.audioChunks[1])
    }

    @Test
    fun toolResultsMatchOnePendingBatchOnce() {
        val fixture = fixture()
        ready(fixture)
        fixture.listener.events.clear()

        fixture.transport.listener.onMessage(
            """{"type":"turn.submitted","data":{"turn":1,"text":"","source":"tool"}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"tool.calls","data":{"turn":1,"calls":[{"id":"a","name":"one","arguments":"{}"},{"id":"b","name":"two","arguments":"{\"x\":1}"}]}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"tool.calls","data":{"turn":1,"calls":[{"id":"b","name":"two","arguments":"{\"x\":1}"},{"id":"a","name":"one","arguments":"{}"}]}}""",
        )
        fixture.transport.listener.onMessage(
            """{"type":"tool.calls","data":{"turn":2,"calls":[{"id":"c","name":"three","arguments":"{}"}]}}""",
        )
        assertEquals(
            listOf(
                "turn:1:TOOL:",
                """calls:1:a/one/{},b/two/{"x":1}""",
                "calls:2:c/three/{}",
            ),
            fixture.listener.events,
        )
        val framesBeforeResults = fixture.transport.connection.textFrames.size

        assertFalse(
            fixture.session.sendToolResults(listOf(ColloquyToolResult("a", "1"))),
        )
        assertFalse(
            fixture.session.sendToolResults(
                listOf(
                    ColloquyToolResult("a", "1"),
                    ColloquyToolResult("b", "2"),
                    ColloquyToolResult("extra", "3"),
                ),
            ),
        )
        assertFalse(fixture.session.sendToolResults(emptyList()))
        assertIllegalArgument("Duplicate tool result id") {
            fixture.session.sendToolResults(
                listOf(ColloquyToolResult("a", "1"), ColloquyToolResult("a", "2")),
            )
        }
        assertEquals(framesBeforeResults, fixture.transport.connection.textFrames.size)

        assertTrue(
            fixture.session.sendToolResults(
                listOf(
                    ColloquyToolResult("b", "second"),
                    ColloquyToolResult("a", "first"),
                ),
            ),
        )
        val results = JSONObject(fixture.transport.connection.textFrames.last())
        assertEquals("tool.results", results.getString("type"))
        val resultArray = results.getJSONObject("data").getJSONArray("results")
        assertEquals(2, resultArray.length())
        assertEquals("b", resultArray.getJSONObject(0).getString("id"))
        assertEquals("second", resultArray.getJSONObject(0).getString("content"))
        assertEquals("a", resultArray.getJSONObject(1).getString("id"))
        assertEquals("first", resultArray.getJSONObject(1).getString("content"))

        assertFalse(
            fixture.session.sendToolResults(
                listOf(ColloquyToolResult("a", "first"), ColloquyToolResult("b", "second")),
            ),
        )
        assertTrue(fixture.session.sendToolResults(listOf(ColloquyToolResult("c", "third"))))
        assertFalse(fixture.session.sendToolResults(listOf(ColloquyToolResult("c", "third"))))

        fixture.transport.listener.onMessage(
            """{"type":"tool.calls","data":{"turn":3,"calls":[{"id":"d","name":"four","arguments":"{}"}]}}""",
        )
        fixture.session.stop()
        assertFalse(fixture.session.sendToolResults(listOf(ColloquyToolResult("d", "fourth"))))
    }

    @Test
    fun stopClosesOnceAndIgnoresLateEvents() {
        val fixture = fixture(
            listOf(
                ColloquyTool(
                    name = "tool",
                    description = "Tool.",
                    parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
                ),
            ),
        )
        ready(fixture)
        fixture.listener.events.clear()
        val framesBeforeStop = fixture.transport.connection.textFrames.size

        fixture.session.stop()

        assertEquals(1, fixture.transport.connection.closeCount)
        assertEquals(listOf(ColloquyCloseReason.Stopped), fixture.listener.closes)
        fixture.transport.listener.onMessage(
            """{"type":"transcript","data":{"stable":"late","provisional":""}}""",
        )
        fixture.transport.listener.onBinary(audioFrame(1, byteArrayOf(1, 0)))
        fixture.transport.listener.onClosed(1000, "")
        fixture.transport.listener.onFailure(null)
        fixture.session.stop()

        assertEquals(listOf("closed:Stopped"), fixture.listener.events)
        assertEquals(1, fixture.transport.connection.closeCount)
        assertEquals(1, fixture.listener.closes.size)
        assertEquals(framesBeforeStop, fixture.transport.connection.textFrames.size)
        assertFalse(fixture.session.sendText("hello"))
        assertFalse(fixture.session.sendAudio(byteArrayOf(1, 0)))
    }

    @Test
    fun stopBeforeReadyNeverDeclaresOrReportsReady() {
        val fixture = fixture(
            listOf(
                ColloquyTool(
                    name = "tool",
                    description = "Tool.",
                    parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
                ),
            ),
        )
        fixture.session.stop()
        fixture.transport.listener.onMessage("""{"type":"session.ready"}""")

        assertEquals(0, fixture.listener.readyCount)
        assertTrue(fixture.transport.connection.textFrames.isEmpty())
        assertEquals(listOf(ColloquyCloseReason.Stopped), fixture.listener.closes)
    }

    @Test
    fun closeCode1013ReportsBusyOnce() {
        val closingFixture = fixture()
        closingFixture.transport.listener.onClosing(1013, "")
        closingFixture.transport.listener.onClosed(1013, "")

        assertEquals(listOf(ColloquyCloseReason.Busy), closingFixture.listener.closes)
        assertEquals(
            "Another Colloquy session is already active",
            closingFixture.listener.closes.single().message,
        )
        assertEquals(listOf(1013), closingFixture.transport.connection.acknowledgedCodes)
        assertEquals(1, closingFixture.transport.openCount)
        assertFalse(closingFixture.session.sendText("hello"))

        val closedFixture = fixture()
        closedFixture.transport.listener.onClosed(1013, "")
        assertEquals(listOf(ColloquyCloseReason.Busy), closedFixture.listener.closes)
    }

    @Test
    fun authenticationFailureIsReportedWithoutRetryOrToken() {
        val fixture = fixture()
        fixture.transport.listener.onFailure(401)
        fixture.transport.listener.onFailure(401)

        assertEquals(
            listOf(ColloquyCloseReason.AuthenticationFailed(401)),
            fixture.listener.closes,
        )
        val message = fixture.listener.closes.single().message
        assertTrue(message.contains("401"))
        assertFalse(message.contains(TOKEN))
        assertEquals(1, fixture.transport.openCount)
        assertFalse(fixture.session.sendText("hello"))

        val refusedFixture = fixture()
        refusedFixture.transport.listener.onFailure(503)
        assertEquals(
            listOf(ColloquyCloseReason.Disconnected("Colloquy refused the connection (HTTP 503)")),
            refusedFixture.listener.closes,
        )

        val networkFixture = fixture()
        networkFixture.transport.listener.onFailure(null)
        assertEquals(
            listOf(ColloquyCloseReason.Disconnected("Connection to Colloquy failed")),
            networkFixture.listener.closes,
        )
    }

    @Test
    fun disconnectAndInvalidMessagesEndTheSessionWithoutRetry() {
        val fixture = fixture()
        ready(fixture)
        fixture.listener.events.clear()

        fixture.transport.listener.onClosed(1006, "")
        fixture.transport.listener.onClosed(1006, "")

        assertEquals(
            listOf(ColloquyCloseReason.Disconnected("Colloquy closed the connection (code 1006)")),
            fixture.listener.closes,
        )
        assertEquals(1, fixture.transport.openCount)
        assertFalse(fixture.session.sendText("hello"))

        val invalidFixture = fixture()
        invalidFixture.transport.listener.onMessage("{not json")
        invalidFixture.transport.listener.onMessage("""{"type":"session.ready"}""")

        assertEquals(
            listOf(ColloquyCloseReason.Disconnected("Colloquy sent an invalid message")),
            invalidFixture.listener.closes,
        )
        assertEquals(1, invalidFixture.transport.connection.cancelCount)
        assertEquals(1, invalidFixture.transport.openCount)
        assertEquals(0, invalidFixture.listener.readyCount)

        val shortAudioFixture = fixture()
        shortAudioFixture.transport.listener.onBinary(byteArrayOf(0, 1))
        assertEquals(
            listOf(ColloquyCloseReason.Disconnected("Colloquy sent an invalid message")),
            shortAudioFixture.listener.closes,
        )
        assertEquals(1, shortAudioFixture.transport.connection.cancelCount)
    }

    @Test
    fun refusesInsecureOrAmbiguousEndpointsAndBadTokensWithoutEchoingThem() {
        assertIllegalArgument("Colloquy server address is not set") {
            colloquySessionUrl("   ")
        }
        assertIllegalArgument("Colloquy server address must use wss or https") {
            colloquySessionUrl("http://colloquy.example")
        }
        assertIllegalArgument("Colloquy server address must use wss or https") {
            colloquySessionUrl("ws://colloquy.example")
        }
        assertIllegalArgument("Invalid Colloquy server address") {
            colloquySessionUrl("https://")
        }
        val credentialsMessage = assertIllegalArgument(
            "Colloquy server address must not include credentials",
        ) {
            colloquySessionUrl("https://user:secret@colloquy.example")
        }
        assertFalse(credentialsMessage.contains("secret"))
        assertIllegalArgument("Colloquy server address must not include a query or fragment") {
            colloquySessionUrl("https://colloquy.example?token=secret")
        }
        assertIllegalArgument("Colloquy server address must not include a query or fragment") {
            colloquySessionUrl("https://colloquy.example#fragment")
        }
        assertIllegalArgument("Colloquy server address must not include a path") {
            colloquySessionUrl("https://colloquy.example/session")
        }

        assertEquals("wss://colloquy.example/session", colloquySessionUrl("https://colloquy.example"))
        assertEquals("wss://colloquy.example/session", colloquySessionUrl("WSS://colloquy.example/"))
        assertEquals(
            "wss://colloquy.example:8443/session",
            colloquySessionUrl("wss://colloquy.example:8443"),
        )

        assertIllegalArgument("Colloquy token is not set") { checkColloquyToken("  ") }
        val shortToken = "too-short"
        val tokenMessage = assertIllegalArgument("Invalid Colloquy token") {
            checkColloquyToken(shortToken)
        }
        assertFalse(tokenMessage.contains(shortToken))
        assertIllegalArgument("Invalid Colloquy token") { checkColloquyToken("x".repeat(31) + " ") }
        assertIllegalArgument("Invalid Colloquy token") { checkColloquyToken("x".repeat(1025)) }
        assertEquals("x".repeat(32), checkColloquyToken("  " + "x".repeat(32) + "\n"))

        assertIllegalArgument("Colloquy tool name must not be empty") {
            colloquyToolsDeclarationJson(
                listOf(
                    ColloquyTool(
                        name = " ",
                        description = "Tool.",
                        parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
                    ),
                ),
            )
        }
        assertIllegalArgument("Colloquy tool names must be unique") {
            colloquyToolsDeclarationJson(
                listOf(
                    ColloquyTool("same", "One.", JSONObject()),
                    ColloquyTool("same", "Two.", JSONObject()),
                ),
            )
        }

        assertIllegalArgument("Colloquy server address must use wss or https") {
            ColloquySession("http://colloquy.example", TOKEN, emptyList(), RecordingListener())
        }
    }

    @Test
    fun transportDoesNotRetryWebSocketUpgradeAfter503WithRetryAfterZero() {
        assertHttpHandshakeRejection(
            statusLine = "503 Service Unavailable",
            extraHeader = "Retry-After: 0\r\n",
            expectedReason = ColloquyCloseReason.Disconnected(
                "Colloquy refused the connection (HTTP 503)",
            ),
        )
    }

    @Test
    fun transportReports401HandshakeRejection() {
        assertHttpHandshakeRejection(
            statusLine = "401 Unauthorized",
            extraHeader = "",
            expectedReason = ColloquyCloseReason.AuthenticationFailed(401),
        )
    }

    private fun assertHttpHandshakeRejection(
        statusLine: String,
        extraHeader: String,
        expectedReason: ColloquyCloseReason,
    ) {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val requests = AtomicInteger()
        val requestLines = Collections.synchronizedList(mutableListOf<String>())
        val authorizationHeaders = Collections.synchronizedList(mutableListOf<String>())
        val secondAttemptChecked = CountDownLatch(1)
        val serverFailure = AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    requests.incrementAndGet()
                    val handshake = readTestHandshake(socket)
                    requestLines.add(handshake.requestLine)
                    authorizationHeaders.add(handshake.headers["authorization"] ?: "")
                    val response = "HTTP/1.1 $statusLine\r\n" +
                        "${extraHeader}Content-Length: 0\r\nConnection: close\r\n\r\n"
                    handshake.output.write(response.toByteArray(Charsets.US_ASCII))
                    handshake.output.flush()
                }
                server.soTimeout = 300
                try {
                    server.accept().use { socket ->
                        requests.incrementAndGet()
                        socket.close()
                    }
                } catch (exception: SocketTimeoutException) {
                    // No retry arrived before the check window closed.
                }
            } catch (throwable: Throwable) {
                serverFailure.set(throwable)
            } finally {
                secondAttemptChecked.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val listener = RecordingListener()
            val closedLatch = CountDownLatch(1)
            listener.closedAction = { closedLatch.countDown() }
            ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.localPort}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(SocketFactory.getDefault()),
            )

            assertTrue("session did not fail", closedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("server did not finish checking", secondAttemptChecked.await(3, TimeUnit.SECONDS))
            serverFailure.get()?.let { throw AssertionError("server failed", it) }
            assertEquals(1, requests.get())
            assertEquals(listOf(expectedReason), listener.closes)
            assertEquals(listOf("GET /session HTTP/1.1"), requestLines)
            assertEquals(listOf("Bearer $TOKEN"), authorizationHeaders)
            assertFalse(listener.closes.single().message.contains(TOKEN))
        } finally {
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun transportAcknowledgesRemoteCloseWithItsCode() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val acknowledgedCode = AtomicReference<Int?>()
        val serverDone = CountDownLatch(1)
        val serverFailure = AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val handshake = readTestHandshake(socket)
                    upgradeTestWebSocket(handshake)
                    writeTestServerClose(handshake.output, 1013)
                    val frame = readTestClientFrame(handshake.input)
                    if (frame != null && frame.opcode == 0x8 && frame.payload.size >= 2) {
                        acknowledgedCode.set(
                            ((frame.payload[0].toInt() and 0xFF) shl 8) or
                                (frame.payload[1].toInt() and 0xFF),
                        )
                    } else {
                        serverFailure.set(AssertionError("missing close acknowledgement: $frame"))
                    }
                }
            } catch (throwable: Throwable) {
                serverFailure.set(throwable)
            } finally {
                serverDone.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val listener = RecordingListener()
            val closedLatch = CountDownLatch(1)
            listener.closedAction = { closedLatch.countDown() }
            ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.localPort}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(SocketFactory.getDefault()),
            )

            assertTrue("session did not close", closedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("server did not read acknowledgement", serverDone.await(3, TimeUnit.SECONDS))
            serverFailure.get()?.let { throw AssertionError("server failed", it) }
            assertEquals(listOf(ColloquyCloseReason.Busy), listener.closes)
            assertEquals(1013, acknowledgedCode.get())
        } finally {
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun localStopDiscardsQueuedInputBeforeClosing() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server.receiveBufferSize = 4096
        val serverDone = CountDownLatch(1)
        val serverFailure = AtomicReference<Throwable?>()
        val stopSignal = CountDownLatch(1)
        val receivedFrames = AtomicInteger()
        val receivedBytes = AtomicInteger()
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    socket.receiveBufferSize = 4096
                    val handshake = readTestHandshake(socket)
                    upgradeTestWebSocket(handshake)
                    writeTestServerText(handshake.output, """{"type":"session.ready"}""")
                    stopSignal.await(3, TimeUnit.SECONDS)
                    while (true) {
                        val frame = readTestClientFrame(handshake.input) ?: break
                        receivedFrames.incrementAndGet()
                        receivedBytes.addAndGet(frame.payload.size)
                    }
                }
            } catch (throwable: Throwable) {
                serverFailure.set(throwable)
            } finally {
                serverDone.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val listener = RecordingListener()
            val readyLatch = CountDownLatch(1)
            listener.readyAction = { readyLatch.countDown() }
            val session = ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.localPort}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(smallBufferSocketFactory()),
            )
            assertTrue("session did not become ready", readyLatch.await(3, TimeUnit.SECONDS))

            val frame = ByteArray(60_000)
            val totalFrames = 20
            val totalBytes = frame.size * totalFrames
            repeat(totalFrames) { assertTrue(session.sendAudio(frame)) }
            session.stop()
            assertEquals(listOf(ColloquyCloseReason.Stopped), listener.closes)
            stopSignal.countDown()

            assertTrue("server did not finish", serverDone.await(3, TimeUnit.SECONDS))
            serverFailure.get()?.let { throw AssertionError("server failed", it) }
            assertTrue(
                "queued input was sent: ${receivedFrames.get()} frames, ${receivedBytes.get()} bytes",
                receivedFrames.get() < totalFrames / 2 && receivedBytes.get() < totalBytes / 2,
            )
        } finally {
            server.close()
            serverThread.join(1000)
        }
    }

    private inner class StalledServer : AutoCloseable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).apply {
            receiveBufferSize = 4096
        }
        @Volatile
        private var accepted: Socket? = null
        val port: Int = serverSocket.localPort
        val readSignal = CountDownLatch(1)
        val done = CountDownLatch(1)
        val receivedFrames = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        private val thread = Thread {
            try {
                val socket = serverSocket.accept()
                accepted = socket
                socket.use { connection ->
                    connection.soTimeout = 3000
                    connection.receiveBufferSize = 4096
                    val handshake = readTestHandshake(connection)
                    upgradeTestWebSocket(handshake)
                    writeTestServerText(handshake.output, """{"type":"session.ready"}""")
                    readSignal.await(3, TimeUnit.SECONDS)
                    while (true) {
                        val frame = readTestClientFrame(handshake.input) ?: break
                        receivedFrames.incrementAndGet()
                    }
                }
            } catch (throwable: Throwable) {
                if (!serverSocket.isClosed) failure.set(throwable)
            } finally {
                done.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun releaseReading() {
            readSignal.countDown()
        }

        fun check() {
            failure.get()?.let { throw AssertionError("server failed", it) }
        }

        override fun close() {
            readSignal.countDown()
            serverSocket.close()
            try {
                accepted?.close()
            } catch (exception: IOException) {
                // The test socket is already being discarded.
            }
            thread.join(1000)
        }
    }

    private inner class DrainingServer : AutoCloseable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        @Volatile
        private var accepted: Socket? = null
        val port: Int = serverSocket.localPort
        val done = CountDownLatch(1)
        val receivedFrames = AtomicInteger()
        val pongsSent = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        private val thread = Thread {
            try {
                val socket = serverSocket.accept()
                accepted = socket
                socket.use { connection ->
                    val handshake = readTestHandshake(connection)
                    upgradeTestWebSocket(handshake)
                    writeTestServerText(handshake.output, """{"type":"session.ready"}""")
                    while (true) {
                        val frame = readTestClientFrame(handshake.input) ?: break
                        when (frame.opcode) {
                            0x9 -> {
                                writeTestServerFrame(handshake.output, 0xA, frame.payload)
                                pongsSent.incrementAndGet()
                            }
                            0x8 -> {
                                writeTestServerFrame(handshake.output, 0x8, frame.payload)
                                break
                            }
                            else -> {
                                receivedFrames.incrementAndGet()
                                Thread.sleep(5)
                            }
                        }
                    }
                }
            } catch (throwable: Throwable) {
                if (!serverSocket.isClosed) failure.set(throwable)
            } finally {
                done.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun check() {
            failure.get()?.let { throw AssertionError("server failed", it) }
        }

        override fun close() {
            serverSocket.close()
            try {
                accepted?.close()
            } catch (exception: IOException) {
                // The test socket is already being discarded.
            }
            thread.join(1000)
        }
    }

    private class TrackingRawSocket : Socket() {
        val closed = CountDownLatch(1)
        val writeFailed = CountDownLatch(1)

        init {
            sendBufferSize = 4096
        }

        override fun getOutputStream(): OutputStream {
            val delegate = super.getOutputStream()
            return object : OutputStream() {
                override fun write(value: Int) {
                    try {
                        delegate.write(value)
                    } catch (exception: IOException) {
                        writeFailed.countDown()
                        throw exception
                    }
                }

                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    try {
                        delegate.write(bytes, offset, length)
                    } catch (exception: IOException) {
                        writeFailed.countDown()
                        throw exception
                    }
                }

                override fun flush() {
                    try {
                        delegate.flush()
                    } catch (exception: IOException) {
                        writeFailed.countDown()
                        throw exception
                    }
                }
            }
        }

        override fun close() {
            closed.countDown()
            super.close()
        }
    }

    private class FakeSslSocketFactory : SSLSocketFactory() {
        val wrapper = AtomicReference<FakeSslSocket?>()

        override fun createSocket(
            socket: Socket?,
            host: String?,
            port: Int,
            autoClose: Boolean,
        ): Socket {
            val raw = socket as? TrackingRawSocket
                ?: error("expected TrackingRawSocket, got $socket")
            val created = FakeSslSocket(raw)
            wrapper.set(created)
            return created
        }

        override fun getDefaultCipherSuites(): Array<String> = emptyArray()

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun createSocket(host: String?, port: Int): Socket =
            error("not used by the test")

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = error("not used by the test")

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            error("not used by the test")

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = error("not used by the test")
    }

    private class FakeSslSocket(
        private val raw: TrackingRawSocket,
    ) : SSLSocket() {
        val wrapperClosed = CountDownLatch(1)
        val rawClosedBeforeWrapperClose = AtomicBoolean(false)
        val endpointIdentification = AtomicReference<String?>()
        private var parameters = SSLParameters()
        private var closed = false
        private var clientMode = true

        override fun close() {
            val rawFirst = raw.closed.await(2, TimeUnit.SECONDS)
            rawClosedBeforeWrapperClose.set(rawFirst)
            if (!rawFirst) raw.close()
            closed = true
            wrapperClosed.countDown()
        }

        override fun isClosed(): Boolean = closed

        override fun isConnected(): Boolean = true

        override fun getInputStream(): InputStream = raw.getInputStream()

        override fun getOutputStream(): OutputStream = raw.getOutputStream()

        override fun setTcpNoDelay(on: Boolean) {}

        override fun setReuseAddress(on: Boolean) {}

        override fun setReceiveBufferSize(size: Int) {}

        override fun setSoTimeout(timeout: Int) {}

        override fun getSSLParameters(): SSLParameters = parameters

        override fun setSSLParameters(parameters: SSLParameters) {
            this.parameters = parameters
        }

        override fun startHandshake() {
            endpointIdentification.set(parameters.endpointIdentificationAlgorithm)
        }

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun getEnabledCipherSuites(): Array<String> = emptyArray()

        override fun setEnabledCipherSuites(suites: Array<String>?) {}

        override fun getSupportedProtocols(): Array<String> = emptyArray()

        override fun getEnabledProtocols(): Array<String> = emptyArray()

        override fun setEnabledProtocols(protocols: Array<String>?) {}

        override fun getSession(): SSLSession = error("not used by the test")

        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) {}

        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) {}

        override fun setUseClientMode(mode: Boolean) {
            clientMode = mode
        }

        override fun getUseClientMode(): Boolean = clientMode

        override fun setNeedClientAuth(need: Boolean) {}

        override fun getNeedClientAuth(): Boolean = false

        override fun setWantClientAuth(want: Boolean) {}

        override fun getWantClientAuth(): Boolean = false

        override fun setEnableSessionCreation(flag: Boolean) {}

        override fun getEnableSessionCreation(): Boolean = true
    }

    private class BlockingSocketFactory : SocketFactory() {
        val creationStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sockets = Collections.synchronizedList(mutableListOf<Socket>())

        override fun createSocket(): Socket {
            creationStarted.countDown()
            if (!release.await(3, TimeUnit.SECONDS)) throw IOException("test factory was not released")
            val socket = Socket()
            sockets.add(socket)
            return socket
        }

        override fun createSocket(host: String?, port: Int): Socket = createSocket()

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = createSocket()

        override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket()

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = createSocket()
    }

    private fun smallBufferSocketFactory(): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket = Socket().apply { sendBufferSize = 4096 }

        override fun createSocket(host: String?, port: Int): Socket = Socket(host, port)

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = Socket(host, port, localHost, localPort)

        override fun createSocket(host: InetAddress?, port: Int): Socket = Socket(host, port)

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = Socket(address, port, localAddress, localPort)
    }

    @Test
    fun outboundQueueFrameLimitStopsStalledPeer() {
        val server = StalledServer()
        try {
            val listener = RecordingListener()
            val readyLatch = CountDownLatch(1)
            val closedLatch = CountDownLatch(1)
            listener.readyAction = { readyLatch.countDown() }
            listener.closedAction = { closedLatch.countDown() }
            val session = ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.port}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(
                    testSocketFactory = smallBufferSocketFactory(),
                    maximumOutboundFrames = 4,
                ),
            )
            assertTrue("session did not become ready", readyLatch.await(3, TimeUnit.SECONDS))

            val frame = ByteArray(60_000)
            var rejected = false
            for (index in 0 until 20) {
                if (!session.sendAudio(frame)) {
                    rejected = true
                    break
                }
            }
            assertTrue("outbound frame limit was not enforced", rejected)
            assertTrue(closedLatch.await(3, TimeUnit.SECONDS))
            assertEquals(
                listOf(ColloquyCloseReason.Disconnected("Connection to Colloquy failed")),
                listener.closes,
            )
            server.releaseReading()
            assertTrue(server.done.await(3, TimeUnit.SECONDS))
            server.check()
            assertTrue(server.receivedFrames.get() < 20)
        } finally {
            server.close()
        }
    }

    @Test
    fun stopCancelsBlockedSocketCreationWithoutUpgradeOrLeak() {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val accepted = AtomicInteger()
        val serverDone = CountDownLatch(1)
        val serverFailure = AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                server.soTimeout = 500
                try {
                    server.accept().use { socket ->
                        accepted.incrementAndGet()
                        socket.close()
                    }
                } catch (exception: SocketTimeoutException) {
                    // No connection should arrive once the blocked creation is cancelled.
                }
            } catch (throwable: Throwable) {
                serverFailure.set(throwable)
            } finally {
                serverDone.countDown()
            }
        }.apply {
            isDaemon = true
            start()
        }
        val factory = BlockingSocketFactory()
        try {
            val listener = RecordingListener()
            val closedLatch = CountDownLatch(1)
            listener.closedAction = { closedLatch.countDown() }
            val session = ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.localPort}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(testSocketFactory = factory),
            )
            assertTrue("socket creation did not start", factory.creationStarted.await(2, TimeUnit.SECONDS))
            assertTrue(listener.closes.isEmpty())

            session.stop()
            assertTrue(closedLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(ColloquyCloseReason.Stopped), listener.closes)
            factory.release.countDown()

            assertTrue(serverDone.await(2, TimeUnit.SECONDS))
            serverFailure.get()?.let { throw AssertionError("server failed", it) }
            assertEquals(0, accepted.get())
            assertEquals(1, factory.sockets.size)
            assertTrue("created socket was not closed", factory.sockets.single().isClosed)
        } finally {
            factory.release.countDown()
            server.close()
            serverThread.join(1000)
        }
    }

    @Test
    fun stopClosesRawSocketFirstToUnblockBlockedTlsWriter() {
        assertBlockedTlsWriterExits(triggerPingTimeout = false)
    }

    @Test
    fun pingTimeoutClosesRawSocketFirstToUnblockBlockedTlsWriter() {
        assertBlockedTlsWriterExits(triggerPingTimeout = true)
    }

    private fun assertBlockedTlsWriterExits(triggerPingTimeout: Boolean) {
        val server = StalledServer()
        try {
            val rawSocket = AtomicReference<TrackingRawSocket?>()
            val sslSocketFactory = FakeSslSocketFactory()
            val listener = RecordingListener()
            val readyLatch = CountDownLatch(1)
            val closedLatch = CountDownLatch(1)
            listener.readyAction = { readyLatch.countDown() }
            listener.closedAction = { closedLatch.countDown() }
            val session = ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.port}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(
                    connectionLostTimeoutSeconds = if (triggerPingTimeout) 1 else 10,
                    createRawSocket = {
                        TrackingRawSocket().also { socket -> rawSocket.set(socket) }
                    },
                    sslSocketFactory = sslSocketFactory,
                ),
            )
            assertTrue("session did not become ready", readyLatch.await(3, TimeUnit.SECONDS))
            val wrapper = sslSocketFactory.wrapper.get() ?: error("TLS wrapper was not created")
            assertEquals("HTTPS", wrapper.endpointIdentification.get())
            val raw = rawSocket.get() ?: error("raw socket was not created")

            val frame = ByteArray(60_000)
            var sent = 0
            while (sent < 20 && session.sendAudio(frame)) {
                sent++
                Thread.sleep(5)
            }
            assertTrue("no frames were queued", sent > 0)
            Thread.sleep(150)

            if (triggerPingTimeout) {
                assertTrue("ping timeout did not close session", closedLatch.await(5, TimeUnit.SECONDS))
                assertTrue(listener.closes.single() is ColloquyCloseReason.Disconnected)
            } else {
                session.stop()
                assertTrue(closedLatch.await(2, TimeUnit.SECONDS))
                assertEquals(listOf(ColloquyCloseReason.Stopped), listener.closes)
            }

            assertTrue("TLS wrapper was not closed", wrapper.wrapperClosed.await(2, TimeUnit.SECONDS))
            assertTrue("TLS wrapper closed before raw socket", wrapper.rawClosedBeforeWrapperClose.get())
            assertTrue("blocked writer did not exit its write", raw.writeFailed.await(2, TimeUnit.SECONDS))
            server.releaseReading()
            assertTrue(server.done.await(3, TimeUnit.SECONDS))
            server.check()
        } finally {
            server.close()
        }
    }

    @Test
    fun pingPongLivenessClosesOneDequeuedStalledWrite() {
        val server = StalledServer()
        try {
            val listener = RecordingListener()
            val readyLatch = CountDownLatch(1)
            val closedLatch = CountDownLatch(1)
            listener.readyAction = { readyLatch.countDown() }
            listener.closedAction = { closedLatch.countDown() }
            val session = ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.port}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(
                    testSocketFactory = smallBufferSocketFactory(),
                    maximumOutboundFrames = 1000,
                    connectionLostTimeoutSeconds = 1,
                ),
            )
            assertTrue("session did not become ready", readyLatch.await(3, TimeUnit.SECONDS))

            assertTrue(session.sendAudio(ByteArray(60_000)))
            assertTrue("liveness did not close stalled write", closedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(
                "expected disconnected reason, got ${listener.closes}",
                listener.closes.single() is ColloquyCloseReason.Disconnected,
            )
            server.releaseReading()
            assertTrue(server.done.await(3, TimeUnit.SECONDS))
            server.check()
        } finally {
            server.close()
        }
    }

    @Test
    fun pingPongLivenessKeepsHealthyNeverEmptyDrainingQueueAlive() {
        val server = DrainingServer()
        try {
            val listener = RecordingListener()
            val readyLatch = CountDownLatch(1)
            listener.readyAction = { readyLatch.countDown() }
            val session = ColloquySession(
                request = colloquyConnectionRequest("https://127.0.0.1:${server.port}", TOKEN),
                declarationJson = null,
                listener = listener,
                transport = JavaWebSocketColloquyTransport(
                    testSocketFactory = SocketFactory.getDefault(),
                    maximumOutboundFrames = 1000,
                    maximumOutboundBytes = 1_000_000,
                    connectionLostTimeoutSeconds = 1,
                ),
            )
            assertTrue("session did not become ready", readyLatch.await(3, TimeUnit.SECONDS))

            val frame = ByteArray(64)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2200)
            var sent = 0
            while (System.nanoTime() < deadline) {
                if (!session.sendAudio(frame)) break
                sent++
                Thread.sleep(4)
            }
            assertTrue("sent only $sent frames", sent > 100)
            assertTrue("healthy draining queue closed: ${listener.closes}", listener.closes.isEmpty())
            assertTrue("no pong was received", server.pongsSent.get() > 0)

            session.stop()
            assertEquals(listOf(ColloquyCloseReason.Stopped), listener.closes)
            assertTrue(server.done.await(3, TimeUnit.SECONDS))
            server.check()
        } finally {
            server.close()
        }
    }

    private class TestServerHandshake(
        val socket: Socket,
        val input: BufferedInputStream,
        val output: BufferedOutputStream,
        val requestLine: String,
        val headers: Map<String, String>,
    )

    private class TestClientFrame(val opcode: Int, val payload: ByteArray)

    private fun readTestHandshake(socket: Socket): TestServerHandshake {
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        val headerText = readTestHeaderBlock(input)
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull() ?: error("missing request line")
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            require(colon > 0) { "malformed header $line" }
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        return TestServerHandshake(socket, input, output, requestLine, headers)
    }

    private fun readTestHeaderBlock(input: BufferedInputStream): String {
        val buffer = ByteArrayOutputStream()
        var state = 0
        while (buffer.size() < 32 * 1024) {
            val next = input.read()
            if (next == -1) throw EOFException("closed during handshake")
            buffer.write(next)
            state = when {
                state == 0 && next == '\r'.code -> 1
                state == 1 && next == '\n'.code -> 2
                state == 2 && next == '\r'.code -> 3
                state == 3 && next == '\n'.code -> return buffer.toString("ISO-8859-1")
                else -> if (next == '\r'.code) 1 else 0
            }
        }
        error("handshake headers too large")
    }

    private fun upgradeTestWebSocket(handshake: TestServerHandshake) {
        val key = handshake.headers["sec-websocket-key"] ?: error("missing key")
        val accept = MessageDigest.getInstance("SHA-1")
            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            .toByteString()
            .base64()
        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        handshake.output.write(response.toByteArray(Charsets.ISO_8859_1))
        handshake.output.flush()
    }

    private fun writeTestServerFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        output.write(0x80 or opcode)
        val length = payload.size
        when {
            length <= 125 -> output.write(length)
            length <= 0xFFFF -> {
                output.write(126)
                output.write((length ushr 8) and 0xFF)
                output.write(length and 0xFF)
            }
            else -> {
                output.write(127)
                val longLength = length.toLong()
                for (shift in 56 downTo 0 step 8) {
                    output.write(((longLength ushr shift) and 0xFF).toInt())
                }
            }
        }
        output.write(payload)
        output.flush()
    }

    private fun writeTestServerText(output: OutputStream, text: String) {
        writeTestServerFrame(output, 0x1, text.toByteArray(Charsets.UTF_8))
    }

    private fun writeTestServerClose(output: OutputStream, code: Int) {
        val payload = ByteArray(2)
        payload[0] = (code ushr 8).toByte()
        payload[1] = code.toByte()
        writeTestServerFrame(output, 0x8, payload)
    }

    private fun readTestClientFrame(input: InputStream): TestClientFrame? {
        return try {
            val first = input.read()
            if (first == -1) return null
            val second = input.read()
            if (second == -1) return null
            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                val high = input.read()
                val low = input.read()
                if (high == -1 || low == -1) return null
                length = ((high shl 8) or low).toLong()
            } else if (length == 127L) {
                var longLength = 0L
                repeat(8) {
                    val next = input.read()
                    if (next == -1) return null
                    longLength = (longLength shl 8) or next.toLong()
                }
                length = longLength
            }
            val masked = (second and 0x80) != 0
            val mask = if (masked) {
                ByteArray(4).also { bytes -> readTestFully(input, bytes) }
            } else {
                ByteArray(0)
            }
            val payload = ByteArray(length.toInt())
            readTestFully(input, payload)
            if (masked) {
                for (index in payload.indices) {
                    payload[index] = (payload[index].toInt() xor mask[index and 3].toInt()).toByte()
                }
            }
            TestClientFrame(first and 0x0F, payload)
        } catch (exception: IOException) {
            null
        }
    }

    private fun readTestFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read == -1) throw EOFException("closed mid frame")
            offset += read
        }
    }
}
