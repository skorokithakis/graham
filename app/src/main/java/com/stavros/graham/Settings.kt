package com.stavros.graham

import android.content.Context

private const val PREFS_NAME = "graham_settings"
private const val KEY_SERVER_URL = "serverUrl"
private const val KEY_BODY_TEMPLATE = "bodyTemplate"
private const val KEY_TTS_SPEED = "ttsSpeed"
private const val KEY_TONES_ENABLED = "tonesEnabled"
private const val KEY_SONIOX_API_KEY = "sonioxApiKey"
private const val KEY_SONIOX_REGION = "sonioxRegion"

const val DEFAULT_SERVER_URL = "http://10.0.2.2:3000/chat"
const val DEFAULT_BODY_TEMPLATE = """{"message": "${'$'}transcript", "source": "graham", "sender": "stavros"}"""
const val DEFAULT_TTS_SPEED = 1.3f
const val DEFAULT_TONES_ENABLED = true
const val DEFAULT_SONIOX_API_KEY = ""
const val DEFAULT_SONIOX_REGION = "eu"

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        set(value) = prefs.edit().putString(KEY_SERVER_URL, value).apply()

    var bodyTemplate: String
        get() = prefs.getString(KEY_BODY_TEMPLATE, DEFAULT_BODY_TEMPLATE) ?: DEFAULT_BODY_TEMPLATE
        set(value) = prefs.edit().putString(KEY_BODY_TEMPLATE, value).apply()

    var ttsSpeed: Float
        get() = prefs.getFloat(KEY_TTS_SPEED, DEFAULT_TTS_SPEED)
        set(value) = prefs.edit().putFloat(KEY_TTS_SPEED, value.coerceIn(0.8f, 1.8f)).apply()

    var tonesEnabled: Boolean
        get() = prefs.getBoolean(KEY_TONES_ENABLED, DEFAULT_TONES_ENABLED)
        set(value) = prefs.edit().putBoolean(KEY_TONES_ENABLED, value).apply()

    var sonioxApiKey: String
        get() = prefs.getString(KEY_SONIOX_API_KEY, DEFAULT_SONIOX_API_KEY) ?: DEFAULT_SONIOX_API_KEY
        set(value) = prefs.edit().putString(KEY_SONIOX_API_KEY, value).apply()

    var sonioxRegion: String
        get() = prefs.getString(KEY_SONIOX_REGION, DEFAULT_SONIOX_REGION) ?: DEFAULT_SONIOX_REGION
        set(value) = prefs.edit().putString(KEY_SONIOX_REGION, value).apply()
}
