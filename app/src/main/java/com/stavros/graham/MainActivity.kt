package com.stavros.graham

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch

enum class NavigationDestination(val label: String) {
    Conversation("Conversation"),
    Symphony("Symphony"),
    Settings("Settings"),
    About("About"),
    ModelStatus("Model status"),
}

class MainActivity : ComponentActivity() {
    // The instance the Symphony screen uses, because viewModel() there is scoped to this activity. A
    // voice command has to know whether the Symphony loop is running even when its screen is not
    // the one showing.
    private val symphonyViewModel: SymphonyViewModel by viewModels()

    // The same instance the Conversation screen renders, so a voice command can be dropped while
    // Live mode is running and settings changes reach the chat client Live mode uses for Stavrobot.
    private val liveViewModel: LiveViewModel by viewModels()

    // Lives in the activity rather than a ViewModel so it is dropped on recreation, which is
    // what makes a single trigger fire once.
    private val voiceCommandPending = mutableStateOf(false)

    // Set by the Conversation screen's Start Symphony button. The Symphony screen consumes it and
    // starts its voice mode, because that mode has to run on its own screen: leaving that screen
    // stops it. Every other way of changing the destination clears it, so a later visit does not
    // start from a request that navigation has already taken the screen away from.
    private val symphonyStartPending = mutableStateOf(false)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A non-null savedInstanceState means recreation (rotation, process death), not a launch,
        // so the intent is only honoured on a genuine launch.
        if (savedInstanceState == null) {
            handleVoiceCommand(intent.action)
        }
        // The logs hold the audio of the replies the messages keep for replay, and the view model
        // survives a recreation with those messages, so deleting them then would break every
        // replay button. Only a start without saved state begins a conversation from nothing.
        if (savedInstanceState == null) {
            File(cacheDir, "audio_logs").deleteRecursively()
        }
        enableEdgeToEdge()
        val activityWindow = window
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    var currentDestination by remember { mutableStateOf(NavigationDestination.Conversation) }
                    val conversationViewModel: ConversationViewModel = viewModel()
                    val conversationState by conversationViewModel.state.collectAsState()
                    val liveState by liveViewModel.state.collectAsState()
                    val voiceCommandRequested by voiceCommandPending
                    val symphonyStartRequested by symphonyStartPending

                    // The trigger may arrive while another destination is showing. ConversationScreen
                    // only exists on the Conversation destination and is what consumes the trigger,
                    // so route there first.
                    LaunchedEffect(voiceCommandRequested) {
                        if (voiceCommandRequested) {
                            symphonyStartPending.value = false
                            currentDestination = NavigationDestination.Conversation
                        }
                    }

                    // Keep the screen on only while the app is actively doing something, so the
                    // normal screen timeout applies when the user isn't interacting.
                    LaunchedEffect(conversationState, liveState) {
                        val conversationActive = conversationState != ConversationState.Idle ||
                            liveState != LiveState.Idle
                        if (conversationActive) {
                            activityWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            activityWindow.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }

                    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
                    val scope = rememberCoroutineScope()

                    // Back press on any non-Conversation destination returns to Conversation,
                    // mirroring the old back-from-Settings behavior.
                    if (currentDestination != NavigationDestination.Conversation) {
                        BackHandler {
                            symphonyStartPending.value = false
                            currentDestination = NavigationDestination.Conversation
                        }
                    }

                    ModalNavigationDrawer(
                        drawerState = drawerState,
                        drawerContent = {
                            ModalDrawerSheet {
                                NavigationDestination.entries.forEach { destination ->
                                    NavigationDrawerItem(
                                        label = { Text(destination.label) },
                                        selected = currentDestination == destination,
                                        onClick = {
                                            if (destination != NavigationDestination.Conversation) {
                                                conversationViewModel.stopConversation()
                                                liveViewModel.stopConversation()
                                            }
                                            symphonyStartPending.value = false
                                            currentDestination = destination
                                            scope.launch { drawerState.close() }
                                        },
                                    )
                                }
                            }
                        },
                    ) {
                        Scaffold(
                            topBar = {
                                TopAppBar(
                                    navigationIcon = {
                                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                            Icon(
                                                imageVector = Icons.Filled.Menu,
                                                contentDescription = "Open navigation drawer",
                                            )
                                        }
                                    },
                                    title = {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Image(
                                                painter = painterResource(id = R.drawable.ic_graham_logo),
                                                contentDescription = null,
                                                modifier = Modifier.size(24.dp),
                                            )
                                            Text("Graham")
                                        }
                                    },
                                    actions = {
                                        IconButton(
                                            onClick = {
                                                conversationViewModel.clearMessages()
                                                liveViewModel.clearMessages()
                                            },
                                            enabled = conversationState == ConversationState.Idle &&
                                                liveState == LiveState.Idle,
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Delete,
                                                contentDescription = "Clear conversation",
                                            )
                                        }
                                    },
                                )
                            },
                        ) { innerPadding ->
                            Surface(modifier = Modifier.padding(innerPadding)) {
                                when (currentDestination) {
                                    NavigationDestination.Conversation -> ConversationScreen(
                                        conversationViewModel = conversationViewModel,
                                        liveViewModel = liveViewModel,
                                        autoStartRequested = voiceCommandRequested,
                                        onAutoStartConsumed = { voiceCommandPending.value = false },
                                        onStartSymphony = {
                                            symphonyStartPending.value = true
                                            currentDestination = NavigationDestination.Symphony
                                        },
                                    )
                                    NavigationDestination.Symphony -> SymphonyScreen(
                                        autoStartRequested = symphonyStartRequested,
                                        onAutoStartConsumed = { symphonyStartPending.value = false },
                                    )
                                    NavigationDestination.Settings -> SettingsScreen(
                                        onSave = {
                                            conversationViewModel.reloadSettings()
                                            liveViewModel.reloadSettings()
                                            currentDestination = NavigationDestination.Conversation
                                        },
                                    )
                                    NavigationDestination.About -> AboutScreen()
                                    NavigationDestination.ModelStatus -> ModelStatusScreen()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // launchMode=singleTask delivers a later launch here instead of creating a second activity.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleVoiceCommand(intent.action)
    }

    // A voice command during a Symphony run is dropped: it would route away from the Symphony
    // screen, which disposes it and stops the loop with its foreground service, and the chat turn
    // it started would then be refused a background service start. The assistant app Middle sent
    // the one observed, on an earbud press, which is not meant as a chat command while the
    // hands-free loop is running.
    private fun handleVoiceCommand(action: String?) {
        if (action != Intent.ACTION_VOICE_COMMAND) return
        if (symphonyViewModel.ui.value.state != SymphonyState.Idle) return
        if (liveViewModel.state.value != LiveState.Idle) return
        voiceCommandPending.value = true
    }
}

