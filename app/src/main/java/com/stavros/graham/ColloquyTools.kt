package com.stavros.graham

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference

private const val CURRENT_TIME_TOOL_NAME = "get_current_time"
private const val CURRENT_TIME_DESCRIPTION =
    "Get the phone's current local date, time and time zone. Use it when the user asks what " +
        "the time or date is."

/**
 * The answer of a [ColloquyToolDefinition.check].
 *
 * @param rejection a message that goes back to the model as the tool's result, in place of the
 * call being made; the call then does not end the turn. Null lets the call go ahead.
 * @param action what the ending runs instead of the tool, for a check that has already resolved
 * what the action needs: resolving it again would be a second query. Null leaves the tool's own
 * run to act.
 */
class ToolCheck(
    val rejection: String? = null,
    val action: (suspend () -> String)? = null,
)

/**
 * One tool Colloquy may call, with the declaration sent to the server and the handler that runs
 * it. The phone, Symphony, home and time tools all use this one shape, so the combined session
 * has no second copy of any check or action.
 */
internal class ColloquyToolDefinition(
    val declaration: ColloquyTool,
    val endsConversation: Boolean = false,
    val check: (suspend (JSONObject) -> ToolCheck)? = null,
    val run: suspend (JSONObject) -> String,
) {
    val name: String
        get() = declaration.name
}

/**
 * Builds the one ordered tool list of a Colloquy session from the combined tools.
 *
 * The home tools come from the parsed Settings catalogue and are left out entirely when the
 * catalogue or home command URL is unusable, so a disabled home setup exposes no home controls.
 * The Symphony declarations keep their spoken read-back instructions and confirmation wording.
 */
internal fun buildColloquyToolDefinitions(
    phoneTools: List<ColloquyToolDefinition>,
    homeTools: HomeTools?,
    executeSymphony: suspend (String, JSONObject) -> String,
    localTime: () -> String = { currentLocalTimeText() },
): List<ColloquyToolDefinition> {
    val definitions = mutableListOf<ColloquyToolDefinition>()
    definitions.addAll(phoneTools)
    definitions.add(currentTimeDefinition(localTime))
    if (homeTools != null) {
        homeTools.declarations.forEach { declaration ->
            definitions.add(
                ColloquyToolDefinition(
                    declaration = declaration,
                    run = { arguments ->
                        try {
                            homeTools.execute(declaration.name, arguments)
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (_: Exception) {
                            "failed: network error"
                        }
                    },
                ),
            )
        }
    }
    symphonyToolDeclarations().forEach { declaration ->
        definitions.add(
            ColloquyToolDefinition(
                declaration = declaration,
                run = { arguments -> executeSymphony(declaration.name, arguments) },
            ),
        )
    }
    val names = definitions.map { definition -> definition.name }
    require(names.toSet().size == names.size) { "Colloquy tool names must be unique" }
    return definitions
}

private fun currentLocalTimeText(): String {
    // SimpleDateFormat keeps the tool usable on API 24 and 25, where java.time does not exist, and
    // a fresh formatter per call avoids sharing its mutable state between overlapping tool calls.
    val dateTime = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.getDefault()).format(Date())
    return "$dateTime, ${TimeZone.getDefault().id}"
}

private fun currentTimeDefinition(localTime: () -> String): ColloquyToolDefinition =
    ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = CURRENT_TIME_TOOL_NAME,
            description = CURRENT_TIME_DESCRIPTION,
            parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        run = { localTime() },
    )

private data class CallKey(val turn: Int, val id: String)

private data class BatchKey(val turn: Int, val ids: Set<String>)

private sealed interface CallOutcome {
    data class Result(val content: String) : CallOutcome

    data class AcceptedEnding(
        val definition: ColloquyToolDefinition,
        val arguments: JSONObject,
        val action: (suspend () -> String)?,
    ) : CallOutcome
}

private class ColloquyEndingAction(
    private val definition: ColloquyToolDefinition,
    private val arguments: JSONObject,
    private val action: (suspend () -> String)?,
) {
    suspend fun perform() {
        val resolved = action
        if (resolved != null) resolved() else definition.run(arguments)
    }
}

private class PendingEnding(
    val turn: Int,
    val ending: CallOutcome.AcceptedEnding,
)

private class BatchCall(
    val call: ColloquyToolCall,
    val deferred: CompletableDeferred<CallOutcome>,
)

private class NewCall(
    val call: ColloquyToolCall,
    val deferred: CompletableDeferred<CallOutcome>,
)

/**
 * Thread-safe ownership of one Colloquy session's tool execution and accepted ending action.
 *
 * Closing the transport revokes ownership synchronously without taking any lock, so workers that
 * were queued before the close cannot execute a tool afterwards. An intentional release claims
 * ownership before it stops the session, but only the local [ColloquyCloseReason.Stopped] close
 * acknowledges it; a remote close or failure during teardown revokes ownership instead, and the
 * ending action requires that the local stop actually won.
 */
class ColloquyToolOwnership {
    private enum class State { ACTIVE, RELEASING, RELEASED, REVOKED }

    private val state = AtomicReference(State.ACTIVE)

    val isActive: Boolean
        get() = state.get() == State.ACTIVE

    val isReleased: Boolean
        get() = state.get() == State.RELEASED

    /** Claims an intentional release before the session is stopped. */
    fun beginRelease(): Boolean = state.compareAndSet(State.ACTIVE, State.RELEASING)

    /** Called synchronously when the transport closes; only a local stop acknowledges release. */
    fun onTransportClosed(reason: ColloquyCloseReason) {
        while (true) {
            val current = state.get()
            val next = when {
                current == State.RELEASING && reason == ColloquyCloseReason.Stopped -> State.RELEASED
                current == State.ACTIVE || current == State.RELEASING -> State.REVOKED
                else -> return
            }
            if (state.compareAndSet(current, next)) return
        }
    }

    /** Revokes ownership for a local teardown or replacement, including during release. */
    fun revoke() {
        state.set(State.REVOKED)
    }
}

/**
 * Coordinates the tool calls of one Colloquy session.
 *
 * Calls are executed by turn and id at most once, however many times the server repeats a batch.
 * Ordinary calls run off the session's callback thread and their whole batch is answered with one
 * `tool.results` message, without touching playback or speech. A refused ending is an ordinary
 * result and the session goes on. An accepted ending cancels the other calls still pending, sends
 * no result for its batch and waits for that turn's `reply.spoken`. It then awaits [releaseSession]
 * until it reports that the session really was released, and only if it still owns the session
 * performs the action. Stopping wins at any point, cancels the release and drops the action.
 */
internal class ColloquyToolCoordinator(
    definitions: List<ColloquyToolDefinition>,
    scope: CoroutineScope,
    private val sendToolResults: (List<ColloquyToolResult>) -> Boolean,
    private val releaseSession: suspend () -> Boolean,
    private val ownership: ColloquyToolOwnership = ColloquyToolOwnership(),
    private val onEndingFailure: (String) -> Unit = {},
) {
    val declarations: List<ColloquyTool> = definitions.map { definition -> definition.declaration }

    private val definitionsByName: Map<String, ColloquyToolDefinition> =
        definitions.associateBy { definition -> definition.name }

    private val lock = Any()
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val coordinatorScope = CoroutineScope(scope.coroutineContext + job)

    private var stopped = false
    private var endingAccepted = false
    private var pendingEnding: PendingEnding? = null
    private val workJobs = mutableSetOf<Job>()
    private val spokenTurns = mutableSetOf<Int>()
    private val startedBatchKeys = mutableSetOf<BatchKey>()
    private val callOutcomes = mutableMapOf<CallKey, CompletableDeferred<CallOutcome>>()

    init {
        require(definitionsByName.size == definitions.size) { "Colloquy tool names must be unique" }
    }

    fun onToolCalls(turn: Int, calls: List<ColloquyToolCall>) {
        if (calls.isEmpty()) return
        val newCalls = mutableListOf<NewCall>()
        val batchCalls: List<BatchCall>
        synchronized(lock) {
            if (stopped || endingAccepted || !ownership.isActive) return
            val batchKey = BatchKey(turn, calls.map { call -> call.id }.toSet())
            if (!startedBatchKeys.add(batchKey)) return
            batchCalls = calls.map { call ->
                val callKey = CallKey(turn, call.id)
                val existing = callOutcomes[callKey]
                val deferred = if (existing != null) {
                    existing
                } else {
                    CompletableDeferred<CallOutcome>().also { created ->
                        callOutcomes[callKey] = created
                        newCalls.add(NewCall(call, created))
                    }
                }
                BatchCall(call, deferred)
            }
        }
        newCalls.forEach { newCall ->
            launchWork { executeCall(newCall.call, newCall.deferred) }
        }
        launchWork { runBatch(turn, batchCalls) }
    }

    private fun launchWork(block: suspend CoroutineScope.() -> Unit) {
        val workJob = coordinatorScope.launch(block = block)
        val cancelNow = synchronized(lock) {
            if (stopped || endingAccepted || !ownership.isActive) {
                true
            } else {
                workJobs.add(workJob)
                false
            }
        }
        if (cancelNow) {
            workJob.cancel()
        } else {
            workJob.invokeOnCompletion {
                synchronized(lock) { workJobs.remove(workJob) }
            }
        }
    }

    fun onReplySpoken(turn: Int) {
        var endingToStart: ColloquyEndingAction? = null
        synchronized(lock) {
            if (stopped || !ownership.isActive) return
            spokenTurns.add(turn)
            val pending = pendingEnding
            if (pending != null && pending.turn == turn) {
                pendingEnding = null
                endingToStart = pending.ending.toAction()
            }
        }
        if (endingToStart != null) launchEnding(endingToStart!!)
    }

    /** Stops tool coordination for good and drops every result and action still pending. */
    fun stop() {
        val jobsToCancel = synchronized(lock) {
            stopped = true
            pendingEnding = null
            workJobs.toList().also { workJobs.clear() }
        }
        jobsToCancel.forEach { workJob -> workJob.cancel() }
        job.cancel()
    }

    private suspend fun executeCall(
        call: ColloquyToolCall,
        deferred: CompletableDeferred<CallOutcome>,
    ) {
        val outcome = try {
            runCall(call)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            CallOutcome.Result(exception.message ?: exception.toString())
        }
        deferred.complete(outcome)
    }

    private fun requireOwnedForRun() {
        synchronized(lock) {
            if (stopped || !ownership.isActive) {
                throw CancellationException("Colloquy tools no longer own the session")
            }
        }
    }

    private suspend fun runCall(call: ColloquyToolCall): CallOutcome {
        requireOwnedForRun()
        val definition = definitionsByName[call.name]
            ?: return CallOutcome.Result("Unknown tool: ${call.name}")
        val arguments = try {
            parseColloquyArguments(call.arguments)
        } catch (exception: JSONException) {
            return CallOutcome.Result("Invalid arguments: ${exception.message ?: "invalid JSON"}")
        }
        requireOwnedForRun()
        if (definition.endsConversation) {
            val check = runCheck(definition, arguments)
            val rejection = check.rejection
            if (rejection != null) return CallOutcome.Result(rejection)
            requireOwnedForRun()
            return CallOutcome.AcceptedEnding(definition, arguments, check.action)
        }
        return CallOutcome.Result(runTool(definition, arguments))
    }

    private suspend fun runCheck(
        definition: ColloquyToolDefinition,
        arguments: JSONObject,
    ): ToolCheck {
        requireOwnedForRun()
        return try {
            definition.check?.invoke(arguments) ?: ToolCheck()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            ToolCheck(rejection = exception.message ?: exception.toString())
        }
    }

    private suspend fun runTool(
        definition: ColloquyToolDefinition,
        arguments: JSONObject,
    ): String {
        requireOwnedForRun()
        return try {
            definition.run(arguments)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            exception.message ?: exception.toString()
        }
    }

    private suspend fun runBatch(turn: Int, batchCalls: List<BatchCall>) {
        val outcomes = batchCalls.map { batchCall -> batchCall.deferred.await() }
        val acceptedEnding = outcomes.filterIsInstance<CallOutcome.AcceptedEnding>().firstOrNull()
        if (acceptedEnding != null) {
            scheduleEnding(turn, acceptedEnding)
            return
        }
        val results = batchCalls.mapIndexed { index, batchCall ->
            val outcome = outcomes[index] as CallOutcome.Result
            ColloquyToolResult(batchCall.call.id, outcome.content)
        }
        synchronized(lock) {
            if (stopped || endingAccepted || !ownership.isActive) return
        }
        sendToolResults(results)
    }

    private fun scheduleEnding(turn: Int, ending: CallOutcome.AcceptedEnding) {
        var endingToStart: ColloquyEndingAction? = null
        val jobsToCancel: List<Job>
        synchronized(lock) {
            if (stopped || endingAccepted) return
            endingAccepted = true
            jobsToCancel = workJobs.toList()
            workJobs.clear()
            if (turn in spokenTurns) {
                endingToStart = ending.toAction()
            } else {
                pendingEnding = PendingEnding(turn, ending)
            }
        }
        jobsToCancel.forEach { workJob -> workJob.cancel() }
        if (endingToStart != null) launchEnding(endingToStart!!)
    }

    private fun CallOutcome.AcceptedEnding.toAction(): ColloquyEndingAction =
        ColloquyEndingAction(definition, arguments, action)

    private fun launchEnding(action: ColloquyEndingAction) {
        coordinatorScope.launch {
            try {
                synchronized(lock) {
                    if (stopped || !ownership.isActive) return@launch
                }
                val released = releaseSession()
                if (!released) return@launch
                synchronized(lock) {
                    if (stopped || !ownership.isReleased) return@launch
                    stopped = true
                }
                currentCoroutineContext().ensureActive()
                action.perform()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                onEndingFailure(exception.message ?: exception.toString())
            }
        }
    }
}

/**
 * The combined phone, Symphony, home and time tools for one Colloquy session.
 *
 * Create this once per session and pass [declarations] to [ColloquySession]. Call
 * [onToolCalls] and [onReplySpoken] from the session listener, and [stop] when the user stops or
 * the session closes. [sendToolResults] should forward to [ColloquySession.sendToolResults], and
 * [releaseSession] is a suspending release that returns true only when it owns the session and
 * really released its audio and screen before the ending action runs.
 */
class ColloquyTools internal constructor(
    val declarations: List<ColloquyTool>,
    private val coordinator: ColloquyToolCoordinator,
) {
    fun onToolCalls(turn: Int, calls: List<ColloquyToolCall>) = coordinator.onToolCalls(turn, calls)

    fun onReplySpoken(turn: Int) = coordinator.onReplySpoken(turn)

    fun stop() = coordinator.stop()

    companion object {
        fun forConversation(
            context: Context,
            settings: Settings,
            scope: CoroutineScope,
            sendToolResults: (List<ColloquyToolResult>) -> Boolean,
            releaseSession: suspend () -> Boolean,
            ownership: ColloquyToolOwnership = ColloquyToolOwnership(),
            onEndingFailure: (String) -> Unit,
            onPendingCall: (PendingCall) -> Unit,
            onSymphonyRequested: () -> Unit,
        ): ColloquyTools {
            val homeTools = when (
                val loaded = loadHomeTools(settings.homeCommandCatalogue, settings.homeCommandUrl)
            ) {
                is HomeToolsResult.Available -> loaded.homeTools
                is HomeToolsResult.Disabled -> null
            }
            val phoneTools = PhoneTools.forConversation(
                context = context,
                settings = settings,
                onEndingFailure = onEndingFailure,
                onPendingCall = onPendingCall,
                onSymphonyRequested = onSymphonyRequested,
            )
            val definitions = buildColloquyToolDefinitions(
                phoneTools = phoneTools,
                homeTools = homeTools,
                executeSymphony = { name, arguments ->
                    executeSymphonyTool(name, arguments, settings)
                },
            )
            return fromDefinitions(
                definitions = definitions,
                scope = scope,
                sendToolResults = sendToolResults,
                releaseSession = releaseSession,
                ownership = ownership,
                onEndingFailure = onEndingFailure,
            )
        }

        internal fun fromDefinitions(
            definitions: List<ColloquyToolDefinition>,
            scope: CoroutineScope,
            sendToolResults: (List<ColloquyToolResult>) -> Boolean,
            releaseSession: suspend () -> Boolean,
            ownership: ColloquyToolOwnership = ColloquyToolOwnership(),
            onEndingFailure: (String) -> Unit = {},
        ): ColloquyTools {
            val coordinator = ColloquyToolCoordinator(
                definitions = definitions,
                scope = scope,
                sendToolResults = sendToolResults,
                releaseSession = releaseSession,
                ownership = ownership,
                onEndingFailure = onEndingFailure,
            )
            return ColloquyTools(
                declarations = definitions.map { definition -> definition.declaration },
                coordinator = coordinator,
            )
        }
    }
}

private fun parseColloquyArguments(raw: String): JSONObject {
    if (raw.isBlank()) return JSONObject()
    return JSONObject(raw)
}
