# Architecture

## Detected stack

- **Language:** Kotlin 2.0.21 (100% of source; `gradle/libs.versions.toml`)
- **Platform:** Android — minSdk 24, targetSdk 35, compileSdk 35 (`app/build.gradle.kts`)
- **UI framework:** Jetpack Compose + Material 3 (`compose-bom = "2024.12.01"`, `app/build.gradle.kts`)
- **Build system:** Gradle 8 with Kotlin DSL (`build.gradle.kts`, `settings.gradle.kts`); version catalog at `gradle/libs.versions.toml`
- **AGP version:** 8.7.3

### Dependencies (from `gradle/libs.versions.toml` + `app/build.gradle.kts`)

| Library | Version | Purpose |
|---|---|---|
| `androidx.core:core-ktx` | 1.15.0 | Android KTX extensions |
| `androidx.activity:activity-compose` | 1.9.3 | Compose activity integration |
| `androidx.lifecycle:lifecycle-viewmodel-compose` | 2.8.7 | ViewModel in Compose |
| `androidx.compose:compose-bom` | 2024.12.01 | Compose BOM |
| `androidx.compose.material3:material3` | (BOM-managed) | Material 3 UI |
| `com.squareup.okhttp3:okhttp` | 4.12.0 | HTTP client for chat server; WebSocket client for Soniox; transport of the Symphony clip player |
| `androidx.media3:media3-exoplayer` and `media3-datasource-okhttp` | 1.9.4 | ExoPlayer playback of a Symphony speech clip as a progressive stream, read through the clip player's OkHttp client |
| `com.mikepenz:multiplatform-markdown-renderer-m3` | 0.27.0 | Renders Markdown in bot message bubbles and the Symphony reply, through the shared style in `MarkdownText.kt` |
| `sherpa-onnx-1.12.32.aar` | 1.12.32 (local) | On-device voice activity detection via ONNX runtime (k2-fsa/sherpa-onnx) |

### Speech / audio

- **STT:** Soniox real-time model `stt-rt-v6` over a WebSocket (`SonioxStream.kt`). One WebSocket is opened per listening session to `wss://<regional host>/transcribe-websocket`, authenticated with an `Authorization: Bearer <key>` header built from the `Soniox API key` setting. The host comes from the free-text `Soniox region` setting (default `eu`): blank or `us` maps to `stt-rt.soniox.com`, anything else `X` maps to `stt-rt.X.soniox.com`. The region is accepted only when it is blank or a single hostname label (lowercase letters, digits and hyphens); any other value, or a blank API key, ends the attempt through `onError` before the recorder starts. The check of the key and region and the region-to-host mapping are shared with speech synthesis (`SonioxCredentials.kt`). The start request is JSON naming the model, `pcm_s16le`, 16 kHz, one channel and the `en` language hint, and it carries a Soniox `context` object only when the voice mode supplies one: Symphony voice mode sends a `general` `domain` fact and a `text` description of what the speaker says, so the model expects the words that mode has. Chat mode sends no context, because it has no commands and the bias would only skew its transcripts. Every 512-sample window read from `AudioRecord` is streamed as a binary frame (16-bit little-endian PCM, 16 kHz mono) whether or not speech is detected, because Soniox only finalizes quickly on a stream that has already received the audio. Silero VAD (on-device, via sherpa-onnx `Vad`) detects the end of speech; when it does, the app sends `{"type":"finalize"}` and uses the concatenated final tokens received up to the `<fin>` token as the transcript. No `<fin>` within 10 s, a missing API key, a socket failure and a Soniox error response all end listening through `onError`, which stops the recorder, shows the reason as an `Error: <message>` bubble, plays the error tone before Bluetooth call mode is withdrawn and then ends the turn in Idle. There is no retry or reconnect. Stopping the recording drops the socket without a graceful close, since the final response is not needed. OkHttp's default read timeout covers the handshake only: OkHttp clears the socket's read timeout once the WebSocket upgrade has succeeded, so a stream stays open while the user is silent. The Silero model lives in `app/src/main/assets/silero-vad/`. (`SpeechRecognizer.kt`, `SonioxStream.kt`)
- **TTS:** Soniox real-time model `tts-rt-v2` over a WebSocket (`SonioxTts.kt`), with the same API key and region settings as STT and the host prefix `tts-rt`. One WebSocket is opened per turn to `wss://<regional host>/tts-websocket` as soon as the state becomes Sending, so that the time to connect is spent while the chat server is still thinking; it sends `{"keep_alive": true}` every 25 s while it waits because Soniox closes a connection that has sent nothing for 40 s. When the state becomes Speaking the reply is sent as one stream: a configuration message (`model`, `language` `en`, the `Soniox voice` setting (default `Sebastian`), `audio_format` `pcm_s16le`, `sample_rate` 24000, `speed`, `stream_id`), then the text in messages of at most 5000 characters with `text_end: true` on the last. The audio of the base64 `audio` messages is played through `AudioTrack` (`MODE_STREAM`, `USAGE_MEDIA` / `CONTENT_TYPE_SPEECH`) as it arrives, and the stream is complete on `terminated`. A `playbackHeadPosition` wait keeps the track alive until the mixer has taken the last speech frame. When the track is routed to Bluetooth, the playback then asks `AudioTrack.getTimestamp` for one reported position and the monotonic time at which it is presented (or committed to be presented), extrapolates from that position to the time the last speech frame is presented, and waits until that time plus a 200 ms margin, capped at the previous fixed second; that second is also used when the route reports no timestamp or when the head wait gave up stalled short of the last speech frame, because the Bluetooth stack and the headset buffer beyond what Android reports. `stopPlayback()` ends only the sound of the reply being spoken; its recording keeps receiving the rest of its stream. The connection of a reply passes to its recording as soon as the reply is created, so the `closeConnection()` of the end of the turn and the connection of the next turn can only ever close a connection that no reply is using. Every reply is received from its first chunk by a recording of `SonioxTts`, on a scope of its own, which is the only reader of the connection: it keeps every chunk and forwards it to the playback that writes the `AudioTrack`, so cancelling the playback cannot lose audio. A recording ends on `terminated`, on the 10 s stall timeout or on a connection failure, and `abortRecordings()` ends it when the screen goes away; then it writes the audio that arrived to a WAV file in `cacheDir/audio_logs/tts/`, closes its connection and attaches the file to the reply by its message id, on the main thread. The reply's bubble replays that file, and only a reply that never had any audio is left without a button, so Stop and an ending with an error keep the audio of the reply they cut short: that is what makes the replay after the Stop work. While a reply's recording is still running and the reply is not being spoken, its bubble shows a disabled play icon inside an indeterminate progress ring of the same 36 dp as the button, which becomes the replay button when the file arrives and disappears when the stream carried no audio. A failure of a stream whose reply was interrupted only ends that recording, which keeps the audio it received, with no error bubble and no tone. While the reply is spoken, the last bot message's play button is an enabled pause button: tapping it, or Next on a headset, calls `ConversationViewModel.interruptSpeaking()`, which also cancels a `/stop` hangup that the reply asked for, and then `SonioxTts.stopPlayback()`, which cancels the playback so the sound ends at once and the turn goes on to Listening while the recording keeps reading; the reply's connection already belongs to its recording at that point, so the `closeConnection()` of the end of the turn leaves the stream still being recorded alone. A missing or invalid key or region, a connection failure, a Soniox error response, or 10 s without audio while the reply is being played end the turn through `endWithError`: the reply's bubble is kept, an `Error speaking response: <message>` bubble is added, the error tone plays as media, and the turn ends in Idle. There is no retry, no fallback to on-device synthesis, and a stream is not split when its audio would exceed Soniox's two-minute limit per stream. (`SonioxTts.kt`, `ConversationScreen.kt`)
- **Tones:** Sine tones generated in code and played through a static `AudioTrack`. The start tone (880 Hz, 200 ms) plays right after the recorder starts, on every entry to Listening, so it marks the moment the microphone is live. The stop tone (660 Hz, 200 ms) plays when Silero VAD closes a speech segment. It runs at the same time as transcription, and the transcript is delivered only after the tone has ended. If the transcript is blank the app keeps listening and plays the start tone again. A falling sweep (880 Hz to 440 Hz, 500 ms) plays on `/stop` hangup. An error tone (two 330 Hz beeps of 140 ms separated by 90 ms of silence) marks a turn that ended in an error, and a waiting tone (a 440 Hz sine whose amplitude swells between 2.4% and 12% of full scale every 600 ms) plays from the start of the chat request until it ends. The start, stop, hangup and error tones play at a quarter of full scale and the waiting tone at 0.096 of full scale, far below the level that would drown the replies. The start, stop, hangup and error tones fade in and out linearly over 15 ms so their edges do not click; the waiting tone's buffer is one whole 600 ms period, exactly 264 cycles of 440 Hz, so it loops without a seam, and its gain is faded out over about 40 ms once it is playing, before its track is stopped, so the cut does not click either. The amplitudes and the fade length are named constants in `TonePlayer.kt`, chosen from audio samples; they have not been tuned on a headset. For a Bluetooth headset in call mode the start, stop and error tones use `USAGE_VOICE_COMMUNICATION`, otherwise `USAGE_MEDIA`. The hangup and waiting tones always use media, even though the waiting tone starts with the request a moment before the screen withdraws call mode. A mutex keeps tones from overlapping. User-toggleable via `Settings.tonesEnabled`. The error tone is played by the one function that ends a conversation with an error message from any state: it comes after the recorder or the reply has stopped and, while the turn is still in Listening, before Bluetooth call mode is withdrawn, so a headset does not drop it. A chat server failure plays the same tone as media before the return to Listening, because entering Listening requests call mode at once. The waiting tone starts with the chat request and plays without a gap until the request returns or fails, or the turn is ended. It is a coroutine child of the request that is cancelled and joined before the reply is handled and before an error is reported, and its track is released before the tone mutex is released, so an error tone or the next start tone waits at most for the fade-out. Once the loop is playing, stopping it fades its gain out over about 40 ms; a request that ends before playback started has no fade. Stopping it when the request returns adds that fade to the reply. On a headset that drops sound while it changes from call mode back to playback mode, the first second or so is not heard, which is accepted. (`TonePlayer.kt`, `SpeechRecognizer.kt`, `ConversationViewModel.kt`, `ConversationScreen.kt`, `VoiceAudioSession.kt`)
- **Bluetooth microphone:** A Bluetooth headset has a playback mode without microphone (A2DP) and a call mode with microphone (SCO or LE Audio). `BluetoothScoManager` requests call mode when Listening starts and withdraws the request when Listening ends, so TTS keeps playback quality. It looks the communication device up on every start, after only a quick check that any Bluetooth communication device is available, because a headset can be connected or disconnected between turns; when none is found the preferred input device is cleared so the recorder cannot stay on a stale one. The change is asynchronous and some headsets drop audio that plays during it. For that reason `start()` suspends until the SCO link reports connected (3 s timeout), and only then does the recorder start and the start tone play. `VoiceAudioSession` registers an `AudioDeviceCallback` for its lifetime: a removed headset output device while the session is in use ends it after the call mode request has been withdrawn, so the error tone plays as media instead of going to the phone earpiece. Devices that are already present are reported as added at registration and are not acted on. (`BluetoothScoManager.kt`, `VoiceAudioSession.kt`)
- **Media buttons:** A framework `MediaSession` (`ConversationMediaSession.kt`) exists for exactly one conversation: created and activated when the state leaves Idle, released on returning to it and on leaving the screen, because an inactive session that is registered can still be chosen by Android to receive media keys and would take the Play button from the music app in Idle. It reports `STATE_PLAYING` with the play, pause, stop, previous and next actions, which is what makes the system send media keys to it rather than to that app. Play, Pause, Previous and Stop end the conversation like the Stop button (Previous takes that role because the user's car has no Play/Pause button), and Next, the pause button of the reply, interrupts only when the caller's predicate says the reply can be interrupted, which for chat mode is Speaking and for Symphony voice mode is Reading. `KEYCODE_MEDIA_PLAY_PAUSE` and `KEYCODE_HEADSETHOOK` are handled in `onMediaButtonEvent` instead of by the framework's default, which holds them for the double tap timeout and reads a second press as Next: the down event stops the conversation at once, both halves of the press are consumed, and every other key is left to the default. The callbacks run on the main thread, as the state changes require. Routing is best effort: the first Listening of a conversation may still send the buttons to the last music app, and in Bluetooth call mode headsets may send call commands rather than media keys.
- **Audio focus:** `AUDIOFOCUS_GAIN_TRANSIENT` with `USAGE_VOICE_COMMUNICATION` is requested when listening starts and abandoned on idle, pausing other media. The request carries a listener: a full loss or a transient loss ends the conversation with an error message and the error tone, while a transient loss that allows ducking (a notification or a navigation prompt) is ignored. If the request is not granted, for example during a phone call, the conversation ends the same way before the recorder starts. (`VoiceAudioSession.kt`)
- **Markdown rendering and stripping:** Bot responses and the Symphony reply are rendered with one shared Markdown style (`MarkdownText` in `MarkdownText.kt`), so a heading, a list or a code block looks the same in a chat bubble and on the Symphony screen. It takes only the text colour, because the bubble sits on `secondaryContainer` and the Symphony screen on `surface`; headings are pulled down to `titleLarge`/`titleMedium`/`titleSmall`, prose stays at `bodyLarge` with quotes in italic `bodyMedium`, code and inline code are monospaced on a 10% tint of the caller's text colour, links take the primary colour, and blocks are spaced 6 dp apart. Both are stripped of syntax before TTS via `stripMarkdown()` so formatting characters are not read aloud. (`MarkdownUtils.kt`)

### Deployment / runtime

- Single-module Android app (`include(":app")` in `settings.gradle.kts`).
- No Docker, CI, or cloud tooling detected.
- No signing config in `app/build.gradle.kts` (release build has `isMinifyEnabled = false` and no explicit `signingConfig`).

---

## What "dialog" / "conversation" means in this codebase

There is no Android `Dialog` widget anywhere in this app. The word "dialog" does not appear in the source. The concept the codebase uses instead is a **conversation**: a back-and-forth voice exchange between the user and a remote chat server, mediated by cloud STT and cloud TTS.

The conversation is modelled as a four-state machine (`ConversationState.kt`):

```
Idle → Listening → Sending → Speaking → Listening → …
```

- **Idle** — nothing is happening; the "Start" and "Start Symphony" buttons are shown side by side.
- **Listening** — `AudioRecord` is capturing mic input and streaming it to Soniox; Silero VAD watches for speech boundaries; when speech ends, Soniox is asked to finalize and returns the transcript.
- **Sending** — the transcript has been handed to `ChatClient`, which POSTs it to the configured server URL and awaits a response.
- **Speaking** — the server's response text is being synthesised and played back by `SonioxTts`; when playback finishes the state returns to `Listening` automatically.

The `ConversationViewModel` owns the state machine and the message list (`List<ChatMessage>`). `ConversationScreen` observes both via `StateFlow` and drives the shared voice audio session `VoiceAudioSession` and `SonioxTts` in response to state changes via `LaunchedEffect(state)`.

---

## How server communication works

**Class:** `ChatClient` (`app/src/main/java/com/stavros/graham/ChatClient.kt`)

**Transport:** OkHttp 4 — a single `OkHttpClient` instance per `ChatClient`, with 120-second timeouts on connect, read, and write.

**Request shape:**
- Method: `POST`
- Content-Type: `application/json`
- URL: user-configurable at runtime (stored in `SharedPreferences` via `Settings.kt`; default `http://10.0.2.2:3000/chat`)
- Body: a user-configurable JSON template (also in `SharedPreferences`; default `{"message": "$transcript", "source": "graham", "sender": "stavros"}`). The literal string `$transcript` in the template is replaced with the JSON-escaped transcription before sending.

**Authentication:** If the URL contains `user:pass@host` credentials, `ChatClient.parseBasicAuth()` strips them from the URL and adds an `Authorization: Basic …` header. No other auth mechanism exists.

**Response shape:** The server should return a JSON object with a `"response"` string field. If JSON parsing fails, the raw response body is used as-is. A non-2xx HTTP status throws `IOException`.

**Lifecycle:** `ConversationViewModel` constructs a `ChatClient` from the current settings on startup and on every `reloadSettings()` call (triggered when the user saves settings). `ChatClient.shutdown()` drains the OkHttp dispatcher and connection pool.

**Call site:** `ConversationViewModel.onSpeechResult()` calls `chatClient.sendMessage(text)` inside a `viewModelScope.launch` coroutine. The call runs on `Dispatchers.IO` (enforced inside `ChatClient.sendMessage` via `withContext`).

---

## Symphony voice mode

The **Symphony** destination is a second voice loop, over the Symphony daemon's agent API (`GET /api/v1`, with the `webui.api_token` from Settings as a bearer token). Settings holds the daemon's base URL and the client adds `/api/v1` to it, while the speech call answers the clips' full path. It is not chat mode with another server: chat mode is one request and one reply, while this is a queue with an open-ended wait, so it has its own view model (`SymphonyViewModel`) and its own five states (`SymphonyState`: Idle → Waiting → Reading → Listening → Sending → Waiting …). The voice stack itself is the shared `VoiceAudioSession`; reading a clip is `ClipPlayer`; the API calls are `SymphonyClient`.

**Find.** `SymphonyClient.listTickets()` asks for `state=Needs Input&unread=true`, newest first. For each ticket, the detail is fetched and the newest comment that is an `agent` comment, unread, with a body and a turn-ending kind is taken. A turn ends with `final` (with or without a `· model: …` suffix), a `context: … tokens` label, `cleanup`, `qa` or `restart`; an `error` comment ends a turn too but is never read, so its ticket is skipped. Tickets without such a comment are skipped. When no ticket qualifies the loop is in Waiting.

**Reading.** The reply is read under the transient audio focus, taken through `VoiceAudioSession.requestAudioFocus()` and without Bluetooth call mode, because the clips are media. The title clip (`{source: title, ticket_id}`) plays first and the reply clip (`{source: reply, ticket_id, comment_id}`) second; both are streamed by `ExoPlayer` through `OkHttpDataSource` on an OkHttp client that does not follow redirects, with the bearer header and with the player taking no audio focus of its own. The daemon sends each clip as `audio/mpeg` with no `Content-Length` and no `Range`, while Soniox is still producing it, so ExoPlayer plays it as a progressive stream of unknown length: the MP3 extractor reports the clip as unseekable and without a duration rather than seeking or reading to the end for one, and the load control starts the playback after 500 ms of audio, because the clips are low-bitrate speech and a rebuffer is acceptable. There is no download and no fallback: a download could not be told apart from one the daemon cut short, because a close-delimited body ends the same way at EOF. The reply's speech request starts with the title's when Reading begins rather than after the title has played, and the daemon keeps every chunk of a clip, so the reply is synthesised while the title is heard and the two clips follow each other without the gap a request made at the end of the title left; both requests are children of the reading job, so Next, Answer now, Skip and Mark done cancel the two together. The 20 seconds a clip has to make its first sound run from the speech request that creates it to the player starting, with one deadline over the creation and the start, so a daemon that stalls at either step has both cancelled and the mode ends rather than waiting silently. The reply's deadline runs from the moment its playback is due, after the title, over its already started request and the player's start, and a reply clip whose request fails before then fails the turn through the error path while the title may still be playing. After that the playback is judged by its progress: a position that does not move for 20 seconds is a failure, which covers a player that started without rendering as well as a stream that stopped arriving mid-clip. Next on a headset, or Answer now on the screen, stops the clips early, cancelling the request the stopped clip was reading as well as its player.

**The screen.** The view keeps the screen on for as long as the mode is not Idle, Waiting included, because the mode is a hands-free loop and the phone is not being touched while it waits. The flag lives on the view (`LocalView.keepScreenOn`), not on the window as chat mode's is, so it is cleared when the screen goes away as well as when the state returns to Idle. While the mode is not Idle the header adds the hint “Say 'skip this ticket' to move on, 'mark this ticket as done' when it is finished, or 'stop all tickets' to end.” Reading shows a full-width “Answer now”, which is the headset's Next with the same outcome: the clips stop, the reply counts as heard and is marked seen, and the loop goes on to Listening. Under it, on a second row that Reading and Listening both show, are “Skip ticket” and “Mark done”, half the width each. Each carries the ticket its row was showing, so a press that lands after the loop has moved on to another ticket does nothing, and a turn takes only the first of the two presses. “Skip ticket” is a spoken `skip this ticket`: nothing is posted and the loop goes back to Find. In Reading it stops the clips and still marks the reply seen, because a reply left unread would be the first one Find offered again. “Mark done” is a spoken `mark this ticket as done`: in Reading it stops the clips and marks the reply seen exactly as Skip does, and then the turn that owns the ticket posts its done action instead of listening and the loop goes to Find, so the mode cannot move on to another ticket while the request is in flight. It writes no comment, and a failed request ends the mode with the error message and tone that a failed answer gets. In Listening the turn is a job of its own, which either press cancels synchronously: the cancelled turn stops where it is and the recorder's turn ends as the spoken phrase ends it, with nothing to post, or with the ticket marked done once the cancelled turn has unwound. The cancellation covers the wait for a Bluetooth headset as well as the wait for a transcript, so a recorder and a start tone that the press arrived before do not start, and a result whose delivery is already queued, or that arrives later, resumes nothing because the turn's signal goes with it. Both claims only hold while there is something to stop: once the clips have ended and the seen marker is on its way, a press does nothing and the turn carries on to Listening. Answer now outside Reading does nothing, and after the clips have ended there is nothing left to cancel, so that press is a no-op too. The Conversation screen's Idle row shows “Start” and “Start Symphony” side by side, each half the width; “Start Symphony” routes to this screen and asks it to start the mode through the same permission request as its own Start button, because the mode has to run while this screen is showing. The request is a pending flag in the activity, like the Bluetooth voice command's, which this screen consumes once. If Symphony is not configured, the not-configured message appears here like any other failed start.

**The reply.** While the loop is on a ticket — Reading, Listening or Sending — the screen shows the agent comment being read as Markdown, with no label, in a scrollable area that takes the height the buttons and header leave. Nothing else of the ticket is shown: not its description, not the comments before the reply, and not the human comments or `error` comment that may follow it, so a reply is never read next to the text of an earlier turn. A callout's marker (`> [!QUESTION]`) is stripped before rendering, because the Markdown renderer has no alert syntax and would print it as text. The body is the text of the comment the reading step picked, so it costs no call of its own and cannot disagree with what is read. The area opens at the top of each new reply. Waiting clears the ticket's ID, title, reply body and its comment ID, and the last transcript, so between replies the screen shows only the state and, once an answer has been posted, the line naming the ticket it went to; an Idle after Stop or an error keeps them, reply included, as it keeps the error message.

**Seen and listening.** When the reply clip reaches the end of its stream, a `HEAD` to its address checks that the daemon still holds it: a synthesis that failed after some audio was sent ends the body early and removes the entry, so the 404 is what tells an incomplete reply from a heard one. A reply that answers 404 is a clip failure and is not marked seen; a reply that played, or that Next, Skip or Mark done stopped, is marked seen. The check runs inside the reading step, so Next, Skip or Mark done cancels it with the clips and takes the same path. The title clip is not checked, because nothing is marked seen from it. The loop listens through the same `VoiceAudioSession` chat mode uses: audio focus, foreground service, Bluetooth call mode, recorder and start tone, then stop tone, VAD and Soniox, exactly as in a chat turn. The difference is the Soniox context the session is built with, which holds for the whole run: it tells the model that the speaker answers a question about a software ticket or says one of the commands `skip this ticket`, `mark this ticket as done` and `stop all tickets`. The commands go in the context's `text` rather than in `terms`, which Soniox advises keeping for names and unusual words. They are phrases rather than single words because a short spoken “stop” over a Bluetooth headset in call mode was transcribed as “Let's start.” or as blank.

**The answer.** The transcript is lowercased with everything but letters and digits removed, so a spoken “Skip this ticket.” or “Stop all tickets!” reaches the same place as the bare phrase. `skip this ticket` (spoken, or pressed as Skip ticket on the screen) goes back to Find without posting; `mark this ticket as done` (spoken, or pressed as Mark done) posts `{"action": "done"}` to the ticket's `/api/v1/tickets/{id}/actions` endpoint under the waiting tone the answer gets, writes no comment, and goes back to Find once the daemon answers; `stop all tickets` ends the mode with the hangup tone; anything else, the single words “skip” and “stop” included, is posted as a comment with a fresh idempotency key, with the waiting tone playing during the request, and the loop goes back to Find. There is no read-back and no confirmation, and no fuzzy matching: a phrase that is not exactly one of the three commands is an answer.

**Waiting.** The recorder is off, Bluetooth call mode is withdrawn, the audio focus is abandoned so music apps resume, the media session is released so the buttons belong to them, and the foreground service stays up, because Android does not let an app without it open the microphone from the background. The header says “Sent to <ticket ID> · <n> min ago”, or “just now” under a minute, for the last answer posted in this run; the line ages while Waiting is on screen, refreshing every 30 seconds, and Start clears it with the rest of the run's state. The queue is polled every 3 seconds. A reply that arrives while waiting is read; if another app holds the audio at that point (a phone call, above all) the loop stays in Waiting and tries again on the next poll instead of ending, while a refusal on the first Reading right after Start ends the mode with the usual error.

**Media buttons.** `ConversationMediaSession` exists while the mode is reading, listening or sending — not in Waiting or Idle. Play, Pause, Play/Pause and Previous stop the mode like the Stop button; Next stops the clips of the Reading and carries on to Listening, marking the reply seen because it counts as heard, exactly as Answer now on the screen does.

**Failures.** Any network error, clip failure, recognizer error, audio focus loss or headset removal ends the mode through the error path chat mode uses: the message is shown, the error tone plays (with call mode still up for it), and the mode returns to Idle, releasing the recorder, the focus, the service and the objects of the run. There is no retry. The HTTP calls time out after 30 seconds and are cancelled with the run they belong to, and redirects are not followed, so the token cannot be carried to another host; a dead daemon ends the mode rather than holding it. Stop cancels an ending that is still playing its tone and releases that run at once, so the shared foreground service cannot be stopped under a later mode.

**Service notification.** `ConversationService` takes its notification text from the starting intent, so chat mode still says “Conversation active” while voice mode says “Waiting for replies”. `VoiceAudioSession.startForegroundService()` starts the service once per session: voice mode starts it from Start, while the screen is in front, and the calls `enterListening()` makes later are skipped, because a second start from the background would be refused by Android 12.

---

## Conventions

- **Formatting/linting:** No linter or formatter config found (no `.editorconfig`, no `detekt`, no `ktlint`). `gradle.properties` sets `kotlin.code.style=official`. No pre-commit hooks.
- **Type checking:** Kotlin's own compiler; no additional static analysis tool configured.
- **Testing:** No test sources or test dependencies found (no `test/` or `androidTest/` directories, no JUnit/Espresso in the version catalog).
- **Documentation:** `README.md` at repo root; `ARCHITECTURE.md` (this file); no changelog.

---

## Linting and testing commands

No linter, formatter, or test runner is configured. The only available commands are:

```sh
./gradlew assembleDebug   # build a debug APK
./gradlew installDebug    # build and install on a connected device
```

(from `gradlew` at repo root, documented in `README.md`)

---

## Project structure hotspots

```
app/build.gradle.kts              — all dependencies and Android config
gradle/libs.versions.toml         — version catalog (single source of truth for versions)
app/src/main/AndroidManifest.xml  — permissions (RECORD_AUDIO, INTERNET, FOREGROUND_SERVICE_MICROPHONE) and service declaration
app/src/main/java/com/stavros/graham/
  MainActivity.kt                 — entry point; Compose host; ModalNavigationDrawer routing across 5 destinations
  ConversationViewModel.kt        — owns the state machine (Idle→Listening→Sending→Speaking) and message list
  ConversationScreen.kt           — main UI; drives the voice audio session and SonioxTts via LaunchedEffect(state)
  ConversationState.kt            — enum: Idle, Listening, Sending, Speaking
  SymphonyViewModel.kt            — owns the Symphony voice loop and its state (Idle, Reading, Listening, Sending, Waiting)
  SymphonyScreen.kt               — the Symphony voice mode screen: ticket, the reply being read, state, transcript, hint, Answer now/Skip ticket/Mark done, Start/Stop
  SymphonyState.kt                — enum: Idle, Reading, Listening, Sending, Waiting
  ChatMessage.kt                  — data class: id, text, isUser, isItalic
  ChatClient.kt                   — OkHttp POST to configurable server; basic-auth parsing; JSON body templating
  MarkdownUtils.kt                — strips Markdown before TTS, and GitHub callout markers before the Symphony reply is rendered
  MarkdownText.kt                 — the one Markdown composable of the app, shared by the chat bubbles and the Symphony reply
  SymphonyClient.kt               — Symphony agent API at /api/v1: tickets, comments, seen marker, speech clips; models of a ticket and its comments
  ClipPlayer.kt                   — plays a Symphony speech clip as a progressive ExoPlayer stream with the bearer header
  Settings.kt                     — SharedPreferences wrapper: serverUrl, bodyTemplate, sonioxApiKey, sonioxRegion, sonioxVoice, ttsSpeed (0.7–1.3, clamped when read), tonesEnabled, symphonyBaseUrl, symphonyApiToken
  SpeechRecognizer.kt             — Silero VAD end-of-speech detection; AudioRecord loop streamed to Soniox; asset-to-disk copy
  SonioxStream.kt                 — one Soniox WebSocket per listening session: audio streaming, finalize, failure reporting
  SonioxCredentials.kt            — reads and checks the Soniox key and region settings; regional host of a Soniox service
  SonioxTts.kt                    — Soniox speech synthesis over a WebSocket; AudioTrack streaming playback
  TonePlayer.kt                   — start, stop and hangup tones; picks the audio usage for Bluetooth call mode
  BluetoothScoManager.kt          — requests and withdraws Bluetooth call mode; waits for the SCO link
  VoiceAudioSession.kt            — audio focus, Bluetooth call mode, the recorder and the foreground service of a voice session; owns the order the steps run in
  ConversationService.kt          — foreground service (FOREGROUND_SERVICE_TYPE_MICROPHONE) to keep mic alive in background; notification text comes per voice mode
  SettingsScreen.kt               — settings UI: server URL, body template, Soniox API key, Soniox region, Soniox voice, Symphony base URL and API token, TTS speed slider, tones toggle
  InfoScreens.kt                  — AboutScreen and ModelStatusScreen (filesystem checks for model files)
  WaveformIndicator.kt            — animated bar waveform driven by RMS level during Listening state
app/src/main/assets/silero-vad/
                                   — Silero VAD model (not in git, downloaded by script)
app/libs/sherpa-onnx-1.12.32.aar  — local ONNX runtime AAR (not from Maven; downloaded by download-models.sh)
download-models.sh                — downloads the Silero VAD model and the sherpa-onnx AAR before first build
```

---

## Do and don't patterns

### Do

- **State machine via `StateFlow`.** All conversation state is a single `MutableStateFlow<ConversationState>` in `ConversationViewModel`; the UI and audio subsystems react to it via `collectAsState()` and `LaunchedEffect(state)`. (`ConversationViewModel.kt`, `ConversationScreen.kt`)
- **Coroutines for all async work.** HTTP calls and speech playback run on `Dispatchers.IO` via `withContext`; recording runs on a `SupervisorJob`-backed `CoroutineScope(Dispatchers.IO)`. (`ChatClient.kt`, `SonioxTts.kt`)
- **`CancellationException` re-throw.** Every `catch (exception: Exception)` block that is not specifically scoped to a non-coroutine context explicitly re-throws `CancellationException`. (`ConversationViewModel.kt:46`, `ConversationScreen.kt:197,240`)
- **Sentinel file for asset copy.** A `.copy_complete` marker prevents silently using a partially-copied model directory after a crash; the directory is deleted and re-copied if the sentinel is absent. (`ModelAssets.kt:ensureOnDisk`, called by `SpeechRecognizer`)
- **Basic auth parsed from URL.** `ChatClient.parseBasicAuth()` strips `user:pass@` from the server URL and converts it to an `Authorization: Basic …` header rather than storing credentials separately. (`ChatClient.kt:70-84`)
- **`SupervisorJob` for the recording scope.** A failed recording coroutine does not cancel the enclosing scope, so a subsequent `startListening()` call can launch a new coroutine. (`SpeechRecognizer.kt:48`)
- **`currentCoroutineContext().ensureActive()` in the audio write loop.** Playback can be cancelled cooperatively mid-stream without waiting for the full buffer to drain. (`SonioxTts.kt`)

### Don't

- **No broad exception swallowing.** The one `catch (_: Exception)` in `ChatClient` is scoped only to JSON parsing fallback (returns raw body instead of crashing). (`ChatClient.kt:49`)
- **No platform STT.** STT does not use Android's `SpeechRecognizer` service; speech is transcribed by Soniox over a WebSocket and speech boundaries are detected on-device via sherpa-onnx. (no `android.speech` import anywhere)
- **No dependency injection framework.** Objects are constructed directly; no Hilt, Koin, or Dagger.
- **No navigation library.** Screen routing is a `var currentDestination: NavigationDestination` state variable in `MainActivity`, switched by a `ModalNavigationDrawer`. (`MainActivity.kt:58,119-131`)
- **No Android `Dialog` widgets.** There are no `AlertDialog`, `BottomSheetDialog`, or similar modal overlays anywhere in the codebase.

---

## Open questions

1. **No tests exist.** It is unclear whether tests are planned or intentionally omitted. Any new logic has no test harness to validate against.
2. **Release signing.** `app/build.gradle.kts` has no `signingConfig` for the release build type. How release APKs/AABs are signed is not captured in the repo.
3. **Chat server protocol.** The server URL and JSON body template are user-configurable at runtime. The expected server-side API shape (beyond returning `{"response": "..."}` or plain text) is not documented in the repo. The default template sends `{"message": "...", "source": "graham", "sender": "stavros"}`.
4. **Conversation history.** `ChatClient.sendMessage()` sends only the current transcript — no prior messages. Whether the server maintains session state is unknown and not handled client-side.
