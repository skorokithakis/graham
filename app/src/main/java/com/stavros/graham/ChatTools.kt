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
import android.util.Base64
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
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

// A day is the longest timer the app offers, so a misheard number does not ask the clock app for a
// timer the user would cancel long before it rings.
private const val MAXIMUM_TIMER_SECONDS = 86_400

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

// A song lookup is the user's wait after the conversation has ended, so its two requests are
// bounded at ten seconds each rather than at the two minutes the chat client allows.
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
    // the request, token included, to a host the credentials were never issued for.
    .followRedirects(false)
    .build()

/**
 * One function the bot can call during a chat turn.
 *
 * @param endsConversation true for a tool that ends the voice conversation. [ChatClient] does not
 * run such a tool: the reply has to be spoken first and the conversation has to end before the
 * action can take the microphone, Bluetooth call mode and the audio focus from it. The caller runs
 * it once the reply has been heard, and the string it returns is never sent anywhere, because the
 * server turn it would answer has no listener left.
 */
class ChatTool(
    val name: String,
    val description: String,
    val parameters: JSONObject,
    val endsConversation: Boolean = false,
    val run: suspend (arguments: JSONObject) -> String,
)

object ChatTools {
    /**
     * The tools available for a chat conversation, built with what they need to touch: the
     * settings they change and the actions of the view model's state machine. Each tool is made by
     * its own function below, so adding one is a new function and a line in this list.
     */
    fun forConversation(
        context: Context,
        settings: Settings,
        endConversation: () -> Unit,
        onEndingFailure: (String) -> Unit,
    ): List<ChatTool> = listOf(
        hangUpTool(endConversation),
        setSpeechSpeedTool(settings),
        setTonesTool(settings),
        getLocationTool(context),
        setTimerTool(context),
        setAlarmTool(context),
        callNumberTool(context, endConversation, onEndingFailure),
        navigateToTool(context, endConversation, onEndingFailure),
        resumeMusicTool(context, endConversation, onEndingFailure),
        playSongTool(context, settings, endConversation, onEndingFailure),
    )

    private fun hangUpTool(endConversation: () -> Unit) = ChatTool(
        name = "hang_up",
        description = VOICE_CONTEXT + "End the conversation. Use it when the user says goodbye " +
            "or asks to stop. Your reply is heard before the conversation ends, so put your " +
            "goodbye in it.",
        parameters = noParameters(),
        endsConversation = true,
        run = {
            endConversation()
            // An ending tool never reports a result: the conversation is over by the time it
            // runs, so there is no follow-up request to carry one.
            ""
        },
    )

    private fun setSpeechSpeedTool(settings: Settings) = ChatTool(
        name = "set_speech_speed",
        description = VOICE_CONTEXT + "Change how fast this app speaks its replies. The new rate " +
            "applies from the next reply, not the one being spoken.",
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
                            "The speaking rate, from $MINIMUM_TTS_SPEED to $MAXIMUM_TTS_SPEED, " +
                                "where 1.0 is the normal rate.",
                        ),
                ),
            )
            .put("required", JSONArray().put("speed")),
        run = { arguments ->
            val requested = arguments.optDouble("speed", Double.NaN)
            if (requested.isNaN()) {
                "The new speech speed has to be a number."
            } else {
                // The stored value is rounded to the two decimals the reply reports, so the bot
                // tells the user the rate that the app actually speaks at.
                val stored = (requested.coerceIn(
                    MINIMUM_TTS_SPEED.toDouble(),
                    MAXIMUM_TTS_SPEED.toDouble(),
                ) * 100).roundToInt() / 100f
                settings.ttsSpeed = stored
                "The speech speed is now ${"%.2f".format(stored)}x."
            }
        },
    )

    private fun setTonesTool(settings: Settings) = ChatTool(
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

    private fun getLocationTool(context: Context) = ChatTool(
        name = "get_location",
        description = VOICE_CONTEXT + "Get the phone's current position. Use it when the user asks " +
            "where they are. Answer with the place if you can tell it, or with the coordinates " +
            "otherwise.",
        parameters = noParameters(),
        run = { locationResult(context) },
    )

    private fun noParameters(): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject())

    private fun setTimerTool(context: Context) = ChatTool(
        name = "set_timer",
        description = VOICE_CONTEXT + "Set a countdown timer on the phone. It rings in the clock " +
            "app once the time is up.",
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

    private fun setAlarmTool(context: Context) = ChatTool(
        name = "set_alarm",
        description = VOICE_CONTEXT + "Set an alarm on the phone. It rings in the clock app at " +
            "the given time.",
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
                        "label",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "What the alarm is for, shown when it rings."),
                    ),
            )
            .put("required", JSONArray().put("hour").put("minute")),
        run = { arguments ->
            val hour = arguments.optInt("hour", -1)
            val minute = arguments.optInt("minute", -1)
            if (hour !in 0..23 || minute !in 0..59) {
                "An alarm needs an hour from 0 to 23 and a minute from 0 to 59."
            } else {
                val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                val label = (arguments.opt("label") as? String)?.trim().orEmpty()
                if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                startApp(context, intent, "No clock app on the phone can set an alarm.")
                    ?: "Asked the clock app to set an alarm for %02d:%02d.".format(hour, minute)
            }
        },
    )

    private fun callNumberTool(
        context: Context,
        endConversation: () -> Unit,
        onEndingFailure: (String) -> Unit,
    ) = ChatTool(
        name = "call_number",
        description = VOICE_CONTEXT + "Call a phone number. Read the number aloud in your reply " +
            "before calling it, so the user can check it. The conversation ends and the call " +
            "starts once your reply has been spoken.",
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
        endsConversation = true,
        run = { arguments ->
            // optString would turn a JSON null into the string "null", which must not be dialled.
            val number = (arguments.opt("number") as? String)?.trim().orEmpty()
            // The conversation ends before the dialler opens, because the call takes the
            // microphone, the call mode and the audio focus from this app.
            endConversation()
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

    private fun navigateToTool(
        context: Context,
        endConversation: () -> Unit,
        onEndingFailure: (String) -> Unit,
    ) = ChatTool(
        name = "navigate_to",
        description = VOICE_CONTEXT + "Open Google Maps with driving directions to a place. Say " +
            "the destination aloud in your reply before opening it, so the user can check it: " +
            "Maps picks the place out of free text, and a vague name can match the wrong one. " +
            "The conversation ends and Maps opens once your reply has been spoken.",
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
        endsConversation = true,
        run = { arguments ->
            // optString would turn a JSON null into the string "null", which Maps would then
            // search for as a place name.
            val destination = (arguments.opt("destination") as? String)?.trim().orEmpty()
            // The conversation ends before Maps opens, because the app holds the microphone, the
            // call mode and the audio focus, and Maps covers the conversation screen anyway.
            endConversation()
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
        endConversation: () -> Unit,
        onEndingFailure: (String) -> Unit,
    ) = ChatTool(
        name = "resume_music",
        description = VOICE_CONTEXT + "Resume the music app where it left off. Use it when the user " +
            "asks to play music, their liked songs or to carry on with what was playing. It " +
            "continues what the music app played last and cannot pick a song. The conversation " +
            "ends and the music starts once your reply has been spoken.",
        parameters = noParameters(),
        endsConversation = true,
        run = {
            // The conversation ends before the key, because the key goes to the last media session
            // that played and Graham's own session is still registered until the screen releases
            // it, which would send the key back here.
            endConversation()
            // The session goes away a frame after the state becomes Idle, so the key waits for the
            // count rather than for a fixed delay, which would either slow every resume down or
            // race the release.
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
        endConversation: () -> Unit,
        onEndingFailure: (String) -> Unit,
    ) = ChatTool(
        name = "play_song",
        description = VOICE_CONTEXT + "Play one song in Spotify. Use it when the user asks for a " +
            "particular song. It cannot play artists, albums or playlists, so for an artist pick " +
            "one of their well-known songs or say that it cannot; use resume_music for the user's " +
            "liked songs or for \"play some music\". The conversation ends and the song starts " +
            "once your reply has been spoken.",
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
        endsConversation = true,
        run = { arguments ->
            // optString would turn a JSON null into the string "null", which Spotify would then
            // search for as a song title.
            val query = (arguments.opt("query") as? String)?.trim().orEmpty()
            // The conversation ends before the lookup, because the lookup is a wait the user
            // spends in silence, and Spotify takes the audio focus for the playback anyway.
            endConversation()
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
        .post("grant_type=client_credentials".toRequestBody(SPOTIFY_FORM_MEDIA_TYPE))
        .build()
    return spotifyHttpClient.newCall(request).awaitBody { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw spotifyFailure(response.code, body)
        parseSpotifyToken(body) ?: throw IOException("Spotify returned no access token.")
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

private suspend fun locationResult(context: Context): String {
    val canUseFine = context.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    val canUseCoarse = context.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (!canUseFine && !canUseCoarse) {
        return "The location permission is not granted, so I cannot tell where you are."
    }
    val locationManager = context.getSystemService(LocationManager::class.java)
        ?: return "This phone has no location service."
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
    } ?: return "I could not get a location fix within ${LOCATION_TIMEOUT_MILLISECONDS / 1000} seconds."
    return "Latitude ${location.latitude}, longitude ${location.longitude}, " +
        "accurate to about ${location.accuracy.roundToInt()} metres."
}

private suspend fun awaitCurrentLocation(
    context: Context,
    locationManager: LocationManager,
    provider: String,
): Location? = suspendCancellableCoroutine { continuation ->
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

private fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
