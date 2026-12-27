package com.stavros.graham

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private class ManualDispatcher : CoroutineDispatcher() {
    private val tasks = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.addLast(block)
    }

    fun runAll() {
        while (tasks.isNotEmpty()) {
            tasks.removeFirst().run()
        }
    }
}

private class CoordinatorFixture(
    definitions: List<ColloquyToolDefinition>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
    release: suspend () -> Boolean = { true },
    ownership: ColloquyToolOwnership = ColloquyToolOwnership(),
) {
    val events = mutableListOf<String>()
    val resultBatches = mutableListOf<List<ColloquyToolResult>>()
    val failures = mutableListOf<String>()
    var releaseCount = 0

    val coordinator = ColloquyToolCoordinator(
        definitions = definitions,
        scope = scope,
        sendToolResults = { results ->
            resultBatches.add(results.toList())
            events.add(
                "results:" + results.joinToString(";") { result ->
                    "${result.id}=${result.content}"
                },
            )
            true
        },
        releaseSession = {
            releaseCount++
            events.add("release")
            val result = release()
            if (result && ownership.isActive) {
                ownership.beginRelease()
                ownership.onTransportClosed(ColloquyCloseReason.Stopped)
            }
            result
        },
        ownership = ownership,
        onEndingFailure = { message ->
            failures.add(message)
            events.add("failure:$message")
        },
    )
}

private fun emptyParameters(): JSONObject =
    JSONObject().put("type", "object").put("properties", JSONObject())

private fun syntheticTool(
    name: String,
    endsConversation: Boolean = false,
    check: (suspend (JSONObject) -> ToolCheck)? = null,
    run: suspend (JSONObject) -> String = { "ok" },
): ColloquyToolDefinition =
    ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = name,
            description = "Synthetic $name.",
            parameters = emptyParameters(),
        ),
        endsConversation = endsConversation,
        check = check,
        run = run,
    )

private fun call(id: String, name: String, arguments: String = "{}"): ColloquyToolCall =
    ColloquyToolCall(id = id, name = name, arguments = arguments)

class ColloquyToolsTest {
    @Test
    fun declarationsCombinePhoneSymphonyTimeAndOnlyAvailableHomeTools() {
        val phoneTools = listOf(
            ColloquyToolDefinition(
                declaration = ColloquyTool(
                    name = "hang_up",
                    description = "Hang up.",
                    parameters = emptyParameters(),
                ),
                endsConversation = true,
                run = { "" },
            ),
            ColloquyToolDefinition(
                declaration = ColloquyTool(
                    name = "set_tones",
                    description = "Set the tones.",
                    parameters = emptyParameters(),
                ),
                run = { "tones" },
            ),
        )
        val homeCatalogue = """
            {
              "commands": [
                {
                  "command": "tv on|off",
                  "target": "tv",
                  "targets": ["tv"],
                  "actions": ["on", "off"],
                  "values": {}
                }
              ]
            }
        """.trimIndent()
        val homeTools = (loadHomeTools(homeCatalogue, "https://gweet.example/hook?key=secret")
            as HomeToolsResult.Available).homeTools
        val definitions = buildColloquyToolDefinitions(
            phoneTools = phoneTools,
            homeTools = homeTools,
            executeSymphony = { _, _ -> "symphony" },
            localTime = { "Monday 1 January 2026, 12:00, UTC" },
        )
        val names = definitions.map { definition -> definition.name }

        assertEquals(
            listOf("hang_up", "set_tones", "get_current_time", "set_device", "open_building_door") +
                symphonyToolDeclarations().map { declaration -> declaration.name },
            names,
        )
        assertTrue(definitions.first { it.name == "hang_up" }.endsConversation)

        val byName = definitions.associateBy { definition -> definition.name }
        definitions.forEach { definition ->
            assertFalse(definition.declaration.description.contains("ask_stavrobot"))
        }
        val createDescription = byName.getValue("symphony_create_ticket").declaration.description
        assertTrue(
            createDescription.contains(
                "read the title, project and description back to the user and wait for their spoken yes",
            ),
        )
        val commentDescription = byName.getValue("symphony_add_comment").declaration.description
        assertTrue(
            commentDescription.contains(
                "read the comment text back to the user and wait for their spoken yes",
            ),
        )
        val actionDescription = byName.getValue("symphony_ticket_action").declaration.description
        assertTrue(
            actionDescription.contains(
                "Before calling with start, read the ticket back to the user and wait for their spoken yes",
            ),
        )
        assertTrue(
            actionDescription.contains(
                "Call done or park only when the user explicitly asks",
            ),
        )

        val fixture = CoordinatorFixture(definitions)
        fixture.coordinator.onToolCalls(1, listOf(call("time", "get_current_time")))
        assertEquals(1, fixture.resultBatches.size)
        assertEquals(
            "Monday 1 January 2026, 12:00, UTC",
            fixture.resultBatches.single().single().content,
        )
    }

    @Test
    fun disabledHomeSetupExposesNoHomeTools() {
        val definitions = buildColloquyToolDefinitions(
            phoneTools = emptyList(),
            homeTools = null,
            executeSymphony = { _, _ -> "symphony" },
            localTime = { "time" },
        )
        val names = definitions.map { definition -> definition.name }

        assertEquals(
            listOf("get_current_time") +
                symphonyToolDeclarations().map { declaration -> declaration.name },
            names,
        )
        assertFalse(names.contains("set_lights"))
        assertFalse(names.contains("open_building_door"))
    }

    @Test
    fun acceptedPhoneToolEndingKeepsItsCheckAction() {
        var actionRan = false
        val phoneTool = ColloquyToolDefinition(
            declaration = ColloquyTool(
                name = "call_contact",
                description = "Call a contact.",
                parameters = emptyParameters(),
            ),
            endsConversation = true,
            check = {
                ToolCheck(
                    action = {
                        actionRan = true
                        ""
                    },
                )
            },
            run = { error("run must not be used when the check resolved the action") },
        )
        val definitions = buildColloquyToolDefinitions(
            phoneTools = listOf(phoneTool),
            homeTools = null,
            executeSymphony = { _, _ -> "symphony" },
            localTime = { "time" },
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(1, listOf(call("c", "call_contact")))
        assertTrue(fixture.resultBatches.isEmpty())
        assertFalse(actionRan)

        fixture.coordinator.onReplySpoken(1)
        assertTrue(actionRan)
        assertEquals(listOf("release"), fixture.events)
    }

    @Test
    fun ordinaryCallsRunOnceByTurnAndIdAndAnswerOneBatch() {
        val runCounts = mutableMapOf<String, Int>()
        val definitions = listOf(
            syntheticTool("first") { arguments ->
                runCounts["first"] = (runCounts["first"] ?: 0) + 1
                "one:${arguments.getString("value")}"
            },
            syntheticTool("second", run = {
                runCounts["second"] = (runCounts["second"] ?: 0) + 1
                "two"
            }),
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(
            1,
            listOf(
                call("a", "first", """{"value":"x"}"""),
                call("b", "second"),
            ),
        )
        assertEquals(mapOf("first" to 1, "second" to 1), runCounts)
        assertEquals(1, fixture.resultBatches.size)
        assertEquals(
            listOf(
                ColloquyToolResult("a", "one:x"),
                ColloquyToolResult("b", "two"),
            ),
            fixture.resultBatches.single(),
        )

        fixture.coordinator.onToolCalls(
            1,
            listOf(
                call("a", "first", """{"value":"x"}"""),
                call("b", "second"),
            ),
        )
        assertEquals(1, fixture.resultBatches.size)
        assertEquals(1, runCounts["first"])

        fixture.coordinator.onToolCalls(1, listOf(call("a", "first", """{"value":"again"}""")))
        assertEquals(1, runCounts["first"])
        assertEquals(2, fixture.resultBatches.size)
        assertEquals("one:x", fixture.resultBatches[1].single().content)

        fixture.coordinator.onToolCalls(2, listOf(call("a", "first", """{"value":"y"}""")))
        assertEquals(2, runCounts["first"])
        assertEquals(3, fixture.resultBatches.size)
        assertEquals("one:y", fixture.resultBatches[2].single().content)
    }

    @Test
    fun undeclaredToolsAndInvalidArgumentsReturnResultsWithoutExecuting() {
        val ran = mutableListOf<String>()
        val definitions = listOf(
            syntheticTool("known", run = {
                ran.add("known")
                "known result"
            }),
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(
            1,
            listOf(
                call("u", "unknown_tool"),
                call("i", "known", "{not json"),
                call("b", "known", ""),
                call("k", "known"),
            ),
        )
        assertEquals(listOf("known", "known"), ran)
        assertEquals(1, fixture.resultBatches.size)
        val results = fixture.resultBatches.single().associate { result ->
            result.id to result.content
        }
        assertTrue(results.getValue("u").startsWith("Unknown tool: unknown_tool"))
        assertTrue(results.getValue("i").startsWith("Invalid arguments:"))
        assertEquals("known result", results.getValue("b"))
        assertEquals("known result", results.getValue("k"))
    }

    @Test
    fun overlappingBatchesAnswerIndependentlyWithoutReleasingTheSession() {
        val slowGate = CompletableDeferred<Unit>()
        val definitions = listOf(
            syntheticTool("slow", run = {
                slowGate.await()
                "slow result"
            }),
            syntheticTool("fast", run = { "fast result" }),
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(1, listOf(call("slow-id", "slow")))
        assertTrue(fixture.resultBatches.isEmpty())

        fixture.coordinator.onToolCalls(2, listOf(call("fast-id", "fast")))
        assertEquals(1, fixture.resultBatches.size)
        assertEquals("fast-id", fixture.resultBatches.single().single().id)

        slowGate.complete(Unit)
        assertEquals(2, fixture.resultBatches.size)
        assertEquals("slow-id", fixture.resultBatches[1].single().id)
        assertEquals(0, fixture.releaseCount)
        assertEquals(listOf("results:fast-id=fast result", "results:slow-id=slow result"), fixture.events)
    }

    @Test
    fun refusedEndingIsAnOrdinaryResultAndLaterCallsStillRun() {
        var checkCount = 0
        var actionCount = 0
        val definitions = listOf(
            syntheticTool(
                "call_contact",
                endsConversation = true,
                check = {
                    checkCount++
                    ToolCheck(rejection = "The contacts permission is not granted, so no call was made.")
                },
                run = {
                    actionCount++
                    ""
                },
            ),
            syntheticTool("set_tones", run = { "The tones are on." }),
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(
            1,
            listOf(
                call("c", "call_contact", """{"name":"Anna"}"""),
                call("t", "set_tones"),
            ),
        )
        assertEquals(1, checkCount)
        assertEquals(0, actionCount)
        assertEquals(0, fixture.releaseCount)
        assertEquals(1, fixture.resultBatches.size)
        assertEquals(
            listOf(
                ColloquyToolResult("c", "The contacts permission is not granted, so no call was made."),
                ColloquyToolResult("t", "The tones are on."),
            ),
            fixture.resultBatches.single(),
        )

        fixture.coordinator.onToolCalls(2, listOf(call("t2", "set_tones")))
        assertEquals(2, fixture.resultBatches.size)
        assertEquals("The tones are on.", fixture.resultBatches[1].single().content)
    }

    @Test
    fun acceptedEndingWaitsForMatchingSpokenThenReleasesBeforeActionWithoutResults() {
        lateinit var fixture: CoordinatorFixture
        val definitions = listOf(
            syntheticTool("hang_up", endsConversation = true, run = {
                fixture.events.add("action")
                ""
            }),
        )
        fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(5, listOf(call("h", "hang_up")))
        assertTrue(fixture.resultBatches.isEmpty())
        assertTrue(fixture.events.isEmpty())

        fixture.coordinator.onReplySpoken(4)
        assertTrue(fixture.events.isEmpty())
        assertEquals(0, fixture.releaseCount)

        fixture.coordinator.onReplySpoken(5)
        assertEquals(listOf("release", "action"), fixture.events)
        assertEquals(1, fixture.releaseCount)
        assertTrue(fixture.resultBatches.isEmpty())
    }

    @Test
    fun endingStillRunsWhenSpokenArrivesBeforeCheckCompletes() {
        val checkGate = CompletableDeferred<Unit>()
        lateinit var fixture: CoordinatorFixture
        val definitions = listOf(
            syntheticTool(
                "hang_up",
                endsConversation = true,
                check = {
                    checkGate.await()
                    ToolCheck()
                },
                run = {
                    fixture.events.add("action")
                    ""
                },
            ),
        )
        fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(7, listOf(call("h", "hang_up")))
        fixture.coordinator.onReplySpoken(7)
        assertTrue(fixture.events.isEmpty())

        checkGate.complete(Unit)
        assertEquals(listOf("release", "action"), fixture.events)
        assertEquals(1, fixture.releaseCount)
    }

    @Test
    fun acceptedEndingSuppressesWholeBatchResultsAndIgnoresLaterBatches() {
        var ordinaryRuns = 0
        lateinit var fixture: CoordinatorFixture
        val definitions = listOf(
            syntheticTool("ordinary", run = {
                ordinaryRuns++
                "ordinary result"
            }),
            syntheticTool("hang_up", endsConversation = true, run = {
                fixture.events.add("action")
                ""
            }),
        )
        fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(
            1,
            listOf(call("o", "ordinary"), call("h", "hang_up")),
        )
        assertEquals(1, ordinaryRuns)
        assertTrue(fixture.resultBatches.isEmpty())
        assertTrue(fixture.events.isEmpty())

        fixture.coordinator.onToolCalls(2, listOf(call("o2", "ordinary")))
        assertEquals(1, ordinaryRuns)
        fixture.coordinator.onReplySpoken(1)
        assertEquals(listOf("release", "action"), fixture.events)
        assertTrue(fixture.resultBatches.isEmpty())
    }

    @Test
    fun ordinaryBatchFinishingAfterEndingAcceptedSendsNoResults() {
        val slowGate = CompletableDeferred<Unit>()
        lateinit var fixture: CoordinatorFixture
        val definitions = listOf(
            syntheticTool("slow", run = {
                slowGate.await()
                "slow result"
            }),
            syntheticTool("hang_up", endsConversation = true, run = {
                fixture.events.add("action")
                ""
            }),
        )
        fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(1, listOf(call("s", "slow")))
        fixture.coordinator.onToolCalls(2, listOf(call("h", "hang_up")))
        slowGate.complete(Unit)
        assertTrue(fixture.resultBatches.isEmpty())
        assertTrue(fixture.events.isEmpty())

        fixture.coordinator.onReplySpoken(2)
        assertEquals(listOf("release", "action"), fixture.events)
        assertTrue(fixture.resultBatches.isEmpty())
    }

    @Test
    fun stopDropsPendingEndingAndIgnoresLateEvents() {
        var actionRuns = 0
        var ordinaryRuns = 0
        val definitions = listOf(
            syntheticTool("hang_up", endsConversation = true, run = {
                actionRuns++
                ""
            }),
            syntheticTool("ordinary", run = {
                ordinaryRuns++
                "ordinary"
            }),
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(1, listOf(call("h", "hang_up")))
        fixture.coordinator.stop()
        fixture.coordinator.onReplySpoken(1)
        fixture.coordinator.onToolCalls(2, listOf(call("o", "ordinary")))

        assertEquals(0, actionRuns)
        assertEquals(0, ordinaryRuns)
        assertEquals(0, fixture.releaseCount)
        assertTrue(fixture.resultBatches.isEmpty())
    }

    @Test
    fun stopPreventsResultsAndEndingsFromInFlightTools() {
        val runGate = CompletableDeferred<Unit>()
        val checkGate = CompletableDeferred<Unit>()
        var endingRuns = 0
        val definitions = listOf(
            syntheticTool("slow", run = {
                runGate.await()
                "slow"
            }),
            syntheticTool(
                "hang_up",
                endsConversation = true,
                check = {
                    checkGate.await()
                    ToolCheck()
                },
                run = {
                    endingRuns++
                    ""
                },
            ),
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(1, listOf(call("s", "slow")))
        fixture.coordinator.onToolCalls(2, listOf(call("h", "hang_up")))
        fixture.coordinator.stop()

        runGate.complete(Unit)
        checkGate.complete(Unit)
        fixture.coordinator.onReplySpoken(2)

        assertTrue(fixture.resultBatches.isEmpty())
        assertEquals(0, endingRuns)
        assertEquals(0, fixture.releaseCount)
    }

    @Test
    fun stopBeforeScheduledEndingJobRunsPreventsAction() {
        val actionEvents = mutableListOf<String>()
        val dispatcher = ManualDispatcher()
        val fixture = CoordinatorFixture(
            listOf(
                syntheticTool("hang_up", endsConversation = true, run = {
                    actionEvents.add("action")
                    ""
                }),
            ),
            scope = CoroutineScope(dispatcher + Job()),
        )

        fixture.coordinator.onToolCalls(1, listOf(call("h", "hang_up")))
        dispatcher.runAll()
        fixture.coordinator.onReplySpoken(1)
        fixture.coordinator.stop()
        dispatcher.runAll()

        assertTrue(fixture.resultBatches.isEmpty())
        assertEquals(0, fixture.releaseCount)
        assertTrue(actionEvents.isEmpty())
    }

    @Test
    fun stopDuringReleaseWinsEvenWhenReleaseReturnsSuccessfully() {
        var releaseContinuation: Continuation<Boolean>? = null
        var actionRuns = 0
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("hang_up", endsConversation = true, run = {
                    actionRuns++
                    ""
                }),
            ),
            release = {
                // Ownership was lost while the release was suspended, yet it still resolves true.
                suspendCoroutine { continuation -> releaseContinuation = continuation }
            },
        )

        fixture.coordinator.onToolCalls(1, listOf(call("h", "hang_up")))
        fixture.coordinator.onReplySpoken(1)
        assertEquals(listOf("release"), fixture.events)
        assertEquals(1, fixture.releaseCount)

        fixture.coordinator.stop()
        releaseContinuation!!.resume(true)

        assertEquals(0, actionRuns)
        assertEquals(listOf("release"), fixture.events)
        assertTrue(fixture.failures.isEmpty())
    }

    @Test
    fun failedReleaseOwnershipPreventsActionWithoutReportingFailure() {
        var actionRuns = 0
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("hang_up", endsConversation = true, run = {
                    actionRuns++
                    ""
                }),
            ),
            release = { false },
        )

        fixture.coordinator.onToolCalls(1, listOf(call("h", "hang_up")))
        fixture.coordinator.onReplySpoken(1)

        assertEquals(0, actionRuns)
        assertEquals(listOf("release"), fixture.events)
        assertTrue(fixture.failures.isEmpty())
    }

    @Test
    fun acceptedEndingCancelsOtherPendingCalls() {
        val slowStarted = CompletableDeferred<Unit>()
        val slowGate = CompletableDeferred<Unit>()
        val slowCancelled = CompletableDeferred<Unit>()
        var endingRuns = 0
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("slow", run = {
                    slowStarted.complete(Unit)
                    try {
                        slowGate.await()
                        "slow result"
                    } catch (exception: kotlinx.coroutines.CancellationException) {
                        slowCancelled.complete(Unit)
                        throw exception
                    }
                }),
                syntheticTool("hang_up", endsConversation = true, run = {
                    endingRuns++
                    ""
                }),
            ),
        )

        fixture.coordinator.onToolCalls(1, listOf(call("s", "slow")))
        assertTrue(slowStarted.isCompleted)
        fixture.coordinator.onToolCalls(2, listOf(call("h", "hang_up")))
        assertTrue(slowCancelled.isCompleted)
        assertEquals(0, endingRuns)

        fixture.coordinator.onReplySpoken(2)
        assertEquals(1, endingRuns)
        assertTrue(fixture.resultBatches.isEmpty())
    }

    @Test
    fun stopAfterReleasedEndingCancelsDelayedAction() {
        val actionStarted = CompletableDeferred<Unit>()
        val actionGate = CompletableDeferred<Unit>()
        var actionFinished = false
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("play_song", endsConversation = true, run = {
                    actionStarted.complete(Unit)
                    actionGate.await()
                    actionFinished = true
                    ""
                }),
            ),
        )

        fixture.coordinator.onToolCalls(1, listOf(call("p", "play_song")))
        fixture.coordinator.onReplySpoken(1)
        assertEquals(listOf("release"), fixture.events)
        assertTrue(actionStarted.isCompleted)
        assertFalse(actionFinished)

        fixture.coordinator.stop()
        actionGate.complete(Unit)

        assertFalse(actionFinished)
    }

    @Test
    fun cancellingSessionScopeAfterReleasedEndingCancelsDelayedAction() {
        val parentJob = Job()
        val actionStarted = CompletableDeferred<Unit>()
        val actionGate = CompletableDeferred<Unit>()
        var actionFinished = false
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("play_song", endsConversation = true, run = {
                    actionStarted.complete(Unit)
                    actionGate.await()
                    actionFinished = true
                    ""
                }),
            ),
            scope = CoroutineScope(Dispatchers.Unconfined + parentJob),
        )

        fixture.coordinator.onToolCalls(1, listOf(call("p", "play_song")))
        fixture.coordinator.onReplySpoken(1)
        assertEquals(listOf("release"), fixture.events)
        assertTrue(actionStarted.isCompleted)
        assertFalse(actionFinished)

        parentJob.cancel()
        actionGate.complete(Unit)

        assertFalse(actionFinished)
    }

    @Test
    fun queuedToolCallsDoNotRunAfterTransportCloses() {
        val dispatcher = ManualDispatcher()
        val ownership = ColloquyToolOwnership()
        var runs = 0
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("slow", run = {
                    runs++
                    "result"
                }),
            ),
            scope = CoroutineScope(dispatcher + Job()),
            ownership = ownership,
        )

        fixture.coordinator.onToolCalls(1, listOf(call("s", "slow")))
        ownership.onTransportClosed(ColloquyCloseReason.Disconnected("dropped"))
        dispatcher.runAll()

        assertEquals(0, runs)
        assertTrue(fixture.resultBatches.isEmpty())
        fixture.coordinator.stop()
    }

    @Test
    fun intentionalReleaseKeepsEndingActionWhileOrdinaryWorkStaysRevoked() {
        val ownership = ColloquyToolOwnership()
        var endingRuns = 0
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("hang_up", endsConversation = true, run = {
                    endingRuns++
                    ""
                }),
            ),
            release = {
                ownership.beginRelease()
                ownership.onTransportClosed(ColloquyCloseReason.Stopped)
                true
            },
            ownership = ownership,
        )

        fixture.coordinator.onToolCalls(1, listOf(call("h", "hang_up")))
        fixture.coordinator.onReplySpoken(1)

        assertFalse(ownership.isActive)
        assertTrue(ownership.isReleased)
        assertEquals(1, endingRuns)
    }

    @Test
    fun remoteCloseBetweenBeginReleaseAndSessionStopPreventsAction() {
        val ownership = ColloquyToolOwnership()
        var endingRuns = 0
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("hang_up", endsConversation = true, run = {
                    endingRuns++
                    ""
                }),
            ),
            release = {
                ownership.beginRelease()
                ownership.onTransportClosed(
                    ColloquyCloseReason.Disconnected("peer closed during teardown"),
                )
                // A later local Stopped callback must not resurrect ownership the peer close won.
                ownership.onTransportClosed(ColloquyCloseReason.Stopped)
                true
            },
            ownership = ownership,
        )

        fixture.coordinator.onToolCalls(1, listOf(call("h", "hang_up")))
        fixture.coordinator.onReplySpoken(1)

        assertFalse(ownership.isReleased)
        assertEquals(0, endingRuns)
    }

    @Test
    fun revokingDuringIntentionalReleasePreventsEndingAction() {
        val ownership = ColloquyToolOwnership()
        var endingRuns = 0
        val fixture = CoordinatorFixture(
            definitions = listOf(
                syntheticTool("hang_up", endsConversation = true, run = {
                    endingRuns++
                    ""
                }),
            ),
            release = {
                ownership.beginRelease()
                ownership.onTransportClosed(ColloquyCloseReason.Stopped)
                ownership.revoke()
                true
            },
            ownership = ownership,
        )

        fixture.coordinator.onToolCalls(1, listOf(call("h", "hang_up")))
        fixture.coordinator.onReplySpoken(1)

        assertEquals(0, endingRuns)
    }

    @Test
    fun symphonyExecutorReceivesDeclaredCallArguments() {
        var receivedName: String? = null
        var receivedArguments: String? = null
        val definitions = buildColloquyToolDefinitions(
            phoneTools = emptyList(),
            homeTools = null,
            executeSymphony = { name, arguments ->
                receivedName = name
                receivedArguments = arguments.toString()
                """{"tickets":[]}"""
            },
            localTime = { "time" },
        )
        val fixture = CoordinatorFixture(definitions)

        fixture.coordinator.onToolCalls(
            1,
            listOf(call("s", "symphony_list_tickets", """{"state":"Needs Input"}""")),
        )
        assertEquals("symphony_list_tickets", receivedName)
        assertEquals("""{"state":"Needs Input"}""", receivedArguments)
        assertEquals(
            """{"tickets":[]}""",
            fixture.resultBatches.single().single().content,
        )
    }
}
