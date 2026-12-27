package com.stavros.graham

import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

// The home hook is one-way and only waits for its own acceptance of the command, so a short
// timeout bounds a dead hook without holding the tool call and its waiting tone for long.
private const val HOME_COMMAND_TIMEOUT_SECONDS = 10L

/** The outcome of reading the two home settings when a Colloquy session starts. */
internal sealed interface HomeToolsResult {
    data class Available(val homeTools: HomeTools) : HomeToolsResult

    // The reason never contains the catalogue JSON or the secret home command URL, so it is safe
    // to log.
    data class Disabled(val reason: String) : HomeToolsResult
}

internal fun loadHomeTools(catalogueText: String, homeCommandUrl: String): HomeToolsResult {
    val trimmedUrl = homeCommandUrl.trim()
    if (trimmedUrl.isEmpty()) {
        return HomeToolsResult.Disabled("home command URL is not set")
    }
    return when (val result = parseHomeCommandCatalogue(catalogueText)) {
        HomeCommandCatalogueParseResult.Blank ->
            HomeToolsResult.Disabled("home command catalogue is not set")
        is HomeCommandCatalogueParseResult.Invalid -> HomeToolsResult.Disabled(result.reason)
        is HomeCommandCatalogueParseResult.Parsed ->
            HomeToolsResult.Available(HomeTools(result.catalogue, trimmedUrl))
    }
}

internal fun homeToolDeclarations(catalogue: HomeCommandCatalogue): List<ColloquyTool> {
    val declarations = mutableListOf<ColloquyTool>()
    val lightPowerRooms = catalogue.lightPowerRooms
    val lightPowerStates = catalogue.lightPowerStates
    if (lightPowerRooms.isNotEmpty() && lightPowerStates.isNotEmpty()) {
        declarations.add(
            ColloquyTool(
                name = "set_lights",
                description = "Turn the lights in a room on or off, all lights at once, or the " +
                    "living room ceiling. Use living room for the small lamp and living room " +
                    "ceiling for the separate ceiling light.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "room",
                                stringEnumProperty(
                                    "The room, all for every room, or living room ceiling.",
                                    lightPowerRooms,
                                ),
                            )
                            .put(
                                "state",
                                stringEnumProperty("Whether to turn the lights on or off.", lightPowerStates),
                            ),
                    )
                    .put("required", JSONArray().put("room").put("state")),
            ),
        )
    }

    val brightnessRooms = catalogue.lightBrightnessRooms
    val brightnessMinimum = catalogue.lightBrightnessMinimum
    val brightnessMaximum = catalogue.lightBrightnessMaximum
    if (brightnessRooms.isNotEmpty() && brightnessMinimum != null && brightnessMaximum != null) {
        declarations.add(
            ColloquyTool(
                name = "set_light_brightness",
                description = "Set the brightness of the lights in a room or the living room " +
                    "ceiling as a percentage.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "room",
                                stringEnumProperty("The room or living room ceiling.", brightnessRooms),
                            )
                            .put(
                                "percent",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Brightness from 0 to 100.")
                                    .put("minimum", brightnessMinimum)
                                    .put("maximum", brightnessMaximum),
                            ),
                    )
                    .put("required", JSONArray().put("room").put("percent")),
            ),
        )
    }

    val colorRooms = catalogue.lightColorRooms
    if (colorRooms.isNotEmpty()) {
        declarations.add(
            ColloquyTool(
                name = "set_light_color",
                description = "Set the colour of the lights in a room or the living room ceiling.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "room",
                                stringEnumProperty("The room or living room ceiling.", colorRooms),
                            )
                            .put(
                                "color",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Six hex digits, for example FF0000."),
                            ),
                    )
                    .put("required", JSONArray().put("room").put("color")),
            ),
        )
    }

    val deviceActions = catalogue.deviceActions
    if (deviceActions.isNotEmpty()) {
        declarations.add(
            ColloquyTool(
                name = "set_device",
                description = "Run one available device action, such as turning the TV or " +
                    "christmas tree on or off, turning the printer on, or starting or docking " +
                    "the vacuum.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject().put(
                            "action",
                            stringEnumProperty("The device action to perform.", deviceActions),
                        ),
                    )
                    .put("required", JSONArray().put("action")),
            ),
        )
    }

    val automationRooms = catalogue.automationRooms
    val automationStates = catalogue.automationStates
    if (automationRooms.isNotEmpty() && automationStates.isNotEmpty()) {
        declarations.add(
            ColloquyTool(
                name = "set_automation",
                description = "Turn home automation on or off in a room. Room all covers every " +
                    "room except the middle bathroom, which the home catalogue excludes on purpose.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "room",
                                stringEnumProperty(
                                    "The room, or all for every room except the middle bathroom.",
                                    automationRooms,
                                ),
                            )
                            .put(
                                "state",
                                stringEnumProperty(
                                    "Whether to turn automation on or off.",
                                    automationStates,
                                ),
                            ),
                    )
                    .put("required", JSONArray().put("room").put("state")),
            ),
        )
    }

    if (catalogue.hasComputerWake) {
        declarations.add(noArgumentDeclaration("wake_computer", "Wake the computer."))
    }
    declarations.add(noArgumentDeclaration("open_building_door", "Open the building door."))
    return declarations
}

private fun stringEnumProperty(description: String, values: List<String>): JSONObject =
    JSONObject()
        .put("type", "string")
        .put("enum", JSONArray().apply { values.forEach { value -> put(value) } })
        .put("description", description)

private fun noArgumentDeclaration(name: String, description: String): ColloquyTool =
    ColloquyTool(
        name = name,
        description = description,
        parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
    )

/**
 * The home tools built from one parsed catalogue and the home command send URL.
 *
 * Declarations and command validation come from [HomeCommandCatalogue], so a form the catalogue
 * leaves out is neither offered nor accepted. A command is sent only after the catalogue unit has
 * built it; every refusal and send failure becomes a failed tool result so the conversation goes
 * on.
 */
internal class HomeTools(
    private val catalogue: HomeCommandCatalogue,
    private val homeCommandUrl: String,
) {
    val declarations: List<ColloquyTool> = homeToolDeclarations(catalogue)

    suspend fun execute(toolName: String, arguments: JSONObject): String {
        val command = when (val result = catalogue.buildCommand(toolName, arguments)) {
            is HomeCommandResult.Refused -> return "failed: ${result.reason}"
            is HomeCommandResult.Accepted -> result.command
        }
        return sendCommand(command)
    }

    private suspend fun sendCommand(command: String): String {
        val baseUrl = homeCommandUrl.toHttpUrlOrNull()
            ?: return "failed: invalid home command URL"
        // The query parameter is set rather than appended so the URL's own query is kept while an
        // existing command parameter is replaced, as the Go server does.
        val requestUrl = baseUrl.newBuilder().setQueryParameter("command", command).build()
        val httpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(HOME_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(HOME_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(HOME_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(HOME_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        try {
            val request = Request.Builder()
                .url(requestUrl)
                .post(emptyOneShotBody())
                .build()
            val statusCode = httpClient.newCall(request).awaitBody { response -> response.code }
            if (statusCode !in 200..299) return "failed: HTTP $statusCode"
            return "command sent: $command (this only means the command was sent, not that it is done)"
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: IOException) {
            // Transport exception messages can include the request path and query, which hold
            // the home command URL's secret key, so only a fixed message goes back to the model.
            return "failed: network error"
        } catch (exception: Exception) {
            return "failed: network error"
        } finally {
            httpClient.dispatcher.executorService.shutdown()
            // Evicting the pool closes the sockets still live, and closing a TLS socket writes a
            // close_notify, which StrictMode forbids on the main thread.
            Thread { httpClient.connectionPool.evictAll() }.start()
        }
    }
}

// A one-shot body stops OkHttp from replaying the POST after a 503 with Retry-After: 0, which
// would send the same home command twice.
private fun emptyOneShotBody(): RequestBody = object : RequestBody() {
    override fun contentType(): MediaType? = null

    override fun contentLength(): Long = 0L

    override fun writeTo(sink: BufferedSink) {}

    override fun isOneShot(): Boolean = true
}
