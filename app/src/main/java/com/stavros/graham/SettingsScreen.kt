package com.stavros.graham

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(onSave: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }

    var stavrobotBaseUrl by remember { mutableStateOf(settings.stavrobotBaseUrl) }
    var apiToken by remember { mutableStateOf(settings.apiToken) }
    var ttsSpeed by remember { mutableFloatStateOf(settings.ttsSpeed) }
    var tonesEnabled by remember { mutableStateOf(settings.tonesEnabled) }
    var sonioxApiKey by remember { mutableStateOf(settings.sonioxApiKey) }
    var sonioxRegion by remember { mutableStateOf(settings.sonioxRegion) }
    var sonioxVoice by remember { mutableStateOf(settings.sonioxVoice) }
    var geminiApiKey by remember { mutableStateOf(settings.geminiApiKey) }
    var geminiVoice by remember { mutableStateOf(settings.geminiVoice) }
    var geminiModel by remember { mutableStateOf(settings.geminiModel) }
    var homeCommandCatalogue by remember { mutableStateOf(settings.homeCommandCatalogue) }
    var homeCommandUrl by remember { mutableStateOf(settings.homeCommandUrl) }
    var anthropicBaseUrl by remember { mutableStateOf(settings.anthropicBaseUrl) }
    var anthropicApiKey by remember { mutableStateOf(settings.anthropicApiKey) }
    var claudeModel by remember { mutableStateOf(settings.claudeModel) }
    var liveSystemInstruction by remember { mutableStateOf(settings.liveSystemInstruction) }
    var liveSpeechSpeed by remember { mutableFloatStateOf(settings.liveSpeechSpeed) }
    var symphonyBaseUrl by remember { mutableStateOf(settings.symphonyBaseUrl) }
    var symphonyApiToken by remember { mutableStateOf(settings.symphonyApiToken) }
    var spotifyClientId by remember { mutableStateOf(settings.spotifyClientId) }
    var spotifyClientSecret by remember { mutableStateOf(settings.spotifyClientSecret) }
    var callContactWhitelist by remember { mutableStateOf(settings.callContactWhitelist) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            // The form is taller than the screen once the keyboard is open, so it scrolls to keep
            // the Save button reachable.
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Settings",
            style = MaterialTheme.typography.headlineMedium,
        )

        SectionHeading("Stavrobot")

        OutlinedTextField(
            value = stavrobotBaseUrl,
            onValueChange = { stavrobotBaseUrl = it },
            label = { Text("Stavrobot base URL") },
            supportingText = { Text("The bot's public address; the app adds /v1/chat/completions") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = apiToken,
            onValueChange = { apiToken = it },
            label = { Text("API token") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            // The token lets the app act as the user on the bot and must not sit readable on screen.
            visualTransformation = PasswordVisualTransformation(),
        )

        OutlinedTextField(
            value = callContactWhitelist,
            onValueChange = { callContactWhitelist = it },
            label = { Text("Contacts that are called without asking") },
            supportingText = {
                Text(
                    "One display name per line, spelled as the contact is. call_contact calls " +
                        "these at once and asks about every other contact first.",
                )
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )

        SectionHeading("Soniox (chat mode)")

        OutlinedTextField(
            value = sonioxApiKey,
            onValueChange = { sonioxApiKey = it },
            label = { Text("Soniox API key") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = sonioxRegion,
            onValueChange = { sonioxRegion = it },
            label = { Text("Soniox region") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = sonioxVoice,
            onValueChange = { sonioxVoice = it },
            label = { Text("Soniox voice") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        Text(text = "TTS speed: ${"%.2f".format(ttsSpeed)}x")
        Slider(
            value = ttsSpeed,
            onValueChange = { raw ->
                // Snap to the nearest 0.05 increment so the displayed value matches
                // what will actually be stored.
                val steps = ((raw - MINIMUM_TTS_SPEED) / 0.05f).roundToInt()
                ttsSpeed = MINIMUM_TTS_SPEED + steps * 0.05f
            },
            valueRange = MINIMUM_TTS_SPEED..MAXIMUM_TTS_SPEED,
            // 11 internal steps = 12 positions of 0.05 across the 0.7–1.3 range.
            steps = 11,
            modifier = Modifier.fillMaxWidth(),
        )

        SectionHeading("Gemini (Live mode)")

        OutlinedTextField(
            value = geminiApiKey,
            onValueChange = { geminiApiKey = it },
            label = { Text("Gemini API key") },
            supportingText = { Text("Used by Live mode, which talks to the Gemini Live API") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            // The key buys the Live API on the user's account, so it must not sit readable on screen.
            visualTransformation = PasswordVisualTransformation(),
        )

        OutlinedTextField(
            value = geminiVoice,
            onValueChange = { geminiVoice = it },
            label = { Text("Gemini voice") },
            supportingText = { Text("A prebuilt Live API voice, for example Zephyr or Puck") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = geminiModel,
            onValueChange = { geminiModel = it },
            label = { Text("Gemini model") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = liveSystemInstruction,
            onValueChange = { liveSystemInstruction = it },
            label = { Text("Live system instruction") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 4,
        )

        TextButton(onClick = { liveSystemInstruction = DEFAULT_LIVE_SYSTEM_INSTRUCTION }) {
            Text("Reset to default")
        }

        Text(text = "Live speech speed: ${"%.2f".format(liveSpeechSpeed)}x")
        Slider(
            value = liveSpeechSpeed,
            onValueChange = { raw ->
                val steps = ((raw - MINIMUM_LIVE_SPEECH_SPEED) / 0.05f).roundToInt()
                liveSpeechSpeed = MINIMUM_LIVE_SPEECH_SPEED + steps * 0.05f
            },
            valueRange = MINIMUM_LIVE_SPEECH_SPEED..MAXIMUM_LIVE_SPEECH_SPEED,
            // 13 internal steps = 14 positions of 0.05 across the 0.8–1.5 range.
            steps = 13,
            modifier = Modifier.fillMaxWidth(),
        )

        SectionHeading("Home (Live mode)")

        val catalogueStatus = remember(homeCommandCatalogue) {
            when (val result = parseHomeCommandCatalogue(homeCommandCatalogue)) {
                HomeCommandCatalogueParseResult.Blank -> null
                is HomeCommandCatalogueParseResult.Parsed ->
                    "${result.catalogue.recognisedFormCount} commands recognised"
                is HomeCommandCatalogueParseResult.Invalid -> result.reason
            }
        }
        val catalogueSupportingText: (@Composable () -> Unit)? = if (catalogueStatus == null) {
            null
        } else {
            { Text(catalogueStatus) }
        }

        OutlinedTextField(
            value = homeCommandCatalogue,
            onValueChange = { homeCommandCatalogue = it },
            label = { Text("Home command catalogue") },
            supportingText = catalogueSupportingText,
            modifier = Modifier.fillMaxWidth(),
            minLines = 4,
        )

        OutlinedTextField(
            value = homeCommandUrl,
            onValueChange = { homeCommandUrl = it },
            label = { Text("Home command URL") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            // The Gweet URL contains a secret key and must not sit readable on screen.
            visualTransformation = PasswordVisualTransformation(),
        )

        SectionHeading("Claude (Live mode)")

        OutlinedTextField(
            value = anthropicBaseUrl,
            onValueChange = { anthropicBaseUrl = it },
            label = { Text("Anthropic base URL") },
            supportingText = { Text("The API's address; the app adds /v1/messages") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = anthropicApiKey,
            onValueChange = { anthropicApiKey = it },
            label = { Text("Anthropic API key") },
            supportingText = { Text("Used by Live mode's ask_claude tool") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            // The key buys Messages API requests on the user's account, so it must not sit readable on screen.
            visualTransformation = PasswordVisualTransformation(),
        )

        OutlinedTextField(
            value = claudeModel,
            onValueChange = { claudeModel = it },
            label = { Text("Claude model") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        SectionHeading("Symphony")

        OutlinedTextField(
            value = symphonyBaseUrl,
            onValueChange = { symphonyBaseUrl = it },
            label = { Text("Symphony base URL") },
            supportingText = { Text("The daemon's address; the app adds /api/v1") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = symphonyApiToken,
            onValueChange = { symphonyApiToken = it },
            label = { Text("Symphony API token") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            // The token can act as the user on the daemon and must not sit readable on screen.
            visualTransformation = PasswordVisualTransformation(),
        )

        SectionHeading("Spotify")

        OutlinedTextField(
            value = spotifyClientId,
            onValueChange = { spotifyClientId = it },
            label = { Text("Spotify client ID") },
            supportingText = { Text("From a Spotify app's dashboard; play_song needs it to search") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        OutlinedTextField(
            value = spotifyClientSecret,
            onValueChange = { spotifyClientSecret = it },
            label = { Text("Spotify client secret") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            // The secret buys tokens that act as the app, so it must not sit readable on screen.
            visualTransformation = PasswordVisualTransformation(),
        )

        SectionHeading("Sounds")

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Enable tones")
            Switch(
                checked = tonesEnabled,
                onCheckedChange = { tonesEnabled = it },
            )
        }

        Button(
            onClick = {
                settings.stavrobotBaseUrl = stavrobotBaseUrl
                settings.apiToken = apiToken
                settings.ttsSpeed = ttsSpeed
                settings.tonesEnabled = tonesEnabled
                settings.sonioxApiKey = sonioxApiKey
                settings.sonioxRegion = sonioxRegion
                settings.sonioxVoice = sonioxVoice
                settings.geminiApiKey = geminiApiKey
                settings.geminiVoice = geminiVoice
                settings.geminiModel = geminiModel
                settings.homeCommandCatalogue = homeCommandCatalogue
                settings.homeCommandUrl = homeCommandUrl
                settings.anthropicBaseUrl = anthropicBaseUrl
                settings.anthropicApiKey = anthropicApiKey
                settings.claudeModel = claudeModel
                settings.liveSystemInstruction = liveSystemInstruction
                settings.liveSpeechSpeed = liveSpeechSpeed
                settings.symphonyBaseUrl = symphonyBaseUrl
                settings.symphonyApiToken = symphonyApiToken
                settings.spotifyClientId = spotifyClientId
                settings.spotifyClientSecret = spotifyClientSecret
                settings.callContactWhitelist = callContactWhitelist
                onSave()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Save")
        }
    }
}

@Composable
private fun SectionHeading(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
    )
}
