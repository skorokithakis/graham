package com.stavros.graham

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.os.CancellationSignal
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.DisplayNameSources
import android.util.Base64
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

// The bot reads these descriptions to decide how to phrase its reply, and every one has to say
// that the reply is speech rather than text, so that the answers suit a phone the user is
// listening to.
private const val VOICE_CONTEXT =
    "This is a voice conversation on the user's phone, so your reply is spoken aloud. "

// The wait for a first fix is the caller's turn, which the user spends hearing the waiting tone, so
// it is kept short: a phone with no fix by then is better reported than waited on. GPS gets most of
// it, but not all: a phone with no view of the sky has to be able to fall back to the network
// provider with the time that is left.
private const val GPS_TIMEOUT_MILLISECONDS = 7_000L
private const val LOCATION_TIMEOUT_MILLISECONDS = 10_000L

// The model sends the list and its reply reads every place back, so a long list would both be
// spoken back in full and take long to rank; the schema advertises the same limit so a request the
// schema allows is never refused here.
private const val MAXIMUM_RANKED_PLACES = 50

// A day is the longest timer the app offers, so a misheard number does not ask the clock app for a
// timer the user would cancel long before it rings.
private const val MAXIMUM_TIMER_SECONDS = 86_400

// A day is the longest relative alarm the app offers, for the same reason as the timer limit.
private const val MAXIMUM_ALARM_MINUTES_FROM_NOW = 1_440

// A shorter name matches most of an address book, so the bot has to ask for a fuller one; a name
// the address book holds in full is exempt, because there is nothing fuller to ask for.
private const val MINIMUM_CONTACT_QUERY_LENGTH = 4

// A name list is spoken to the user by the bot's next reply, and a long one would take longer to
// read than the question it asks: past this many, the bot asks for a more specific name instead.
private const val MAXIMUM_LISTED_CONTACTS = 10

// Words are split on anything that is not a letter or a digit, because display names carry hyphens,
// apostrophes and commas ("Anna-Lena Smith", "Anna O'Neill"), and splitting on spaces alone would
// leave those words unsearchable after their first name.
private val WORD_SEPARATOR = Regex("[^\\p{L}\\p{Nd}]+")

// The marks of a decomposed character: NFD splits "é" into "e" and an accent, and the accent is what
// has to go for the two spellings of a name to compare equal.
private val COMBINING_MARKS = Regex("\\p{M}+")

// The wait for the conversation's media session to go away. The screen releases it a frame after
// the state becomes Idle, so the usual wait is well under a tenth of a second; the limit only
// matters if the screen never releases it, which leaves the user waiting for music that cannot
// start.
private const val MEDIA_KEY_TIMEOUT_MILLISECONDS = 2_000L

// The app is named rather than left to Android's chooser, because the user picked these apps and
// the phone is being listened to rather than looked at: a chooser would wait for a tap nobody is
// in a position to make. Naming the package needs no <queries> entry, since the visibility rules
// only hide what a package lookup would find, not what an explicit start can reach.
private const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"
private const val SPOTIFY_PACKAGE = "com.spotify.music"

// A song lookup runs after the conversation has ended, so its two requests are bounded at ten
// seconds each rather than at the longer timeout of a streaming request.
private const val SPOTIFY_TIMEOUT_SECONDS = 10L
private const val SPOTIFY_TOKEN_URL = "https://accounts.spotify.com/api/token"
private const val SPOTIFY_SEARCH_URL = "https://api.spotify.com/v1/search"

// Only a track's link starts playback; the app has no way to check a link before opening it, so it
// refuses anything else rather than opening a page the user did not ask for.
private const val SPOTIFY_TRACK_URI_PREFIX = "spotify:track:"

private val SPOTIFY_FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

private val spotifyHttpClient = OkHttpClient.Builder()
    .callTimeout(SPOTIFY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    // Spotify answers both of these requests directly, and following a redirect would only carry
    // the request, token included, to a host the credentials were never issued for. Connection
    // retries are off and the token request is one-shot, so a failed request is never repeated.
    .followRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

/**
 * A call the conversation's reply asked for that the user has not allowed before: the contact's
 * display name, the label of the number's type and the number itself. The number is here because
 * it has to be shown and dialled; the model only ever sent the name.
 */
data class PendingCall(val name: String, val label: String, val number: String)

internal object PhoneTools {
    /**
     * The phone tools available to a Colloquy session, built with what they need to touch: the
     * settings they change and the actions of the view model's state machine. Each tool is made by
     * its own function below, so adding one is a new function and a line in this list.
     */
    fun forConversation(
        context: Context,
        settings: Settings,
        onEndingFailure: (String) -> Unit,
        onPendingCall: (PendingCall) -> Unit,
        onSymphonyRequested: () -> Unit,
    ): List<ColloquyToolDefinition> = listOf(
        hangUpTool(),
        setSpeechSpeedTool(settings),
        setTonesTool(settings),
        getLocationTool(context),
        rankByDistanceTool(context),
        setTimerTool(context),
        setAlarmTool(context),
        callNumberTool(context, onEndingFailure),
        callContactTool(context, settings, onEndingFailure, onPendingCall),
        navigateToTool(context, onEndingFailure),
        resumeMusicTool(context, onEndingFailure),
        playSongTool(context, settings, onEndingFailure),
        startSymphonyTool(settings, onSymphonyRequested),
    )

    private fun hangUpTool() = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "hang_up",
            description = VOICE_CONTEXT + "End the conversation. Use it when the user says goodbye " +
                "or asks to stop. Your reply is heard before the conversation ends, so put your " +
                "goodbye in it.",
            parameters = noParameters(),
        ),
        endsConversation = true,
        run = {
            // The coordinator releases the session before running an ending action, so there is
            // nothing left to report back.
            ""
        },
    )

    private fun setSpeechSpeedTool(settings: Settings) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "set_speech_speed",
            description = VOICE_CONTEXT + "Change how fast this app speaks its replies. The new " +
                "rate applies from the next reply, not the one being spoken.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "speed",
                        JSONObject()
                            .put("type", "number")
                            .put(
                                "description",
                                "The speaking rate, from $MINIMUM_SPEECH_SPEED to " +
                                    "$MAXIMUM_SPEECH_SPEED, where 1.0 is the normal rate.",
                            ),
                    ),
                )
                .put("required", JSONArray().put("speed")),
        ),
        run = { arguments ->
            val requested = arguments.optDouble("speed", Double.NaN)
            if (requested.isNaN()) {
                "The new speech speed has to be a number."
            } else {
                // The stored value is rounded to the two decimals the reply reports, so the bot
                // tells the user the rate that the app actually speaks at.
                val stored = (requested.coerceIn(
                    MINIMUM_SPEECH_SPEED.toDouble(),
                    MAXIMUM_SPEECH_SPEED.toDouble(),
                ) * 100).roundToInt() / 100f
                settings.speechSpeed = stored
                "The speech speed is now ${"%.2f".format(stored)}x."
            }
        },
    )

    private fun setTonesTool(settings: Settings) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "set_tones",
            description = VOICE_CONTEXT + "Turn this app's tones on or off. The tones mark listening, " +
                "thinking and errors; the spoken replies are not affected.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "enabled",
                        JSONObject()
                            .put("type", "boolean")
                            .put("description", "Whether the tones should be on."),
                    ),
                )
                .put("required", JSONArray().put("enabled")),
        ),
        run = { arguments ->
            val enabled = arguments.opt("enabled") as? Boolean
            when (enabled) {
                null -> "Tell me whether to turn the tones on or off."
                true -> {
                    settings.tonesEnabled = true
                    "The tones are on."
                }
                false -> {
                    settings.tonesEnabled = false
                    "The tones are off."
                }
            }
        },
    )

    private fun getLocationTool(context: Context) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "get_location",
            description = VOICE_CONTEXT + "Get the phone's current position. Use it when the user " +
                "asks where they are. Answer with the place if you can tell it, or with the " +
                "coordinates otherwise.",
            parameters = noParameters(),
        ),
        run = { locationResult(context) },
    )

    private fun rankByDistanceTool(context: Context) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "rank_by_distance",
            description = VOICE_CONTEXT + "Rank a list of known places by straight-line " +
                "distance from the phone's current position, nearest first. Use it when the " +
                "user wants to know which of several known places is closest. Distances are " +
                "straight-line, not travel distances.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "places",
                        JSONObject()
                            .put("type", "array")
                            .put("minItems", 1)
                            .put("maxItems", MAXIMUM_RANKED_PLACES)
                            .put(
                                "description",
                                "The places to rank, from 1 to $MAXIMUM_RANKED_PLACES.",
                            )
                            .put(
                                "items",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put(
                                                "name",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put(
                                                        "description",
                                                        "The name of the place.",
                                                    ),
                                            )
                                            .put(
                                                "latitude",
                                                JSONObject()
                                                    .put("type", "number")
                                                    .put("minimum", -90)
                                                    .put("maximum", 90)
                                                    .put(
                                                        "description",
                                                        "The place's latitude in degrees.",
                                                    ),
                                            )
                                            .put(
                                                "longitude",
                                                JSONObject()
                                                    .put("type", "number")
                                                    .put("minimum", -180)
                                                    .put("maximum", 180)
                                                    .put(
                                                        "description",
                                                        "The place's longitude in degrees.",
                                                    ),
                                            ),
                                    )
                                    .put(
                                        "required",
                                        JSONArray()
                                            .put("name")
                                            .put("latitude")
                                            .put("longitude"),
                                    ),
                            ),
                    ),
                )
                .put("required", JSONArray().put("places")),
        ),
        run = { arguments ->
            when (val places = parsePlaces(arguments)) {
                is PlaceListResult.Invalid -> places.message
                is PlaceListResult.Places -> when (val outcome = acquireLocation(context)) {
                    is LocationOutcome.Failure -> outcome.message
                    is LocationOutcome.Fix -> rankPlaces(places.places, outcome.location)
                }
            }
        },
    )

    private fun noParameters(): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject())

    private fun setTimerTool(context: Context) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "set_timer",
            description = VOICE_CONTEXT + "Set a countdown timer on the phone. It rings in the " +
                "clock app once the time is up.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "seconds",
                            JSONObject()
                                .put("type", "integer")
                                .put("minimum", 1)
                                .put("maximum", MAXIMUM_TIMER_SECONDS)
                                .put("description", "How long the timer should run, in seconds."),
                        )
                        .put(
                            "label",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "What the timer is for, shown while it runs."),
                        ),
                )
                .put("required", JSONArray().put("seconds")),
        ),
        run = { arguments ->
            val seconds = arguments.optInt("seconds", 0)
            if (seconds !in 1..MAXIMUM_TIMER_SECONDS) {
                "A timer has to be between 1 second and 24 hours."
            } else {
                val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                val label = (arguments.opt("label") as? String)?.trim().orEmpty()
                if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                startApp(context, intent, "No clock app on the phone can set a timer.")
                    ?: "Asked the clock app to start a $seconds-second timer."
            }
        },
    )

    private fun setAlarmTool(context: Context) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "set_alarm",
            description = VOICE_CONTEXT + "Set an alarm on the phone. It rings in the clock app " +
                "at the given time. Use minutes_from_now for alarms relative to now, such as 'in " +
                "ten minutes' or 'in two hours'. Otherwise give the hour and minute in local " +
                "time. Give either hour and minute or minutes_from_now, not both.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "hour",
                            JSONObject()
                                .put("type", "integer")
                                .put("description", "The hour of the alarm, from 0 to 23."),
                        )
                        .put(
                            "minute",
                            JSONObject()
                                .put("type", "integer")
                                .put("description", "The minute of the alarm, from 0 to 59."),
                        )
                        .put(
                            "minutes_from_now",
                            JSONObject()
                                .put("type", "integer")
                                .put("minimum", 1)
                                .put("maximum", MAXIMUM_ALARM_MINUTES_FROM_NOW)
                                .put(
                                    "description",
                                    "How many minutes from now the alarm should ring, from 1 to " +
                                        "$MAXIMUM_ALARM_MINUTES_FROM_NOW. Use this for alarms " +
                                        "relative to now.",
                                ),
                        )
                        .put(
                            "label",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "What the alarm is for, shown when it rings."),
                        ),
                ),
        ),
        run = { arguments ->
            val hasClockTime = arguments.has("hour") || arguments.has("minute")
            val hasMinutesFromNow = arguments.has("minutes_from_now")
            if (hasClockTime == hasMinutesFromNow) {
                if (hasClockTime) {
                    "Give either hour and minute or minutes_from_now, not both."
                } else {
                    "An alarm needs either an hour and a minute or minutes_from_now."
                }
            } else {
                val requestedHour: Int
                val requestedMinute: Int
                val error: String?
                if (hasMinutesFromNow) {
                    val minutes = arguments.optInt("minutes_from_now", 0)
                    if (minutes !in 1..MAXIMUM_ALARM_MINUTES_FROM_NOW) {
                        requestedHour = 0
                        requestedMinute = 0
                        error = "minutes_from_now has to be between 1 and " +
                            "$MAXIMUM_ALARM_MINUTES_FROM_NOW."
                    } else {
                        // Rounding to the nearest minute matches the clock display the user reads,
                        // so "in ten minutes" set at 04:47:40 rings at 04:58; the clock app only
                        // accepts an hour and a minute anyway.
                        val alarmTime = Calendar.getInstance().apply {
                            add(Calendar.MINUTE, minutes)
                            add(Calendar.SECOND, 30)
                            set(Calendar.SECOND, 0)
                            set(Calendar.MILLISECOND, 0)
                        }
                        requestedHour = alarmTime.get(Calendar.HOUR_OF_DAY)
                        requestedMinute = alarmTime.get(Calendar.MINUTE)
                        error = null
                    }
                } else {
                    requestedHour = arguments.optInt("hour", -1)
                    requestedMinute = arguments.optInt("minute", -1)
                    error = if (requestedHour !in 0..23 || requestedMinute !in 0..59) {
                        "An alarm needs an hour from 0 to 23 and a minute from 0 to 59."
                    } else {
                        null
                    }
                }
                if (error != null) {
                    error
                } else {
                    val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, requestedHour)
                        .putExtra(AlarmClock.EXTRA_MINUTES, requestedMinute)
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    val label = (arguments.opt("label") as? String)?.trim().orEmpty()
                    if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    startApp(context, intent, "No clock app on the phone can set an alarm.")
                        ?: "Asked the clock app to set an alarm for %02d:%02d.".format(
                            requestedHour,
                            requestedMinute,
                        )
                }
            }
        },
    )

    private fun callNumberTool(
        context: Context,
        onEndingFailure: (String) -> Unit,
    ) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "call_number",
            description = VOICE_CONTEXT + "Call a phone number. Read the number aloud in your " +
                "reply before calling it, so the user can check it. The conversation ends and " +
                "the call starts once your reply has been spoken.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "number",
                        JSONObject()
                            .put("type", "string")
                            .put(
                                "description",
                                "The number to dial, in international format when possible.",
                            ),
                    ),
                )
                .put("required", JSONArray().put("number")),
        ),
        endsConversation = true,
        run = { arguments ->
            // optString would turn a JSON null into the string "null", which must not be dialled.
            val number = (arguments.opt("number") as? String)?.trim().orEmpty()
            // The coordinator has already released the conversation before this action runs, so
            // the call opens without the app holding the microphone, call mode or audio focus.
            val failure = when {
                number.isEmpty() -> "I did not have a phone number to call."
                !context.hasPermission(Manifest.permission.CALL_PHONE) ->
                    "The phone permission is not granted, so the call was not made."
                else -> startCall(context, number)
            }
            if (failure != null) onEndingFailure(failure)
            ""
        },
    )

    private fun callContactTool(
        context: Context,
        settings: Settings,
        onEndingFailure: (String) -> Unit,
        onPendingCall: (PendingCall) -> Unit,
    ) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "call_contact",
            description = VOICE_CONTEXT + "Call one of the user's contacts by name. Say the " +
                "contact's name aloud in your reply before calling them, so the user can check " +
                "it. Send the name only: the number stays on the phone and you never see it. " +
                "The conversation ends and the call starts once your reply has been spoken.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "name",
                        JSONObject()
                            .put("type", "string")
                            .put(
                                "description",
                                "The contact's name as the user said it, which can be their full " +
                                    "name or the beginning of it.",
                            ),
                    ),
                )
                .put("required", JSONArray().put("name")),
        ),
        endsConversation = true,
        // The address book decides whether there is a call to make at all, which the conversation
        // has to know before the reply is spoken: a name that resolves to nothing, to several
        // contacts or to several that share one name is a question back to the user, not the
        // end of the conversation.
        check = { arguments ->
            // optString would turn a JSON null into the string "null", which would then be looked
            // up as a contact.
            val name = (arguments.opt("name") as? String)?.trim().orEmpty()
            contactCheck(context, name) { contact, number ->
                callContactEnding(
                    context = context,
                    settings = settings,
                    contact = contact,
                    number = number,
                    onEndingFailure = onEndingFailure,
                    onPendingCall = onPendingCall,
                )
            }
        },
        run = {
            // The check resolves the contact and hands the ending its action, so the tool has no
            // work of its own left to do.
            ""
        },
    )

    private fun navigateToTool(
        context: Context,
        onEndingFailure: (String) -> Unit,
    ) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "navigate_to",
            description = VOICE_CONTEXT + "Open Google Maps with driving directions to a place. " +
                "Say the destination aloud in your reply before opening it, so the user can " +
                "check it: Maps picks the place out of free text, and a vague name can match " +
                "the wrong one. The conversation ends and Maps opens once your reply has been " +
                "spoken.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "destination",
                        JSONObject()
                            .put("type", "string")
                            .put(
                                "description",
                                "The place to drive to, as a name or as an address.",
                            ),
                    ),
                )
                .put("required", JSONArray().put("destination")),
        ),
        endsConversation = true,
        run = { arguments ->
            // optString would turn a JSON null into the string "null", which Maps would then
            // search for as a place name.
            val destination = (arguments.opt("destination") as? String)?.trim().orEmpty()
            // The coordinator has already released the conversation before this action runs, and
            // Maps covers the conversation screen anyway.
            val failure = if (destination.isEmpty()) {
                "I did not have a destination to navigate to."
            } else {
                // The car is the one mode the user asked for, so every destination is driven to;
                // the navigation URI's other modes would need a choice the reply cannot make.
                startApp(
                    context,
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("google.navigation:q=${Uri.encode(destination)}&mode=d"),
                    ).setPackage(GOOGLE_MAPS_PACKAGE),
                    "Google Maps is not installed on the phone.",
                )
            }
            if (failure != null) onEndingFailure(failure)
            ""
        },
    )

    private fun resumeMusicTool(
        context: Context,
        onEndingFailure: (String) -> Unit,
    ) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "resume_music",
            description = VOICE_CONTEXT + "Resume the music app where it left off. Use it when " +
                "the user asks to play music, their liked songs or to carry on with what was " +
                "playing. It continues what the music app played last and cannot pick a song. " +
                "The conversation ends and the music starts once your reply has been spoken.",
            parameters = noParameters(),
        ),
        endsConversation = true,
        run = {
            // The coordinator has already released the conversation before this action runs, so
            // the key goes to the last media session that played rather than back to Graham.
            // The session goes away a frame after the state becomes Idle, so the key waits for
            // the count rather than for a fixed delay, which would either slow every resume down
            // or race the release.
            val released = withTimeoutOrNull(MEDIA_KEY_TIMEOUT_MILLISECONDS) {
                ConversationMediaSession.liveCount.first { it == 0 }
            }
            val audioManager = context.getSystemService(AudioManager::class.java)
            val failure = when {
                released == null ->
                    "The conversation's media session was still registered, so the music was not resumed."
                audioManager == null ->
                    "This phone has no audio service, so the music was not resumed."
                else -> {
                    pressPlayKey(audioManager)
                    null
                }
            }
            if (failure != null) onEndingFailure(failure)
            ""
        },
    )

    private fun playSongTool(
        context: Context,
        settings: Settings,
        onEndingFailure: (String) -> Unit,
    ) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "play_song",
            description = VOICE_CONTEXT + "Play one song in Spotify. Use it when the user asks " +
                "for a particular song. It cannot play artists, albums or playlists, so for an " +
                "artist pick one of their well-known songs or say that it cannot; use " +
                "resume_music for the user's liked songs or for \"play some music\". The " +
                "conversation ends and the song starts once your reply has been spoken.",
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "query",
                        JSONObject()
                            .put("type", "string")
                            .put(
                                "description",
                                "The song to play, as a title and artist when the user gave both.",
                            ),
                    ),
                )
                .put("required", JSONArray().put("query")),
        ),
        endsConversation = true,
        run = { arguments ->
            // optString would turn a JSON null into the string "null", which Spotify would then
            // search for as a song title.
            val query = (arguments.opt("query") as? String)?.trim().orEmpty()
            // The coordinator has already released the conversation before this action runs, so
            // the lookup does not hold the audio focus and Spotify can take it for playback.
            val failure = when {
                query.isEmpty() -> "I did not have a song to play."
                settings.spotifyClientId.isBlank() || settings.spotifyClientSecret.isBlank() ->
                    "The Spotify client ID and client secret are not set in Settings, so the " +
                        "song was not played."
                else -> startSpotifySong(
                    context = context,
                    clientId = settings.spotifyClientId,
                    clientSecret = settings.spotifyClientSecret,
                    query = query,
                )
            }
            if (failure != null) onEndingFailure(failure)
            ""
        },
    )

    private fun startSymphonyTool(
        settings: Settings,
        onSymphonyRequested: () -> Unit,
    ) = ColloquyToolDefinition(
        declaration = ColloquyTool(
            name = "start_symphony",
            description = VOICE_CONTEXT + "Switch to Symphony mode, which reads the replies of " +
                "the tickets that need input. Use it when the user asks to switch to Symphony " +
                "mode. The conversation ends and Symphony mode starts once your reply has been " +
                "spoken.",
            parameters = noParameters(),
        ),
        endsConversation = true,
        // Symphony's own start reads the same two settings and reports the same thing when they
        // are missing, so the check is here rather than after the reply: a mode that cannot
        // start is a question back to the user, not the end of the conversation.
        check = {
            if (settings.symphonyBaseUrl.isBlank() || settings.symphonyApiToken.isBlank()) {
                ToolCheck(
                    rejection = "Symphony is not set up: the base URL and API token are not set in " +
                        "Settings, so Symphony mode was not started. Ask the user to set them there.",
                )
            } else {
                ToolCheck()
            }
        },
        run = {
            // The coordinator releases the conversation before this action runs, and the activity
            // routes to Symphony when the request is consumed.
            onSymphonyRequested()
            ""
        },
    )
}

// The whole search is the user's wait, and it runs after the conversation has ended with nothing
// to hear, so one token is fetched per call instead of caching one: a cache would have to outlive
// the conversation and its expiry, and this tool runs at most once in one.
private suspend fun startSpotifySong(
    context: Context,
    clientId: String,
    clientSecret: String,
    query: String,
): String? =
    try {
        val trackUri = withContext(Dispatchers.IO) {
            findSpotifyTrack(clientId, clientSecret, query)
        }
        // A Stop or disconnect may have cancelled the ending action while the lookup ran; do not
        // open Spotify after the conversation has stopped owning it.
        currentCoroutineContext().ensureActive()
        // Only a track's link starts playback: an artist, album or playlist link with :play opens
        // that page instead, which is why the search asks for a track.
        startApp(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("$trackUri:play")).setPackage(SPOTIFY_PACKAGE),
            "Spotify is not installed on the phone.",
        )
    } catch (exception: IOException) {
        exception.message ?: "The Spotify request failed."
    }

private suspend fun findSpotifyTrack(
    clientId: String,
    clientSecret: String,
    query: String,
): String {
    val token = requestSpotifyToken(clientId, clientSecret)
    // The query goes through the URL builder rather than through string concatenation, so a song
    // title with a space, an ampersand or a quote is encoded rather than breaking the request.
    val url = SPOTIFY_SEARCH_URL.toHttpUrl().newBuilder()
        .addQueryParameter("q", query)
        .addQueryParameter("type", "track")
        .addQueryParameter("limit", "1")
        .apply {
            // A client-credentials token stands for the app rather than for a user, so Spotify has
            // no country of its own to pick a version of the track from and could hand back one the
            // user cannot play. The phone's market is the user's country; it is left out when the
            // locale names none, since an invalid market is a rejected request.
            val market = Locale.getDefault().country
            if (market.length == 2) addQueryParameter("market", market)
        }
        .build()
    val request = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .build()
    return spotifyHttpClient.newCall(request).awaitBody { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw spotifyFailure(response.code, body)
        // A query can match nothing at all, which is a song Spotify cannot play rather than a
        // failed request. A link of another kind is no better: only a track's link starts playback.
        parseSpotifyTrackUri(body)
            ?.takeIf { it.startsWith(SPOTIFY_TRACK_URI_PREFIX) }
            ?: throw IOException("Spotify has no song for \"$query\".")
    }
}

private suspend fun requestSpotifyToken(clientId: String, clientSecret: String): String {
    // The client credentials grant is the one Spotify offers without a user: it lets the app
    // search on its own account, which is all a lookup by name needs.
    val credentials = Base64.encodeToString(
        "$clientId:$clientSecret".toByteArray(),
        Base64.NO_WRAP,
    )
    val request = Request.Builder()
        .url(SPOTIFY_TOKEN_URL)
        .header("Authorization", "Basic $credentials")
        .post(oneShotBody("grant_type=client_credentials", SPOTIFY_FORM_MEDIA_TYPE))
        .build()
    return spotifyHttpClient.newCall(request).awaitBody { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw spotifyFailure(response.code, body)
        parseSpotifyToken(body) ?: throw IOException("Spotify returned no access token.")
    }
}

// One-shot stops OkHttp from replaying the token request after a 503 with Retry-After: 0.
private fun oneShotBody(text: String, mediaType: MediaType): RequestBody {
    val bytes = text.toByteArray(Charsets.UTF_8)
    return object : RequestBody() {
        override fun contentType(): MediaType = mediaType

        override fun contentLength(): Long = bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }

        override fun isOneShot(): Boolean = true
    }
}

private fun parseSpotifyToken(body: String): String? =
    try {
        // optString would turn a JSON null into the string "null", which would then be sent as the
        // bearer token.
        (JSONObject(body).opt("access_token") as? String)?.ifBlank { null }
    } catch (_: JSONException) {
        null
    }

private fun parseSpotifyTrackUri(body: String): String? =
    try {
        JSONObject(body)
            .optJSONObject("tracks")
            ?.optJSONArray("items")
            ?.optJSONObject(0)
            ?.opt("uri") as? String
    } catch (_: JSONException) {
        null
    }

// The Web API reports {"error": {"status": …, "message": …}} and the token endpoint reports
// {"error": "invalid_client", "error_description": …}; either message tells the user what to fix,
// where the status code alone does not.
private fun spotifyFailure(status: Int, body: String): IOException =
    IOException(spotifyErrorMessage(body) ?: "Spotify returned $status")

private fun spotifyErrorMessage(body: String): String? =
    try {
        val json = JSONObject(body)
        when (val error = json.opt("error")) {
            // A JSON null in either place would read as the word "null" through optString, which
            // would be reported to the user in place of the reason Spotify gave.
            is JSONObject -> (error.opt("message") as? String)?.ifBlank { null }
            else -> (json.opt("error_description") as? String)?.ifBlank { null }
                ?: (error as? String)?.ifBlank { null }
        }
    } catch (_: JSONException) {
        null
    }

// A media key has to arrive as a down and an up event, the way a headset's Play button does,
// because that is what a media session is given; a lone down event would leave the press open.
private fun pressPlayKey(audioManager: AudioManager) {
    audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
    audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
}

private fun startCall(context: Context, number: String): String? =
    try {
        context.startActivity(
            Intent(Intent.ACTION_CALL, Uri.parse("tel:$number"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        null
    } catch (_: ActivityNotFoundException) {
        "No app on the phone can make the call."
    } catch (_: SecurityException) {
        // The permission can be taken away between the check and the call.
        "The phone permission is not granted, so the call was not made."
    }

// The call of a whitelisted contact and the call confirmed in the dialog are the same call, so they
// share one permission check and one ACTION_CALL, the two steps call_number takes. The view model
// needs it too, because the dialog's Call and Always allow outlive the turn the tool ran in.
fun callContactNumber(context: Context, number: String): String? =
    if (context.hasPermission(Manifest.permission.CALL_PHONE)) {
        startCall(context, number)
    } else {
        "The phone permission is not granted, so the call was not made."
    }

// The answer of the contact lookup: the ending that calls the one contact it resolved, or a refusal
// that goes back to the bot. The lookup runs here, in the tool loop, because the ending runs on the
// main thread after the reply and must not touch the address book from there.
private fun contactCheck(
    context: Context,
    name: String,
    ending: (contact: Contact, number: ContactNumber) -> (suspend () -> String),
): ToolCheck {
    if (!context.hasPermission(Manifest.permission.READ_CONTACTS)) {
        return ToolCheck(rejection = "The contacts permission is not granted, so no call was made.")
    }
    // A name of nothing but accent marks or spaces has no characters left to match on, and would
    // otherwise begin every name in the address book.
    val comparableQuery = comparableName(name)
    if (comparableQuery.isEmpty()) {
        return ToolCheck(
            rejection = "No name was given to look up as a contact; ask the user for the " +
                "contact's name.",
        )
    }
    val matches = matchingContacts(contactsWithNumbers(context), name)
    if (comparableQuery.length < MINIMUM_CONTACT_QUERY_LENGTH &&
        matches.none { comparableName(it.displayName) == comparableQuery }
    ) {
        return ToolCheck(
            rejection = "\"$name\" is too short to look up as a contact; ask the user for the " +
                "contact's full name.",
        )
    }
    return when {
        matches.isEmpty() ->
            ToolCheck(rejection = "No contact with a phone number matches \"$name\".")
        matches.size == 1 -> {
            val contact = matches.single()
            ToolCheck(action = ending(contact, preferredNumber(contact.numbers)))
        }
        // The bot sends a name and nothing else, so several contacts with that name cannot be told
        // apart: dialling one of them could reach the wrong person. A name that differs only in
        // case or in accents is no help either, since it is said the same way.
        matches.all { comparableName(it.displayName) == comparableName(matches[0].displayName) } -> {
            val sharedName = matches[0].displayName
            ToolCheck(
                rejection = "${matches.size} contacts share the name \"$sharedName\" and cannot " +
                    "be told apart; they have to be renamed in Contacts before one of them can " +
                    "be called.",
            )
        }
        else -> ToolCheck(rejection = severalContactsResult(matches))
    }
}

// What the ending does with the contact the check resolved: dial the number at once if the user has
// allowed the contact, or leave the call for the confirmation dialog. The action only acts on what
// the check resolved, so nothing is looked up after the reply.
private fun callContactEnding(
    context: Context,
    settings: Settings,
    contact: Contact,
    number: ContactNumber,
    onEndingFailure: (String) -> Unit,
    onPendingCall: (PendingCall) -> Unit,
): suspend () -> String {
    val label = numberLabel(context, number)
    return {
        // The coordinator has already released the conversation before this action runs, so the
        // call opens without the app holding the microphone, call mode or audio focus.
        if (contact.displayName in settings.callContactWhitelistNames) {
            val failure = callContactNumber(context, number.number)
            if (failure != null) onEndingFailure(failure)
        } else {
            // The user has not allowed this contact before, so the call waits for a tap on the
            // confirmation dialog. The conversation is already over, which is why the pending call
            // belongs to the view model rather than to the turn.
            onPendingCall(
                PendingCall(
                    name = contact.displayName,
                    label = label,
                    number = number.number,
                ),
            )
        }
        ""
    }
}

// A long list is cut off and its remainder given as a count, because the bot's next reply is spoken:
// ten names are already more than the user can hold on to, and a fuller name is what the turn is
// waiting for.
private fun severalContactsResult(matches: List<Contact>): String {
    val listed = matches.take(MAXIMUM_LISTED_CONTACTS).joinToString(", ") { it.displayName }
    val remaining = matches.size - MAXIMUM_LISTED_CONTACTS
    return if (remaining > 0) {
        "More than one contact matches: $listed, and $remaining more, ask for a more specific name."
    } else {
        "More than one contact matches: $listed. Ask the user which one they mean."
    }
}

// A contact matches when its display name, or any word of it, begins with the query, so "Anna"
// finds "Anna Smith" and "Annabel Jones" but not "Joanna". A name typed in full wins over the
// contacts that merely begin with it, because that is the one the user meant.
private fun matchingContacts(contacts: List<Contact>, query: String): List<Contact> {
    val comparableQuery = comparableName(query)
    val matching = contacts.filter { contact ->
        val name = comparableName(contact.displayName)
        name.startsWith(comparableQuery) ||
            name.split(WORD_SEPARATOR).any { it.startsWith(comparableQuery) }
    }
    return matching.filter { comparableName(it.displayName) == comparableQuery }.ifEmpty { matching }
}

// The bot sends a name as it was heard and Soniox writes what it hears, while Contacts holds it as
// it was written, so the same name can arrive as "Jose" for "José". Dropping accents and case from
// both sides leaves two spellings of a name indistinguishable here, which is why contacts whose
// names differ only in accents are refused as sharing one name rather than offered as a choice.
private fun comparableName(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")
        .lowercase()
        // Java lowercases a word-final Σ to ς, and a query that is only the start of a name ends its
        // word early: without this, "ΜΑΡΙΣ" would no longer begin "Μαρίσσα".
        .replace('ς', 'σ')

// Only the phone table is read, because a contact without a number cannot be called and its rows are
// the numbers themselves. The rows are grouped by contact ID rather than by display name, because
// two contacts can share a name and the bot sends nothing that could tell them apart. A name that
// Contacts takes from a phone number or an email address is skipped: it is not a name, and reading it
// back as one would put a number or an address in a tool result.
private fun contactsWithNumbers(context: Context): List<Contact> {
    val projection = arrayOf(
        ContactsContract.Data.CONTACT_ID,
        Phone.DISPLAY_NAME,
        ContactsContract.Contacts.DISPLAY_NAME_SOURCE,
        Phone.NUMBER,
        Phone.TYPE,
        Phone.LABEL,
        ContactsContract.Data.IS_SUPER_PRIMARY,
    )
    val contactsById = LinkedHashMap<Long, ContactRows>()
    context.contentResolver.query(Phone.CONTENT_URI, projection, null, null, null)?.use { cursor ->
        val idIndex = cursor.getColumnIndexOrThrow(ContactsContract.Data.CONTACT_ID)
        val nameIndex = cursor.getColumnIndexOrThrow(Phone.DISPLAY_NAME)
        val sourceIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_SOURCE)
        val numberIndex = cursor.getColumnIndexOrThrow(Phone.NUMBER)
        val typeIndex = cursor.getColumnIndexOrThrow(Phone.TYPE)
        val labelIndex = cursor.getColumnIndexOrThrow(Phone.LABEL)
        val superPrimaryIndex = cursor.getColumnIndexOrThrow(ContactsContract.Data.IS_SUPER_PRIMARY)
        while (cursor.moveToNext()) {
            val source = cursor.getInt(sourceIndex)
            if (source == DisplayNameSources.PHONE || source == DisplayNameSources.EMAIL) continue
            val contactId = cursor.getLong(idIndex)
            val displayName = cursor.getString(nameIndex)?.trim().orEmpty()
            val number = cursor.getString(numberIndex)?.trim().orEmpty()
            if (displayName.isEmpty() || number.isEmpty()) continue
            contactsById.getOrPut(contactId) { ContactRows(displayName) }.numbers.add(
                ContactNumber(
                    number = number,
                    type = cursor.getInt(typeIndex),
                    customLabel = cursor.getString(labelIndex),
                    isSuperPrimary = cursor.getInt(superPrimaryIndex) != 0,
                ),
            )
        }
    }
    return contactsById.map { (id, rows) -> Contact(id, rows.displayName, rows.numbers) }
}

// The default number is the one the user chose for the contact, and a mobile is the one that reaches
// them away from a desk; anything else is only worth trying when there is nothing better.
private fun preferredNumber(numbers: List<ContactNumber>): ContactNumber =
    numbers.firstOrNull { it.isSuperPrimary }
        ?: numbers.firstOrNull { it.type == Phone.TYPE_MOBILE }
        ?: numbers.first()

private fun numberLabel(context: Context, number: ContactNumber): String =
    Phone.getTypeLabel(context.resources, number.type, number.customLabel).toString()

// One number of a contact, with what the confirmation dialog needs to label it.
private class ContactNumber(
    val number: String,
    val type: Int,
    val customLabel: String?,
    val isSuperPrimary: Boolean,
)

// A contact the bot can call: its ID, display name and every number it has. Only the name ever goes
// back to the bot.
private class Contact(val id: Long, val displayName: String, val numbers: List<ContactNumber>)

// One contact's rows while the phone table is read, so that a contact with several numbers is one
// match rather than several.
private class ContactRows(val displayName: String) {
    val numbers = mutableListOf<ContactNumber>()
}

// Another app's screen opens in front of the conversation. A background start that Android
// refuses is silent, so the result says the app was asked rather than that the action is certainly
// done, and only an app the phone does not have can be reported as a failure.
private fun startApp(context: Context, intent: Intent, unavailable: String): String? =
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (_: ActivityNotFoundException) {
        unavailable
    }

private suspend fun locationResult(context: Context): String =
    when (val outcome = acquireLocation(context)) {
        is LocationOutcome.Failure -> outcome.message
        is LocationOutcome.Fix ->
            "Latitude ${outcome.location.latitude}, longitude ${outcome.location.longitude}, " +
                "accurate to about ${outcome.location.accuracy.roundToInt()} metres."
    }

private sealed interface LocationOutcome {
    data class Fix(val location: Location) : LocationOutcome

    data class Failure(val message: String) : LocationOutcome
}

private suspend fun acquireLocation(context: Context): LocationOutcome {
    val canUseFine = context.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    val canUseCoarse = context.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (!canUseFine && !canUseCoarse) {
        return LocationOutcome.Failure(
            "The location permission is not granted, so I cannot tell where you are.",
        )
    }
    val locationManager = context.getSystemService(LocationManager::class.java)
        ?: return LocationOutcome.Failure("This phone has no location service.")
    // GPS is the precise provider and is preferred, but only the fine permission allows it; the
    // network provider is the fallback that a coarse-only permission can still use.
    val location = withTimeoutOrNull(LOCATION_TIMEOUT_MILLISECONDS) {
        val gpsFix = if (canUseFine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            withTimeoutOrNull(GPS_TIMEOUT_MILLISECONDS) {
                awaitCurrentLocation(context, locationManager, LocationManager.GPS_PROVIDER)
            }
        } else {
            null
        }
        gpsFix ?: if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            awaitCurrentLocation(context, locationManager, LocationManager.NETWORK_PROVIDER)
        } else {
            null
        }
    } ?: return LocationOutcome.Failure(
        "I could not get a location fix within ${LOCATION_TIMEOUT_MILLISECONDS / 1000} seconds.",
    )
    return LocationOutcome.Fix(location)
}

internal data class Place(val name: String, val latitude: Double, val longitude: Double)

internal sealed interface PlaceListResult {
    data class Places(val places: List<Place>) : PlaceListResult

    data class Invalid(val message: String) : PlaceListResult
}

internal fun parsePlaces(arguments: JSONObject): PlaceListResult {
    val places = arguments.optJSONArray("places")
    if (places == null || places.length() == 0) {
        return PlaceListResult.Invalid("I did not have any places to rank.")
    }
    if (places.length() > MAXIMUM_RANKED_PLACES) {
        return PlaceListResult.Invalid(
            "I can rank at most $MAXIMUM_RANKED_PLACES places at once.",
        )
    }
    val parsed = mutableListOf<Place>()
    for (index in 0 until places.length()) {
        val item = places.optJSONObject(index)
            ?: return PlaceListResult.Invalid(
                "Every place has to be given as a name, a latitude and a longitude.",
            )
        // optString would turn a JSON null into "null", which would then be spoken as a name.
        val name = (item.opt("name") as? String)?.trim().orEmpty()
        if (name.isEmpty()) {
            return PlaceListResult.Invalid("Every place needs a name.")
        }
        if (name.contains('\n') || name.contains('\r')) {
            return PlaceListResult.Invalid("A place name cannot contain a line break.")
        }
        val latitude = (item.opt("latitude") as? Number)?.toDouble()
        val longitude = (item.opt("longitude") as? Number)?.toDouble()
        if (latitude == null || longitude == null) {
            return PlaceListResult.Invalid(
                "The place \"$name\" needs a numeric latitude and longitude.",
            )
        }
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) {
            return PlaceListResult.Invalid(
                "The place \"$name\" is out of range; latitude has to be between -90 and 90 " +
                    "and longitude between -180 and 180.",
            )
        }
        parsed.add(Place(name, latitude, longitude))
    }
    return PlaceListResult.Places(parsed)
}

private fun rankPlaces(places: List<Place>, location: Location): String {
    val distance = FloatArray(1)
    val ranked = places.map { place ->
        Location.distanceBetween(
            location.latitude,
            location.longitude,
            place.latitude,
            place.longitude,
            distance,
        )
        RankedPlace(place.name, place.latitude, place.longitude, distance[0])
    }
    return formatRankedPlaces(ranked, location.accuracy)
}

internal data class RankedPlace(
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val distanceMetres: Float,
)

internal fun formatRankedPlaces(places: List<RankedPlace>, accuracyMetres: Float): String {
    val lines = places.sortedBy { place -> place.distanceMetres }.mapIndexed { index, place ->
        val kilometres = String.format(Locale.ROOT, "%.2f", place.distanceMetres / 1_000)
        "${index + 1}. ${place.name}: $kilometres km (${place.latitude}, ${place.longitude})"
    }
    val accuracyLine = "Location accuracy: ${accuracyMetres.roundToInt()} metres."
    return (lines + accuracyLine).joinToString("\n")
}

private suspend fun awaitCurrentLocation(
    context: Context,
    locationManager: LocationManager,
    provider: String,
): Location? {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
    ) {
        return null
    }
    return suspendCancellableCoroutine { continuation ->
        val cancellationSignal = CancellationSignal()
        continuation.invokeOnCancellation { cancellationSignal.cancel() }
        LocationManagerCompat.getCurrentLocation(
            locationManager,
            provider,
            cancellationSignal,
            ContextCompat.getMainExecutor(context),
        ) { location ->
            // The timeout cancels the await, and the framework can still deliver a fix after that.
            if (continuation.isActive) continuation.resume(location)
        }
    }
}

private fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
