package com.stavros.graham

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private val JSON_MEDIA_TYPE = "application/json".toMediaType()

// The daemon answers from its own state and, for a speech call, waits for Soniox's status only, so
// every call is quick. The timeout is still generous, because the base URL is hand-entered and may
// sit behind a tunnel, but short enough that a poll of a dead daemon does not hold the voice loop
// for long.
private const val REQUEST_TIMEOUT_SECONDS = 30L

// The namespace every call of the agent API lives under, which the base URL in Settings does not
// include.
private val API_PATH_SEGMENTS = listOf("api", "v1")

/** One ticket of the list endpoint, in the order the server returns them, newest first. */
data class SymphonyTicket(
    val id: String,
    val title: String,
    val state: String,
    /** The ticket's project, the server's `repo_url` field: a clone URL or an `owner/name` shorthand. */
    val project: String,
    /** True while the ticket holds an agent reply that has not been read yet. */
    val unread: Boolean,
)

/** One comment of a ticket, oldest first, as the detail endpoint returns them. */
data class SymphonyComment(
    val id: String,
    /** `agent` for a reply Symphony posted, `human` for a reply a person posted. */
    val author: String,
    /** The footer label, such as `final`, `error` or `workspace`; null for a human comment. */
    val kind: String?,
    val unread: Boolean,
    val body: String,
    /** The listening script of an agent reply, or null when the daemon has none stored. */
    val spokenSummary: String?,
)

/** One ticket with every comment, from the detail endpoint. */
data class SymphonyTicketDetail(
    val id: String,
    val title: String,
    val state: String,
    val project: String,
    val description: String,
    val allowedActions: List<String>,
    val comments: List<SymphonyComment>,
)

/** One managed project of the daemon, as the projects endpoint returns it. */
data class SymphonyProject(val name: String, val repoUrl: String)

// A turn ends with `final` (with or without a model suffix), a `context: ... tokens` label,
// `cleanup`, `qa`, `restart` or `error`. Every other kind is a notice that can follow a reply, such
// as `workspace`, `attachments` or `ignored`, and says nothing about the queue. Shared by Symphony
// voice mode and the Symphony ticket tools so the two cannot disagree on what ends a turn.
internal fun symphonyCommentEndsTurn(kind: String?): Boolean = when {
    kind == null -> false
    kind.startsWith("final") -> true
    kind.startsWith("context") -> true
    kind.startsWith("error") -> true
    else -> kind == "cleanup" || kind == "qa" || kind == "restart"
}

/**
 * The agent API of the Symphony daemon, at `/api/v1`.
 *
 * Every call takes the bearer token and answers JSON; the token is only ever put in the header,
 * never in a URL and never in a log. A failure of the API is an [IOException] whose message is the
 * `error` string the daemon wrote for a person to read, so a screen can put it in a bubble.
 *
 * @param baseUrl the daemon's base URL, as entered in Settings, with or without a trailing slash.
 * @param apiToken the value of `webui.api_token` on the daemon.
 */
class SymphonyClient(baseUrl: String, apiToken: String) {
    // Redirects are not followed, so the bearer token cannot be carried to another host by a 3xx
    // from the daemon, which answers every API path itself. Connection retries are off and every
    // POST body is one-shot, so a failed or 503 request is never repeated automatically.
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val authorization = "Bearer $apiToken"

    private val base = baseUrl.trimEnd('/')

    fun shutdown() {
        httpClient.dispatcher.executorService.shutdown()
        // Evicting the pool closes the sockets that are still live, and closing a TLS socket writes
        // a close_notify, which StrictMode forbids on the main thread. The callers stop from there,
        // so the eviction gets a thread of its own.
        Thread { httpClient.connectionPool.evictAll() }.start()
    }

    /**
     * Ticket summaries, newest updated first, with the unread flag of each.
     *
     * The defaults are what Symphony voice mode uses: every ticket the agent is waiting on, with
     * the list carrying the flag itself, so one request serves both the Waiting screen and Find,
     * which filters the unread tickets out of the same list rather than asking the server again.
     * The Symphony ticket tool passes its own state and query filters, including null state for
     * every state.
     */
    suspend fun listTickets(
        state: String? = "Needs Input",
        query: String? = null,
    ): List<SymphonyTicket> = withContext(Dispatchers.IO) {
        val url = apiUrl("tickets").newBuilder().apply {
            state?.takeIf { it.isNotBlank() }?.let { addQueryParameter("state", it) }
            query?.takeIf { it.isNotBlank() }?.let { addQueryParameter("q", it) }
        }.build()
        val tickets = JSONObject(get(url)).getJSONArray("tickets")
        (0 until tickets.length()).map { index ->
            parseTicketSummary(tickets.getJSONObject(index))
        }
    }

    suspend fun getTicket(ticketId: String): SymphonyTicketDetail = withContext(Dispatchers.IO) {
        parseTicketDetail(JSONObject(get(apiUrl("tickets", ticketId))))
    }

    /**
     * Creates a ticket, started when [start] is true and a Draft otherwise. The model is left out
     * so the daemon's default applies.
     */
    suspend fun createTicket(
        title: String,
        description: String,
        project: String,
        start: Boolean,
    ): SymphonyTicketDetail = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("title", title)
            .put("description", description)
            .put("repo_url", project)
            .put("start", start)
        parseTicketDetail(JSONObject(post(apiUrl("tickets"), body.toString())))
    }

    /** Every managed project, with the name a person says and the `repo_url` tickets take. */
    suspend fun listProjects(): List<SymphonyProject> = withContext(Dispatchers.IO) {
        val projects = JSONObject(get(apiUrl("projects"))).getJSONArray("projects")
        (0 until projects.length()).map { index ->
            val project = projects.getJSONObject(index)
            SymphonyProject(
                name = project.getString("name"),
                repoUrl = project.getString("repo_url"),
            )
        }
    }

    /** Starts, or finds, the clip that speaks `Project: <name>. Ticket: <title>`. */
    suspend fun createTitleClip(ticketId: String): String = withContext(Dispatchers.IO) {
        clipUrlOf(
            post(
                apiUrl("speech"),
                JSONObject()
                    .put("source", "title")
                    .put("ticket_id", ticketId)
                    .toString(),
            ),
        )
    }

    /** Starts, or finds, the clip that speaks the agent reply [commentId]. */
    suspend fun createReplyClip(ticketId: String, commentId: String): String =
        withContext(Dispatchers.IO) {
            clipUrlOf(
                post(
                    apiUrl("speech"),
                    JSONObject()
                        .put("source", "reply")
                        .put("ticket_id", ticketId)
                        .put("comment_id", commentId)
                        .toString(),
                ),
            )
        }

    /**
     * Returns the listening script of the agent reply [commentId], generating and storing it on
     * the daemon when it is missing.
     */
    suspend fun requestSpokenSummary(ticketId: String, commentId: String): String? =
        withContext(Dispatchers.IO) {
            val response = JSONObject(
                post(
                    apiUrl("tickets", ticketId, "comments", commentId, "spoken-summary"),
                    JSONObject().toString(),
                ),
            )
            (response.opt("spoken_summary") as? String)?.takeIf { it.isNotBlank() }
        }

    /** Moves the ticket's seen marker to [commentId], which is what clears its unread badge. */
    suspend fun markSeen(ticketId: String, commentId: String): Unit = withContext(Dispatchers.IO) {
        post(
            apiUrl("tickets", ticketId, "seen"),
            JSONObject().put("comment_id", commentId).toString(),
        )
        Unit
    }

    /**
     * Moves the ticket on with the `done` action, which changes the ticket's own state rather than
     * writing a comment.
     */
    suspend fun markDone(ticketId: String) {
        runTicketAction(ticketId, "done")
    }

    /**
     * Applies one action sent through `/actions` (`done`, `park`) and returns the ticket's new
     * state. Starting a ticket has its own endpoint in [startTicket].
     */
    suspend fun runTicketAction(ticketId: String, action: String): String =
        withContext(Dispatchers.IO) {
            val ticket = JSONObject(
                post(
                    apiUrl("tickets", ticketId, "actions"),
                    JSONObject().put("action", action).toString(),
                ),
            )
            ticket.getString("state")
        }

    /**
     * Starts the ticket's agent and returns the ticket's new state.
     *
     * Starting has its own endpoint that returns the ticket detail rather than an action of
     * `/actions`, which is why it is not just another name passed to [runTicketAction].
     */
    suspend fun startTicket(ticketId: String): String =
        withContext(Dispatchers.IO) {
            val ticket = JSONObject(
                post(apiUrl("tickets", ticketId, "start"), JSONObject().toString()),
            )
            ticket.getString("state")
        }

    // The key makes a repeated send of the same answer return the first comment instead of posting
    // a second one, even when the ticket has moved on in the meantime.
    suspend fun postComment(ticketId: String, body: String, idempotencyKey: String): Unit =
        withContext(Dispatchers.IO) {
            post(
                apiUrl("tickets", ticketId, "comments"),
                JSONObject()
                    .put("body", body)
                    .put("idempotency_key", idempotencyKey)
                    .toString(),
            )
            Unit
        }

    private fun apiUrl(vararg pathSegments: String): HttpUrl {
        val builder = base.toHttpUrl().newBuilder()
        API_PATH_SEGMENTS.forEach { builder.addPathSegment(it) }
        pathSegments.forEach { builder.addPathSegment(it) }
        return builder.build()
    }

    private suspend fun get(url: HttpUrl): String {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", authorization)
            .get()
            .build()
        return execute(request)
    }

    // The daemon refuses a chunked body, so every body carries an explicit Content-Length. The
    // body is one-shot because OkHttp would otherwise replay the POST after a 503 with
    // Retry-After: 0, and a ticket action or new ticket must never be sent twice.
    private suspend fun post(url: HttpUrl, json: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", authorization)
            .post(oneShotJsonBody(json))
            .build()
        return execute(request)
    }

    private suspend fun execute(request: Request): String =
        httpClient.newCall(request).awaitBody { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw SymphonyApiException(
                    message = symphonyErrorMessage(response.code, body),
                    hint = symphonyErrorHint(body),
                )
            }
            body
        }

    private fun clipUrlOf(clip: String): String = JSONObject(clip).getString("url")

    private fun parseTicketSummary(ticket: JSONObject): SymphonyTicket = SymphonyTicket(
        id = ticket.getString("id"),
        title = ticket.getString("title"),
        state = ticket.getString("state"),
        project = ticket.getString("repo_url"),
        unread = ticket.getBoolean("unread"),
    )

    private fun parseTicketDetail(ticket: JSONObject): SymphonyTicketDetail {
        val actions = ticket.optJSONArray("allowed_actions") ?: JSONArray()
        return SymphonyTicketDetail(
            id = ticket.getString("id"),
            title = ticket.getString("title"),
            state = ticket.getString("state"),
            project = ticket.getString("repo_url"),
            description = (ticket.opt("description") as? String).orEmpty(),
            allowedActions = (0 until actions.length()).map { index -> actions.getString(index) },
            comments = parseComments(ticket),
        )
    }

    private fun parseComments(ticket: JSONObject): List<SymphonyComment> {
        val comments = ticket.getJSONArray("comments")
        return (0 until comments.length()).map { index ->
            val comment = comments.getJSONObject(index)
            SymphonyComment(
                id = comment.getString("id"),
                author = comment.getString("author"),
                // A human comment has no footer label, and null is what tells it from a notice.
                kind = if (comment.isNull("kind")) null else comment.getString("kind"),
                unread = comment.getBoolean("unread"),
                body = comment.getString("body"),
                spokenSummary = (comment.opt("spoken_summary") as? String)
                    ?.takeIf { it.isNotBlank() },
            )
        }
    }
}

private fun oneShotJsonBody(json: String): RequestBody {
    val bytes = json.toByteArray(Charsets.UTF_8)
    return object : RequestBody() {
        override fun contentType(): MediaType = JSON_MEDIA_TYPE

        override fun contentLength(): Long = bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }

        override fun isOneShot(): Boolean = true
    }
}

// OkHttp's synchronous execute() cannot be interrupted by coroutine cancellation, so every call is
// enqueued and cancelled with its coroutine. The body is consumed inside that cancellable section
// rather than after it: a request can wait a long time for the daemon to answer, so a cancellation
// has to reach the socket instead of waiting for the read timeout. The clip player's completion
// check goes through the same function.
internal suspend fun <T> Call.awaitBody(consume: (Response) -> T): T {
    val result = CompletableDeferred<T>()
    enqueue(object : Callback {
        override fun onFailure(call: Call, exception: IOException) {
            result.completeExceptionally(exception)
        }

        override fun onResponse(call: Call, response: Response) {
            try {
                // use() closes the response on every path, a cancellation during the read included.
                result.complete(response.use(consume))
            } catch (exception: Throwable) {
                // OkHttp's thread must not throw, so the failure is handed to the coroutine.
                result.completeExceptionally(exception)
            }
        }
    })
    try {
        return result.await()
    } finally {
        // A stalled body blocks on the socket, so the cancellation has to reach the call itself and
        // not only the coroutine that is waiting for it.
        cancel()
    }
}

internal class SymphonyApiException(message: String, val hint: String) : IOException(message)

// Every failure of the API is {"error": ..., "hint": ...}. The error string is the one written for
// a person to read, unlike the hint, which is for an agent and names API paths, so only the error
// becomes the exception's message. The Symphony ticket tool results append the hint separately.
internal fun symphonyErrorMessage(code: Int, body: String): String {
    val error = try {
        JSONObject(body).optString("error")
    } catch (_: JSONException) {
        ""
    }
    return error.ifBlank { "Symphony answered $code" }
}

internal fun symphonyErrorHint(body: String): String = try {
    (JSONObject(body).opt("hint") as? String).orEmpty()
} catch (_: JSONException) {
    ""
}
