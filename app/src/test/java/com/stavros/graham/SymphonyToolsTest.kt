package com.stavros.graham

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private data class RecordedRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
)

private data class TestResponse(val status: Int, val body: String)

private class TestServer(private val respond: (RecordedRequest) -> TestResponse) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val requests: MutableList<RecordedRequest> =
        Collections.synchronizedList(mutableListOf<RecordedRequest>())
    val baseUrl = "http://127.0.0.1:${socket.localPort}"

    private val thread = Thread {
        while (!socket.isClosed) {
            val connection = try {
                socket.accept()
            } catch (exception: IOException) {
                break
            }
            try {
                connection.use { handle(it) }
            } catch (exception: IOException) {
                // The client closes the connection when cancelling.
            }
        }
    }.apply { isDaemon = true; start() }

    private fun handle(connection: Socket) {
        connection.soTimeout = 5000
        val reader = connection.getInputStream().bufferedReader(Charsets.UTF_8)
        val parts = reader.readLine()?.split(" ") ?: return
        val headers = generateSequence { reader.readLine() }
            .takeWhile { line -> line.isNotEmpty() }
            .associate { line ->
                val separator = line.indexOf(':')
                line.substring(0, separator).trim().lowercase() to
                    line.substring(separator + 1).trim()
            }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val characters = CharArray(length)
        var offset = 0
        while (offset < length) {
            val read = reader.read(characters, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        val request = RecordedRequest(parts[0], parts[1], headers, String(characters, 0, offset))
        requests.add(request)
        val response = respond(request)
        val body = response.body.toByteArray(Charsets.UTF_8)
        val responseHeaders = "HTTP/1.1 ${response.status} Status\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        connection.getOutputStream().apply {
            write(responseHeaders.toByteArray(Charsets.UTF_8))
            write(body)
            flush()
        }
    }

    override fun close() {
        socket.close()
        thread.join(1000)
    }
}

private fun comment(
    id: String,
    kind: String? = "final",
    body: String = "Done.\n\n*Symphony · final*",
    spokenSummary: String? = null,
    includeSpokenSummary: Boolean = true,
): JSONObject = JSONObject()
    .put("id", id)
    .put("author", "agent")
    .put("kind", kind ?: JSONObject.NULL)
    .put("unread", true)
    .put("body", body)
    .apply {
        if (includeSpokenSummary) {
            put("spoken_summary", spokenSummary ?: JSONObject.NULL)
        }
    }

private fun ticketDetailOf(comments: List<JSONObject>): String =
    JSONObject()
        .put("id", "SYM-7")
        .put("title", "Add the flag")
        .put("state", "Needs Input")
        .put("repo_url", "acme/widgets")
        .put("description", "Add a dry-run flag.")
        .put("allowed_actions", JSONArray().put("reply"))
        .put("comments", JSONArray().apply { comments.forEach { comment -> put(comment) } })
        .toString()

private fun ticketDetail(
    kind: String? = "final",
    body: String = "Done.\n\n*Symphony · final*",
    spokenSummary: String? = null,
    includeSpokenSummary: Boolean = true,
): String = ticketDetailOf(
    listOf(
        comment(
            id = "c-1",
            kind = kind,
            body = body,
            spokenSummary = spokenSummary,
            includeSpokenSummary = includeSpokenSummary,
        ),
    ),
)

private fun readTicket(client: SymphonyClient): JSONObject = runBlocking {
    JSONObject(readTicketResult(client, JSONObject().put("ticket_id", "SYM-7")))
}

private fun readTicket(
    detail: String,
    respondToPost: (RecordedRequest) -> TestResponse = {
        TestResponse(404, """{"error":"Not found","hint":""}""")
    },
): Pair<JSONObject, List<RecordedRequest>> {
    val server = TestServer { request ->
        if (request.method == "GET" && request.path == "/api/v1/tickets/SYM-7") {
            TestResponse(200, detail)
        } else {
            respondToPost(request)
        }
    }
    try {
        val client = SymphonyClient(server.baseUrl, "test-token")
        try {
            return readTicket(client) to server.requests.toList()
        } finally {
            client.shutdown()
        }
    } finally {
        server.close()
    }
}

class SymphonyToolsTest {
    @Test
    fun storedSpokenSummaryNeedsNoPost() {
        val detail = ticketDetail(spokenSummary = "  Stored script.  ")
        val (result, requests) = readTicket(detail)

        assertEquals("Done.", result.getString("last_agent_comment"))
        assertEquals("  Stored script.  ", result.getString("last_agent_spoken_summary"))
        assertEquals(listOf("GET"), requests.map { request -> request.method })
    }

    @Test
    fun missingSpokenSummaryPostsOnceForEligibleKinds() {
        for (kind in listOf("final", "final · model: sonnet-4.5", "context: 120 tokens")) {
            val (result, requests) = readTicket(
                detail = ticketDetail(kind = kind),
                respondToPost = { TestResponse(200, """{"spoken_summary":"Generated script."}""") },
            )

            assertEquals(kind, "Done.", result.getString("last_agent_comment"))
            assertEquals(kind, "Generated script.", result.getString("last_agent_spoken_summary"))
            assertEquals(kind, listOf("GET", "POST"), requests.map { request -> request.method })
            val post = requests.last()
            assertEquals(kind, "/api/v1/tickets/SYM-7/comments/c-1/spoken-summary", post.path)
            assertEquals(kind, "Bearer test-token", post.headers["authorization"])
            assertEquals(kind, "application/json", post.headers["content-type"])
            assertEquals(kind, "2", post.headers["content-length"])
            assertEquals(kind, "{}", post.body)
        }
    }

    @Test
    fun newerEligibleReplyIsPostedInsteadOfOlderScriptedReplyOrNotices() {
        val detail = ticketDetailOf(
            listOf(
                comment(
                    id = "c-old",
                    body = "Older reply.\n\n*Symphony · final*",
                    spokenSummary = "Older stored script.",
                ),
                comment(
                    id = "c-new",
                    body = "Newer reply.\n\n*Symphony · final*",
                ),
                comment(id = "c-workspace", kind = "workspace", body = "Workspace changed."),
                comment(
                    id = "c-restart",
                    kind = "restart",
                    body = "Restarting.\n\nNo reply needed.\n\n*Symphony · restart*",
                ),
            ),
        )

        val (result, requests) = readTicket(detail) {
            TestResponse(200, """{"spoken_summary":"Newer script."}""")
        }

        assertEquals("Newer reply.", result.getString("last_agent_comment"))
        assertEquals("Newer script.", result.getString("last_agent_spoken_summary"))
        val posts = requests.filter { request -> request.method == "POST" }
        assertEquals(1, posts.size)
        assertEquals(
            "/api/v1/tickets/SYM-7/comments/c-new/spoken-summary",
            posts.single().path,
        )
    }

    @Test
    fun noticesNonEligibleKindsAndEmptyRepliesNeedNoPost() {
        for (kind in listOf("workspace", "error", "cleanup", "qa", "restart")) {
            val (result, requests) = readTicket(
                ticketDetail(kind = kind, body = "Notice.\n\n*Symphony · final*"),
            )
            if (kind == "workspace") {
                assertTrue(result.isNull("last_agent_comment"))
            } else {
                assertEquals(kind, "Notice.", result.getString("last_agent_comment"))
            }
            assertTrue(kind, result.isNull("last_agent_spoken_summary"))
            assertEquals(kind, listOf("GET"), requests.map { request -> request.method })
        }

        val (emptyResult, emptyRequests) = readTicket(
            ticketDetail(kind = "final", body = "*Symphony · final*"),
        )
        assertEquals("", emptyResult.getString("last_agent_comment"))
        assertTrue(emptyResult.isNull("last_agent_spoken_summary"))
        assertEquals(listOf("GET"), emptyRequests.map { request -> request.method })
    }

    @Test
    fun summaryRequestFailuresPreserveTicketWithNull() {
        val detail = ticketDetail()
        val failures = listOf(
            TestResponse(404, """{"error":"Not found","hint":""}"""),
            TestResponse(501, """{"error":"Not configured","hint":""}"""),
            TestResponse(502, """{"error":"Failed","hint":""}"""),
            TestResponse(200, "not json"),
            TestResponse(200, "{}"),
            TestResponse(200, """{"spoken_summary":42}"""),
        )
        for (response in failures) {
            val (result, requests) = readTicket(detail, respondToPost = { response })
            assertEquals("SYM-7", result.getString("id"))
            assertEquals("Done.", result.getString("last_agent_comment"))
            assertTrue(result.isNull("last_agent_spoken_summary"))
            assertEquals(listOf("GET", "POST"), requests.map { request -> request.method })
        }

        val oldDaemonDetail = ticketDetail(includeSpokenSummary = false)
        val (oldDaemonResult, oldDaemonRequests) = readTicket(oldDaemonDetail)
        assertEquals("Done.", oldDaemonResult.getString("last_agent_comment"))
        assertTrue(oldDaemonResult.isNull("last_agent_spoken_summary"))
        assertEquals(listOf("GET", "POST"), oldDaemonRequests.map { request -> request.method })
    }

    @Test
    fun ticketDetailFailureStillPropagates() {
        val server = TestServer {
            TestResponse(500, """{"error":"Daemon failed","hint":"Check the daemon."}""")
        }
        try {
            val client = SymphonyClient(server.baseUrl, "test-token")
            try {
                val failure = try {
                    readTicket(client)
                    null
                } catch (exception: SymphonyApiException) {
                    exception
                }
                assertTrue("expected SymphonyApiException", failure != null)
                assertEquals("Daemon failed", failure!!.message)
                assertEquals("Check the daemon.", failure.hint)
            } finally {
                client.shutdown()
            }
            assertEquals(listOf("GET"), server.requests.map { request -> request.method })
        } finally {
            server.close()
        }
    }

    @Test
    fun cancellationDuringSpokenSummaryRequestPropagates() {
        val detail = ticketDetail()
        val postStarted = CountDownLatch(1)
        val releasePost = CountDownLatch(1)
        val server = TestServer { request ->
            if (request.method == "GET") {
                TestResponse(200, detail)
            } else {
                postStarted.countDown()
                releasePost.await(5, TimeUnit.SECONDS)
                TestResponse(200, """{"spoken_summary":"Late script."}""")
            }
        }
        try {
            val client = SymphonyClient(server.baseUrl, "test-token")
            try {
                val outcome = AtomicReference<String>()
                runBlocking {
                    val job = launch(Dispatchers.Default) {
                        try {
                            readTicketResult(client, JSONObject().put("ticket_id", "SYM-7"))
                            outcome.set("returned")
                        } catch (exception: CancellationException) {
                            outcome.set("cancelled")
                            throw exception
                        }
                    }
                    assertTrue("summary request did not start", postStarted.await(3, TimeUnit.SECONDS))
                    job.cancelAndJoin()
                }
                assertEquals("cancelled", outcome.get())
                assertEquals(1, server.requests.count { request -> request.method == "POST" })
            } finally {
                releasePost.countDown()
                client.shutdown()
            }
        } finally {
            releasePost.countDown()
            server.close()
        }
    }
}
