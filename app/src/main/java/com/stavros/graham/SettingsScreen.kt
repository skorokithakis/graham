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

    var speechSpeed by remember { mutableFloatStateOf(settings.speechSpeed) }
    var tonesEnabled by remember { mutableStateOf(settings.tonesEnabled) }
    var sonioxApiKey by remember { mutableStateOf(settings.sonioxApiKey) }
    var sonioxRegion by remember { mutableStateOf(settings.sonioxRegion) }
    var homeCommandCatalogue by remember { mutableStateOf(settings.homeCommandCatalogue) }
    var homeCommandUrl by remember { mutableStateOf(settings.homeCommandUrl) }
    var colloquyServerAddress by remember { mutableStateOf(settings.colloquyServerAddress) }
    var colloquyToken by remember { mutableStateOf(settings.colloquyToken) }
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

        SectionHeading("Colloquy")

        // The validation functions throw for an unusable value; the screen shows their message as
        // the field's supporting text instead of failing when the text changes.
        val colloquyServerAddressStatus = remember(colloquyServerAddress) {
            if (colloquyServerAddress.isBlank()) {
                null
            } else {
                try {
                    colloquySessionUrl(colloquyServerAddress)
                    null
                } catch (exception: IllegalArgumentException) {
                    exception.message
                }
            }
        }
        val colloquyServerAddressSupportingText: (@Composable () -> Unit) = {
            Text(
                colloquyServerAddressStatus
                    ?: "The server's https or wss origin, without a path; the app adds /session",
            )
        }

        OutlinedTextField(
            value = colloquyServerAddress,
            onValueChange = { colloquyServerAddress = it },
            label = { Text("Colloquy server address") },
            supportingText = colloquyServerAddressSupportingText,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        val colloquyTokenStatus = remember(colloquyToken) {
            if (colloquyToken.isBlank()) {
                null
            } else {
                try {
                    checkColloquyToken(colloquyToken)
                    null
                } catch (exception: IllegalArgumentException) {
                    exception.message
                }
            }
        }
        val colloquyTokenSupportingText: (@Composable () -> Unit) = {
            Text(colloquyTokenStatus ?: "The private shared token from the server")
        }

        OutlinedTextField(
            value = colloquyToken,
            onValueChange = { colloquyToken = it },
            label = { Text("Colloquy token") },
            supportingText = colloquyTokenSupportingText,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            // The token authenticates this device to the server and must not sit readable on screen.
            visualTransformation = PasswordVisualTransformation(),
        )

        SectionHeading("Soniox")

        OutlinedTextField(
            value = sonioxApiKey,
            onValueChange = { sonioxApiKey = it },
            label = { Text("Soniox API key") },
            supportingText = { Text("Used by Symphony voice mode to transcribe speech") },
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

        SectionHeading("Home")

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
            // The home command URL contains a secret key and must not sit readable on screen.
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

        SectionHeading("Calls")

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

        SectionHeading("Sounds")

        Text(text = "Speech speed: ${"%.2f".format(speechSpeed)}x")
        Slider(
            value = speechSpeed,
            onValueChange = { raw ->
                // Snap to the nearest 0.05 increment so the displayed value matches
                // what will actually be stored.
                val steps = ((raw - MINIMUM_SPEECH_SPEED) / 0.05f).roundToInt()
                speechSpeed = MINIMUM_SPEECH_SPEED + steps * 0.05f
            },
            valueRange = MINIMUM_SPEECH_SPEED..MAXIMUM_SPEECH_SPEED,
            // 11 internal steps = 12 positions of 0.05 across the 0.7–1.3 range.
            steps = 11,
            modifier = Modifier.fillMaxWidth(),
        )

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
                settings.speechSpeed = speechSpeed
                settings.tonesEnabled = tonesEnabled
                settings.sonioxApiKey = sonioxApiKey
                settings.sonioxRegion = sonioxRegion
                settings.homeCommandCatalogue = homeCommandCatalogue
                settings.homeCommandUrl = homeCommandUrl
                settings.colloquyServerAddress = colloquyServerAddress
                settings.colloquyToken = colloquyToken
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
