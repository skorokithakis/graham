package com.stavros.graham

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigInteger

private const val FORM_ROOM_LIGHT_POWER = "<room> light on|off"
private const val FORM_ROOM_LIGHT_BRIGHTNESS = "<room> light brightness 0..100"
private const val FORM_ROOM_LIGHT_COLOR = "<room> light color RRGGBB"
private const val FORM_LIVING_ROOM_CEILING_POWER = "living room ceiling on|off"
private const val FORM_LIVING_ROOM_CEILING_BRIGHTNESS = "living room ceiling brightness 0..100"
private const val FORM_LIVING_ROOM_CEILING_COLOR = "living room ceiling color RRGGBB"
private const val FORM_ALL_LIGHTS_POWER = "all lights on|off"
private const val FORM_CHRISTMAS_TREE_POWER = "christmas tree on|off"
private const val FORM_TV_POWER = "tv on|off"
private const val FORM_PRINTER_POWER = "printer on|off"
private const val FORM_VACUUM_ACTION = "vacuum start|dock"
private const val FORM_COMPUTER_WAKE = "computer wake"
private const val FORM_GLOBAL_AUTOMATION = "automation on|off"
private const val FORM_ROOM_AUTOMATION = "<room> automation on|off"

// Printer `off` is omitted because the home automation system needs two off commands within 15
// seconds, so a single spoken off would only arm the shutdown without turning the printer off.
// `goodnight` is omitted because Graham must not send it.
private val RECOGNISED_FORM_ACTIONS: Map<String, List<String>> = mapOf(
    FORM_ROOM_LIGHT_POWER to listOf("on", "off"),
    FORM_ROOM_LIGHT_BRIGHTNESS to listOf("brightness"),
    FORM_ROOM_LIGHT_COLOR to listOf("color"),
    FORM_LIVING_ROOM_CEILING_POWER to listOf("on", "off"),
    FORM_LIVING_ROOM_CEILING_BRIGHTNESS to listOf("brightness"),
    FORM_LIVING_ROOM_CEILING_COLOR to listOf("color"),
    FORM_ALL_LIGHTS_POWER to listOf("on", "off"),
    FORM_CHRISTMAS_TREE_POWER to listOf("on", "off"),
    FORM_TV_POWER to listOf("on", "off"),
    FORM_PRINTER_POWER to listOf("on"),
    FORM_VACUUM_ACTION to listOf("start", "dock"),
    FORM_COMPUTER_WAKE to listOf("wake"),
    FORM_GLOBAL_AUTOMATION to listOf("on", "off"),
    FORM_ROOM_AUTOMATION to listOf("on", "off"),
)

private val DEVICE_POWER_FORMS: List<String> = listOf(
    FORM_CHRISTMAS_TREE_POWER,
    FORM_TV_POWER,
    FORM_PRINTER_POWER,
    FORM_VACUUM_ACTION,
)

private val INT_MINIMUM_BIG_INTEGER: BigInteger = BigInteger.valueOf(Int.MIN_VALUE.toLong())
private val INT_MAXIMUM_BIG_INTEGER: BigInteger = BigInteger.valueOf(Int.MAX_VALUE.toLong())
private const val INT_MINIMUM_DOUBLE: Double = -2147483648.0
private const val INT_MAXIMUM_DOUBLE: Double = 2147483647.0

/** The outcome of parsing the catalogue text pasted into Settings. */
sealed interface HomeCommandCatalogueParseResult {
    // Blank text is distinct from an invalid catalogue because Settings shows no status line for
    // it, while an invalid one shows the reason.
    data object Blank : HomeCommandCatalogueParseResult

    data class Parsed(val catalogue: HomeCommandCatalogue) : HomeCommandCatalogueParseResult

    data class Invalid(val reason: String) : HomeCommandCatalogueParseResult
}

/** The outcome of turning a home tool call into a home automation command string. */
sealed interface HomeCommandResult {
    data class Accepted(val command: String) : HomeCommandResult

    data class Refused(val reason: String) : HomeCommandResult
}

/** One recognised command form after the catalogue has been validated and normalised. */
data class HomeCatalogueForm(
    val command: String,
    val targets: List<String>,
    val actions: List<String>,
    val rooms: List<String>,
    val states: List<String>,
    val brightnessMinimum: Int?,
    val brightnessMaximum: Int?,
)

/**
 * The validated home command catalogue, built from the home automation `/api/commands` JSON.
 *
 * The accessors give the home tool declarations the selectable values of each form, and
 * [buildCommand] validates one tool call against the forms before it is sent.
 */
class HomeCommandCatalogue internal constructor(
    private val forms: List<HomeCatalogueForm>,
) {
    val recognisedFormCount: Int
        get() = forms.size

    val lightPowerRooms: List<String>
        get() = uniqueValues(
            listOf(
                commandForm(FORM_ROOM_LIGHT_POWER)?.rooms.orEmpty(),
                if (commandForm(FORM_ALL_LIGHTS_POWER) != null) listOf("all") else emptyList(),
                if (commandForm(FORM_LIVING_ROOM_CEILING_POWER) != null) {
                    listOf("living room ceiling")
                } else {
                    emptyList()
                },
            ),
        )

    val lightPowerStates: List<String>
        get() = uniqueValues(
            listOf(
                commandForm(FORM_ROOM_LIGHT_POWER)?.actions.orEmpty(),
                commandForm(FORM_ALL_LIGHTS_POWER)?.actions.orEmpty(),
                commandForm(FORM_LIVING_ROOM_CEILING_POWER)?.actions.orEmpty(),
            ),
        )

    val lightBrightnessRooms: List<String>
        get() = uniqueValues(
            listOf(
                // The home automation system has no spaced "living room light" brightness
                // command, even if a catalogue lists the living room, so the living room ceiling
                // is the dimmable living room control.
                commandForm(FORM_ROOM_LIGHT_BRIGHTNESS)?.rooms.orEmpty().filter { room -> room != "living room" },
                if (commandForm(FORM_LIVING_ROOM_CEILING_BRIGHTNESS) != null) {
                    listOf("living room ceiling")
                } else {
                    emptyList()
                },
            ),
        )

    val lightBrightnessMinimum: Int?
        get() = brightnessForm()?.brightnessMinimum

    val lightBrightnessMaximum: Int?
        get() = brightnessForm()?.brightnessMaximum

    val lightColorRooms: List<String>
        get() = uniqueValues(
            listOf(
                // The home automation system has no spaced "living room light" colour command,
                // for the same reason as brightness.
                commandForm(FORM_ROOM_LIGHT_COLOR)?.rooms.orEmpty().filter { room -> room != "living room" },
                if (commandForm(FORM_LIVING_ROOM_CEILING_COLOR) != null) {
                    listOf("living room ceiling")
                } else {
                    emptyList()
                },
            ),
        )

    val deviceActions: List<String>
        get() = uniqueValues(
            DEVICE_POWER_FORMS.mapNotNull { formName ->
                val form = commandForm(formName) ?: return@mapNotNull null
                val prefix = form.command.substringBeforeLast(' ')
                form.actions.map { action -> "$prefix $action" }
            },
        )

    val automationRooms: List<String>
        get() = uniqueValues(
            listOf(
                commandForm(FORM_ROOM_AUTOMATION)?.rooms.orEmpty(),
                if (commandForm(FORM_GLOBAL_AUTOMATION) != null) listOf("all") else emptyList(),
            ),
        )

    val automationStates: List<String>
        get() = uniqueValues(
            listOf(
                commandForm(FORM_ROOM_AUTOMATION)?.actions.orEmpty(),
                commandForm(FORM_GLOBAL_AUTOMATION)?.actions.orEmpty(),
            ),
        )

    val hasComputerWake: Boolean
        get() = commandForm(FORM_COMPUTER_WAKE) != null

    fun buildCommand(toolName: String, arguments: JSONObject): HomeCommandResult = when (toolName) {
        "set_lights" -> buildSetLightsCommand(arguments)
        "set_light_brightness" -> buildSetLightBrightnessCommand(arguments)
        "set_light_color" -> buildSetLightColorCommand(arguments)
        "set_device" -> buildSetDeviceCommand(arguments)
        "set_automation" -> buildSetAutomationCommand(arguments)
        "wake_computer" -> buildWakeComputerCommand()
        "open_building_door" -> HomeCommandResult.Accepted("building door open")
        else -> HomeCommandResult.Refused("unknown tool \"$toolName\"")
    }

    private fun buildSetLightsCommand(arguments: JSONObject): HomeCommandResult {
        val room = stringArgument(arguments, "room")
            ?: return HomeCommandResult.Refused("invalid arguments: room must be a string")
        val state = stringArgument(arguments, "state")
            ?: return HomeCommandResult.Refused("invalid arguments: state must be a string")
        return when (room) {
            "all" -> {
                val error = validateFormAction(FORM_ALL_LIGHTS_POWER, state)
                if (error != null) return HomeCommandResult.Refused(error)
                HomeCommandResult.Accepted("all lights $state")
            }
            "living room ceiling" -> {
                val error = validateFormAction(FORM_LIVING_ROOM_CEILING_POWER, state)
                if (error != null) return HomeCommandResult.Refused(error)
                HomeCommandResult.Accepted("living room ceiling $state")
            }
            else -> {
                val error = validateRoomAction(FORM_ROOM_LIGHT_POWER, room, state)
                if (error != null) return HomeCommandResult.Refused(error)
                HomeCommandResult.Accepted("$room light $state")
            }
        }
    }

    private fun buildSetLightBrightnessCommand(arguments: JSONObject): HomeCommandResult {
        val room = stringArgument(arguments, "room")
            ?: return HomeCommandResult.Refused("invalid arguments: room must be a string")
        if (!arguments.has("percent") || arguments.isNull("percent")) {
            return HomeCommandResult.Refused("invalid arguments: percent is required")
        }
        val percent = integerArgument(arguments, "percent")
            ?: return HomeCommandResult.Refused("invalid arguments: percent must be an integer")
        if (room == "living room ceiling") {
            val error = validateBrightness(FORM_LIVING_ROOM_CEILING_BRIGHTNESS, "", percent)
            if (error != null) return HomeCommandResult.Refused(error)
            return HomeCommandResult.Accepted("living room ceiling brightness $percent")
        }
        val error = validateBrightness(FORM_ROOM_LIGHT_BRIGHTNESS, room, percent)
        if (error != null) return HomeCommandResult.Refused(error)
        return HomeCommandResult.Accepted("$room light brightness $percent")
    }

    private fun buildSetLightColorCommand(arguments: JSONObject): HomeCommandResult {
        val room = stringArgument(arguments, "room")
            ?: return HomeCommandResult.Refused("invalid arguments: room must be a string")
        val color = stringArgument(arguments, "color")
            ?: return HomeCommandResult.Refused("invalid arguments: color must be a string")
        if (!isHexColor(color)) {
            return HomeCommandResult.Refused("invalid color \"$color\" (must be six hex digits)")
        }
        // The home automation system matches command strings in lower case, so a model that sends
        // upper-case hex digits would otherwise produce a command the house ignores.
        val normalisedColor = color.lowercase()
        if (room == "living room ceiling") {
            val error = validateColor(FORM_LIVING_ROOM_CEILING_COLOR, "")
            if (error != null) return HomeCommandResult.Refused(error)
            return HomeCommandResult.Accepted("living room ceiling color $normalisedColor")
        }
        val error = validateColor(FORM_ROOM_LIGHT_COLOR, room)
        if (error != null) return HomeCommandResult.Refused(error)
        return HomeCommandResult.Accepted("$room light color $normalisedColor")
    }

    private fun buildSetDeviceCommand(arguments: JSONObject): HomeCommandResult {
        val action = stringArgument(arguments, "action")
            ?: return HomeCommandResult.Refused("invalid arguments: action must be a string")
        val choices = deviceActions
        if (action !in choices) {
            return HomeCommandResult.Refused(
                "invalid action \"$action\" (must be one of ${choices.joinToString(", ")})",
            )
        }
        return HomeCommandResult.Accepted(action)
    }

    private fun buildSetAutomationCommand(arguments: JSONObject): HomeCommandResult {
        val room = stringArgument(arguments, "room")
            ?: return HomeCommandResult.Refused("invalid arguments: room must be a string")
        val state = stringArgument(arguments, "state")
            ?: return HomeCommandResult.Refused("invalid arguments: state must be a string")
        if (room == "all") {
            val error = validateFormAction(FORM_GLOBAL_AUTOMATION, state)
            if (error != null) return HomeCommandResult.Refused(error)
            return HomeCommandResult.Accepted("automation $state")
        }
        val error = validateRoomAction(FORM_ROOM_AUTOMATION, room, state)
        if (error != null) return HomeCommandResult.Refused(error)
        return HomeCommandResult.Accepted("$room automation $state")
    }

    private fun buildWakeComputerCommand(): HomeCommandResult {
        val error = validateFormAction(FORM_COMPUTER_WAKE, "wake")
        if (error != null) return HomeCommandResult.Refused(error)
        return HomeCommandResult.Accepted("computer wake")
    }

    private fun validateFormAction(formName: String, action: String): String? {
        val form = commandForm(formName) ?: return "command is unavailable"
        if (action !in form.actions) return "invalid action \"$action\""
        return null
    }

    private fun validateRoomAction(formName: String, room: String, action: String): String? {
        val form = commandForm(formName) ?: return "command is unavailable"
        if (room !in form.rooms) return "invalid room \"$room\""
        if (action !in form.actions) return "invalid action \"$action\""
        return null
    }

    private fun validateBrightness(formName: String, room: String, percent: Int): String? {
        val form = commandForm(formName) ?: return "command is unavailable"
        if (formName.contains("<room>")) {
            if (room !in form.rooms || isForbiddenSpacedLivingRoom(formName, room)) {
                return "invalid room \"$room\""
            }
        } else if (room.isNotEmpty()) {
            return "invalid room \"$room\""
        }
        val minimum = form.brightnessMinimum ?: return "brightness range is unavailable"
        val maximum = form.brightnessMaximum ?: return "brightness range is unavailable"
        if (percent < minimum || percent > maximum) {
            return "invalid percent $percent (must be between $minimum and $maximum)"
        }
        return null
    }

    private fun validateColor(formName: String, room: String): String? {
        val form = commandForm(formName) ?: return "command is unavailable"
        if (formName.contains("<room>")) {
            if (room !in form.rooms || isForbiddenSpacedLivingRoom(formName, room)) {
                return "invalid room \"$room\""
            }
        } else if (room.isNotEmpty()) {
            return "invalid room \"$room\""
        }
        return null
    }

    private fun isForbiddenSpacedLivingRoom(formName: String, room: String): Boolean =
        room == "living room" &&
            (formName == FORM_ROOM_LIGHT_BRIGHTNESS || formName == FORM_ROOM_LIGHT_COLOR)

    private fun commandForm(formName: String): HomeCatalogueForm? =
        forms.firstOrNull { form -> form.command == formName }

    private fun brightnessForm(): HomeCatalogueForm? =
        commandForm(FORM_ROOM_LIGHT_BRIGHTNESS) ?: commandForm(FORM_LIVING_ROOM_CEILING_BRIGHTNESS)
}

/**
 * Parses the home automation `/api/commands` JSON pasted into Settings.
 *
 * Unknown forms are ignored, and a blank body is reported as [HomeCommandCatalogueParseResult.Blank].
 * A malformed or inconsistent catalogue yields [HomeCommandCatalogueParseResult.Invalid] with a
 * short reason that never includes the pasted text, because the text can be long or hold details
 * that should not appear on screen.
 */
fun parseHomeCommandCatalogue(text: String): HomeCommandCatalogueParseResult {
    if (text.isBlank()) return HomeCommandCatalogueParseResult.Blank
    val root = try {
        val tokener = JSONTokener(text)
        val value = tokener.nextValue()
        // JSONObject(text) alone accepts trailing text after the object, so the tokener must also
        // confirm that only whitespace follows the root value.
        if (value !is JSONObject || tokener.nextClean() != '\u0000') {
            return HomeCommandCatalogueParseResult.Invalid("invalid JSON")
        }
        value
    } catch (exception: JSONException) {
        return HomeCommandCatalogueParseResult.Invalid("invalid JSON")
    }
    return try {
        val rawCommands = parseRawCommands(root)
        val forms = mutableListOf<HomeCatalogueForm>()
        for (rawCommand in rawCommands) {
            val form = normaliseCatalogueCommand(rawCommand) ?: continue
            forms.add(form)
        }
        if (forms.isEmpty()) {
            HomeCommandCatalogueParseResult.Invalid("catalogue has no usable commands")
        } else {
            HomeCommandCatalogueParseResult.Parsed(HomeCommandCatalogue(forms))
        }
    } catch (exception: CatalogueFormatException) {
        HomeCommandCatalogueParseResult.Invalid(exception.message ?: "invalid JSON")
    }
}

private class CatalogueFormatException(message: String) : Exception(message)

private data class RawCatalogueCommand(
    val command: String,
    val target: String,
    val targets: List<String>?,
    val actions: List<String>?,
    val values: RawCatalogueValues?,
)

private data class RawCatalogueValues(
    val room: List<String>?,
    val state: List<String>?,
    val action: List<String>?,
    val brightness: RawCatalogueBrightness?,
    val color: String,
)

private data class RawCatalogueBrightness(
    val minimum: Int,
    val maximum: Int,
)

private data class NormalisedCatalogueValues(
    val rooms: List<String>,
    val states: List<String>,
    val brightness: RawCatalogueBrightness?,
)

private fun parseRawCommands(root: JSONObject): List<RawCatalogueCommand> {
    val value = root.opt("commands")
    return when {
        value == null || value === JSONObject.NULL -> emptyList()
        value is JSONArray ->
            (0 until value.length()).mapNotNull { index -> parseRawCommand(value.opt(index)) }
        else -> throw CatalogueFormatException("invalid JSON")
    }
}

private fun parseRawCommand(value: Any?): RawCatalogueCommand? {
    if (value == null || value === JSONObject.NULL) return null
    if (value !is JSONObject) throw CatalogueFormatException("invalid JSON")
    val command = rawString(value.opt("command"))
    // Unknown forms are skipped before their remaining fields are decoded, so an entry whose
    // targets or values have another shape cannot invalidate the recognised forms beside it.
    if (command !in RECOGNISED_FORM_ACTIONS) return null
    return RawCatalogueCommand(
        command = command,
        target = rawString(value.opt("target")),
        targets = rawStringList(value.opt("targets")),
        actions = rawStringList(value.opt("actions")),
        values = parseRawValues(value.opt("values")),
    )
}

private fun parseRawValues(value: Any?): RawCatalogueValues? {
    if (value == null || value === JSONObject.NULL) return null
    if (value !is JSONObject) throw CatalogueFormatException("invalid JSON")
    return RawCatalogueValues(
        room = rawStringList(value.opt("room")),
        state = rawStringList(value.opt("state")),
        action = rawStringList(value.opt("action")),
        brightness = parseRawBrightness(value.opt("brightness")),
        color = rawString(value.opt("color")),
    )
}

private fun parseRawBrightness(value: Any?): RawCatalogueBrightness? {
    if (value == null || value === JSONObject.NULL) return null
    if (value !is JSONObject) throw CatalogueFormatException("invalid JSON")
    return RawCatalogueBrightness(
        minimum = rawInteger(value.opt("minimum")),
        maximum = rawInteger(value.opt("maximum")),
    )
}

private fun rawString(value: Any?): String = when (value) {
    null, JSONObject.NULL -> ""
    is String -> value
    else -> throw CatalogueFormatException("invalid JSON")
}

private fun rawStringList(value: Any?): List<String>? {
    if (value == null || value === JSONObject.NULL) return null
    if (value !is JSONArray) throw CatalogueFormatException("invalid JSON")
    return (0 until value.length()).map { index -> rawString(value.opt(index)) }
}

private fun rawInteger(value: Any?): Int = when (value) {
    null, JSONObject.NULL -> 0
    is Int -> value
    is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        ?: throw CatalogueFormatException("invalid JSON")
    is BigInteger -> value
        .takeIf { it in INT_MINIMUM_BIG_INTEGER..INT_MAXIMUM_BIG_INTEGER }
        ?.toInt()
        ?: throw CatalogueFormatException("invalid JSON")
    else -> throw CatalogueFormatException("invalid JSON")
}

private fun normaliseCatalogueCommand(raw: RawCatalogueCommand): HomeCatalogueForm? {
    val allowedActions = RECOGNISED_FORM_ACTIONS[raw.command] ?: return null
    val rawTargets = raw.targets
    val rawActions = raw.actions
    val rawValues = raw.values
    if (raw.target.trim().isEmpty() || rawTargets == null || rawActions == null || rawValues == null) {
        throw CatalogueFormatException("form \"${raw.command}\" is incomplete")
    }
    val targets = cleanCatalogueStrings(rawTargets, "form \"${raw.command}\" targets")
    val cleanedRawActions = cleanCatalogueStrings(rawActions, "form \"${raw.command}\" actions")
    // The endpoint advertises printer actions as on and off even though only on is allowed here,
    // so the advertised pair is what a consistent printer entry must list.
    val expectedActions = if (raw.command == FORM_PRINTER_POWER) listOf("on", "off") else allowedActions
    if (!sameCatalogueStrings(cleanedRawActions, expectedActions)) {
        throw CatalogueFormatException("form \"${raw.command}\" has inconsistent actions")
    }
    val actions = expectedActions.filter { action -> action in allowedActions }
    val values = normaliseCatalogueValues(raw.command, rawValues, targets, actions)
    // The home automation system has no spaced "living room light" brightness or colour command,
    // so a catalogue that lists the living room in those forms must not make them usable; the
    // ceiling is the dimmable and colour living room control.
    val isSpacedLivingRoomForm = raw.command == FORM_ROOM_LIGHT_BRIGHTNESS || raw.command == FORM_ROOM_LIGHT_COLOR
    val filteredTargets = if (isSpacedLivingRoomForm) {
        targets.filter { target -> target != "living room" }
    } else {
        targets
    }
    val filteredRooms = if (isSpacedLivingRoomForm) {
        values.rooms.filter { room -> room != "living room" }
    } else {
        values.rooms
    }
    if (filteredTargets.isEmpty() || (raw.command.contains("<room>") && filteredRooms.isEmpty())) return null
    return HomeCatalogueForm(
        command = raw.command,
        targets = filteredTargets,
        actions = actions,
        rooms = filteredRooms,
        states = values.states,
        brightnessMinimum = values.brightness?.minimum,
        brightnessMaximum = values.brightness?.maximum,
    )
}

private fun normaliseCatalogueValues(
    formName: String,
    raw: RawCatalogueValues,
    targets: List<String>,
    actions: List<String>,
): NormalisedCatalogueValues {
    var rooms = emptyList<String>()
    if (formName.contains("<room>")) {
        val rawRoom = raw.room
            ?: throw CatalogueFormatException("form \"$formName\" values: room is required")
        rooms = cleanCatalogueStrings(rawRoom, "form \"$formName\" values: room")
        if (!sameCatalogueStrings(rooms, targets)) {
            throw CatalogueFormatException("form \"$formName\" values: rooms do not match targets")
        }
    } else if (raw.room != null) {
        throw CatalogueFormatException("form \"$formName\" values: unexpected room values")
    }

    val expectsState = formName.contains("on|off") && !isDevicePowerForm(formName)
    val expectsAction = formName == FORM_VACUUM_ACTION
    val expectsBrightness = formName.contains("brightness")
    val expectsColor = formName.contains("RRGGBB")

    var states = emptyList<String>()
    var brightness: RawCatalogueBrightness? = null
    when {
        expectsBrightness -> {
            val rawBrightness = raw.brightness
            if (rawBrightness == null || rawBrightness.minimum != 0 || rawBrightness.maximum != 100) {
                throw CatalogueFormatException(
                    "form \"$formName\" values: brightness range must be 0..100",
                )
            }
            brightness = rawBrightness
        }
        expectsColor -> {
            if (raw.color != "RRGGBB") {
                throw CatalogueFormatException("form \"$formName\" values: color must be RRGGBB")
            }
        }
        expectsAction -> normaliseCatalogueActions(raw.action, actions, formName)
        expectsState -> states = normaliseCatalogueActions(raw.state, actions, formName)
    }
    if (!expectsState && raw.state != null) {
        throw CatalogueFormatException("form \"$formName\" values: unexpected state values")
    }
    if (!expectsAction && raw.action != null) {
        throw CatalogueFormatException("form \"$formName\" values: unexpected action values")
    }
    if (!expectsBrightness && raw.brightness != null) {
        throw CatalogueFormatException("form \"$formName\" values: unexpected brightness values")
    }
    if (!expectsColor && raw.color.isNotEmpty()) {
        throw CatalogueFormatException("form \"$formName\" values: unexpected color values")
    }
    return NormalisedCatalogueValues(rooms, states, brightness)
}

private fun normaliseCatalogueActions(
    raw: List<String>?,
    actions: List<String>,
    formName: String,
): List<String> {
    if (raw == null) {
        throw CatalogueFormatException("form \"$formName\" values: action list is required")
    }
    val cleaned = cleanCatalogueStrings(raw, "form \"$formName\" values")
    if (!sameCatalogueStrings(cleaned, actions)) {
        throw CatalogueFormatException("form \"$formName\" values: actions do not match")
    }
    return cleaned
}

private fun cleanCatalogueStrings(values: List<String>, context: String): List<String> {
    if (values.any { value -> value.trim().isEmpty() }) {
        throw CatalogueFormatException("$context: contains an empty value")
    }
    return values
}

private fun sameCatalogueStrings(left: List<String>, right: List<String>): Boolean =
    left.size == right.size &&
        left.groupingBy { value -> value }.eachCount() == right.groupingBy { value -> value }.eachCount()

private fun isDevicePowerForm(formName: String): Boolean =
    formName == FORM_CHRISTMAS_TREE_POWER ||
        formName == FORM_TV_POWER ||
        formName == FORM_PRINTER_POWER

private fun uniqueValues(additions: List<List<String>>): List<String> {
    val values = mutableListOf<String>()
    for (addition in additions) {
        for (value in addition) {
            if (value !in values) values.add(value)
        }
    }
    return values
}

private fun stringArgument(arguments: JSONObject, name: String): String? {
    val value = arguments.opt(name)
    return when (value) {
        null, JSONObject.NULL -> ""
        is String -> value
        else -> null
    }
}

private fun integerArgument(arguments: JSONObject, name: String): Int? = when (val value = arguments.opt(name)) {
    is Int -> value
    is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
    is BigInteger -> value.takeIf { it in INT_MINIMUM_BIG_INTEGER..INT_MAXIMUM_BIG_INTEGER }?.toInt()
    is Double -> integralDouble(value)
    is Float -> integralDouble(value.toDouble())
    else -> null
}

// A model can send an integer JSON argument with a zero fraction, such as 50.0, so whole numbers
// with a zero fractional part are accepted while a real fraction or a string is still refused.
private fun integralDouble(value: Double): Int? {
    if (!value.isFinite() || value < INT_MINIMUM_DOUBLE || value > INT_MAXIMUM_DOUBLE) return null
    val longValue = value.toLong()
    if (longValue.toDouble() != value) return null
    return longValue.toInt()
}

private fun isHexColor(value: String): Boolean =
    value.length == 6 &&
        value.all { character ->
            character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'
        }
