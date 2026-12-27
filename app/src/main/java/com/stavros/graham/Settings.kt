package com.stavros.graham

import android.content.Context

private const val PREFS_NAME = "graham_settings"
// Kept under the old key so a saved speaking rate survives the removal of the old speech mode.
private const val KEY_SPEECH_SPEED = "ttsSpeed"
private const val KEY_TONES_ENABLED = "tonesEnabled"
private const val KEY_SONIOX_API_KEY = "sonioxApiKey"
private const val KEY_SONIOX_REGION = "sonioxRegion"
private const val KEY_HOME_COMMAND_CATALOGUE = "homeCommandCatalogue"
private const val KEY_HOME_COMMAND_URL = "homeCommandUrl"
private const val KEY_COLLOQUY_SERVER_ADDRESS = "colloquyServerAddress"
private const val KEY_COLLOQUY_TOKEN = "colloquyToken"
private const val KEY_SYMPHONY_BASE_URL = "symphonyBaseUrl"
private const val KEY_SYMPHONY_API_TOKEN = "symphonyApiToken"
private const val KEY_SPOTIFY_CLIENT_ID = "spotifyClientId"
private const val KEY_SPOTIFY_CLIENT_SECRET = "spotifyClientSecret"
private const val KEY_CALL_CONTACT_WHITELIST = "callContactWhitelist"

// Keys written by earlier releases for the removed chat, Live, Claude and direct Stavrobot modes.
// They are deleted on startup so obsolete credentials do not stay in SharedPreferences.
private val REMOVED_KEYS = listOf(
    "stavrobotBaseUrl",
    "apiToken",
    "sonioxVoice",
    "geminiApiKey",
    "geminiVoice",
    "geminiModel",
    "anthropicBaseUrl",
    "anthropicApiKey",
    "claudeModel",
    "liveSystemInstruction",
    "liveSpeechSpeed",
)

const val DEFAULT_SPEECH_SPEED = 1.3f
// The slowest and fastest speaking rates the app offers.
const val MINIMUM_SPEECH_SPEED = 0.7f
const val MAXIMUM_SPEECH_SPEED = 1.3f
const val DEFAULT_TONES_ENABLED = true
const val DEFAULT_SONIOX_API_KEY = ""
const val DEFAULT_SONIOX_REGION = "eu"
const val DEFAULT_HOME_COMMAND_CATALOGUE = ""
const val DEFAULT_HOME_COMMAND_URL = ""
const val DEFAULT_COLLOQUY_SERVER_ADDRESS = ""
const val DEFAULT_COLLOQUY_TOKEN = ""
const val DEFAULT_SYMPHONY_BASE_URL = ""
const val DEFAULT_SYMPHONY_API_TOKEN = ""
const val DEFAULT_SPOTIFY_CLIENT_ID = ""
const val DEFAULT_SPOTIFY_CLIENT_SECRET = ""
const val DEFAULT_CALL_CONTACT_WHITELIST = ""

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (REMOVED_KEYS.any { key -> prefs.contains(key) }) {
            val editor = prefs.edit()
            REMOVED_KEYS.forEach { key -> editor.remove(key) }
            editor.apply()
        }
    }

    var speechSpeed: Float
        // A value stored by an earlier release may lie outside the supported range, so the range
        // is enforced on every read.
        get() = prefs.getFloat(KEY_SPEECH_SPEED, DEFAULT_SPEECH_SPEED)
            .coerceIn(MINIMUM_SPEECH_SPEED, MAXIMUM_SPEECH_SPEED)
        set(value) = prefs.edit().putFloat(KEY_SPEECH_SPEED, value).apply()

    var tonesEnabled: Boolean
        get() = prefs.getBoolean(KEY_TONES_ENABLED, DEFAULT_TONES_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_TONES_ENABLED, value).apply()

    // Used to transcribe speech in Symphony voice mode.
    var sonioxApiKey: String
        get() = prefs.getString(KEY_SONIOX_API_KEY, DEFAULT_SONIOX_API_KEY) ?: DEFAULT_SONIOX_API_KEY
        set(value) = prefs.edit().putString(KEY_SONIOX_API_KEY, value).apply()

    var sonioxRegion: String
        get() = prefs.getString(KEY_SONIOX_REGION, DEFAULT_SONIOX_REGION) ?: DEFAULT_SONIOX_REGION
        set(value) = prefs.edit().putString(KEY_SONIOX_REGION, value).apply()

    // The home automation command catalogue JSON; Colloquy parses it at each session start.
    var homeCommandCatalogue: String
        get() = prefs.getString(KEY_HOME_COMMAND_CATALOGUE, DEFAULT_HOME_COMMAND_CATALOGUE)
            ?: DEFAULT_HOME_COMMAND_CATALOGUE
        set(value) = prefs.edit().putString(KEY_HOME_COMMAND_CATALOGUE, value).apply()

    // The home command send URL, which carries a secret key, so it is never logged.
    var homeCommandUrl: String
        get() = prefs.getString(KEY_HOME_COMMAND_URL, DEFAULT_HOME_COMMAND_URL)
            ?: DEFAULT_HOME_COMMAND_URL
        set(value) = prefs.edit().putString(KEY_HOME_COMMAND_URL, value).apply()

    // An https or wss origin without a path; ColloquySession validates it and adds /session.
    var colloquyServerAddress: String
        get() = prefs.getString(KEY_COLLOQUY_SERVER_ADDRESS, DEFAULT_COLLOQUY_SERVER_ADDRESS)
            ?: DEFAULT_COLLOQUY_SERVER_ADDRESS
        set(value) = prefs.edit().putString(KEY_COLLOQUY_SERVER_ADDRESS, value).apply()

    // The private shared token goes in the WebSocket Authorization header, never in a URL or log.
    var colloquyToken: String
        get() = prefs.getString(KEY_COLLOQUY_TOKEN, DEFAULT_COLLOQUY_TOKEN) ?: DEFAULT_COLLOQUY_TOKEN
        set(value) = prefs.edit().putString(KEY_COLLOQUY_TOKEN, value).apply()

    var symphonyBaseUrl: String
        get() = prefs.getString(KEY_SYMPHONY_BASE_URL, DEFAULT_SYMPHONY_BASE_URL) ?: DEFAULT_SYMPHONY_BASE_URL
        set(value) = prefs.edit().putString(KEY_SYMPHONY_BASE_URL, value).apply()

    var symphonyApiToken: String
        get() = prefs.getString(KEY_SYMPHONY_API_TOKEN, DEFAULT_SYMPHONY_API_TOKEN) ?: DEFAULT_SYMPHONY_API_TOKEN
        set(value) = prefs.edit().putString(KEY_SYMPHONY_API_TOKEN, value).apply()

    var spotifyClientId: String
        get() = prefs.getString(KEY_SPOTIFY_CLIENT_ID, DEFAULT_SPOTIFY_CLIENT_ID) ?: DEFAULT_SPOTIFY_CLIENT_ID
        set(value) = prefs.edit().putString(KEY_SPOTIFY_CLIENT_ID, value).apply()

    var spotifyClientSecret: String
        get() = prefs.getString(KEY_SPOTIFY_CLIENT_SECRET, DEFAULT_SPOTIFY_CLIENT_SECRET)
            ?: DEFAULT_SPOTIFY_CLIENT_SECRET
        set(value) = prefs.edit().putString(KEY_SPOTIFY_CLIENT_SECRET, value).apply()

    // Stored as the text the settings screen edits, one display name per line.
    var callContactWhitelist: String
        get() = prefs.getString(KEY_CALL_CONTACT_WHITELIST, DEFAULT_CALL_CONTACT_WHITELIST)
            ?: DEFAULT_CALL_CONTACT_WHITELIST
        set(value) = prefs.edit().putString(KEY_CALL_CONTACT_WHITELIST, value).apply()

    // The names the whitelist actually lists. The text field that edits it can hold blank lines and
    // lines with space around the name, neither of which is a name: the tool compares whole display
    // names, so such a line could never match one.
    var callContactWhitelistNames: List<String>
        get() = callContactWhitelist.lines().map { it.trim() }.filter { it.isNotEmpty() }
        set(value) {
            callContactWhitelist = value.joinToString("\n")
        }
}
