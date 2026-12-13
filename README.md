# Graham

Graham turns your Android phone into a fast voice interface for your Stavrobot
bot. You speak naturally, Graham streams your words to Soniox for
transcription, sends the transcript to the bot, and answers out loud with
Soniox speech synthesis. Only the chat request, the audio for transcription and
the text of the replies leave the device.

<img src="misc/screenshot.png" alt="Graham conversation screenshot" width="300">

## Why Graham

Graham is built for people who want the convenience of a voice assistant without
giving up control over where their data goes.

- **Feels conversational, not push-to-talk clunky**: speech detection listens
  for when you are done, sends the turn automatically, speaks the reply, and
  drops straight back into listening for the next one.
- **Keeps speech detection on your phone**: the detection of when you stop
talking runs on-device. Speech recognition and speech synthesis are done by
  Soniox, so your speech and the text of the replies are sent to Soniox.
- **Talks to your bot, not a fixed assistant**: Graham uses Stavrobot's
  OpenAI-compatible Chat Completions endpoint, so the bot keeps the conversation
  and decides how to answer, and can run tools on the phone when it needs to.
- **Made for real use, not just demos**: it can keep a conversation alive while
  you switch apps, pauses other media while talking and resumes it when you are
  done, and ends the conversation when a phone call comes in or the headset
  disconnects.
- **Actually pleasant to use**: live waveform feedback, adjustable TTS speed,
  optional tones that mark each turn and pulse while the bot works,
  Markdown-rendered replies, and built-in model status screens make it feel
  polished instead of experimental.

## How it works

1. Press **Start** to begin a conversation.
2. Speak naturally. Silero VAD detects when you stop talking.
3. Your speech is transcribed by Soniox's real-time `stt-rt-v6` model over a
   WebSocket. The audio is streamed while you speak, so the transcript is ready
   shortly after you stop talking.
4. The transcript is sent to your Stavrobot bot's Chat Completions endpoint.
   Each turn carries only your words; the bot keeps the conversation's history.
5. If the bot calls a tool the app offers, the app runs it on the phone and sends
   the result back, and the bot carries on until it answers. Its reply is spoken
   by Soniox. The connection to Soniox is opened while the bot is thinking, so
   the reply is heard as soon as it arrives.
6. The app listens again automatically for your next turn.
7. Press **Stop** to end the conversation.

Bot responses are rendered with Markdown in the conversation view, then spoken
back as natural speech. Text the bot sends together with a tool call is shown
but not spoken; only its final reply is. The bot can call tools the app offers:
`hang_up` and `call_number` end the conversation, the second after dialling;
`call_contact` dials a contact by name once the bot's reply has been spoken,
asking first if the contact is not in the whitelist in Settings; `get_location`
reads the phone's position; `set_timer` and `set_alarm` set the clock app's timer
and alarm; `set_tones` and `set_speech_speed` change this app's own settings.
Start asks for the microphone, location, phone and contacts permissions
together; only the microphone is required, and a tool whose permission is denied
tells the bot so.

The app pauses other media when a conversation starts and resumes it when you
stop. If another app takes the audio, or the audio is already in use when you
start, the conversation ends with a message and an error tone. A headset that
disconnects mid-conversation also ends it and stops the reply, so the reply
does not continue on the phone's loudspeaker. A failure of the speech services
or of your bot is shown as a message and marked with the same error tone. A
foreground service keeps the microphone active if you switch to another app
mid-conversation.

## Setup

### Model files

Model files are not included in the repository. Run the download script before
building:

```sh
./download-models.sh
```

This downloads Silero VAD and the sherpa-onnx AAR.

### Configuration

In the app, open the drawer and tap **Settings** to configure:

- **Stavrobot base URL**: The bot's public address (for example
  `https://bot.example.com`). The app adds `/v1/chat/completions` to it.
- **API token**: The token the bot accepts, sent with each request as a bearer
  token.
- **Soniox API key**: The key used to transcribe speech. Speech recognition
  needs the network, so listening does not start without a key.
- **Soniox region**: The region your Soniox key belongs to (`eu` by default;
  `us` or an empty value uses Soniox's default endpoint). It has to be a
  single name made of letters, digits and hyphens. It is used for both
  speech recognition and speech synthesis.
- **Soniox voice**: The name of the Soniox voice that speaks the replies
  (`Sebastian` by default).
- **TTS speed**: The speaking rate, from 0.7 to 1.3.
- **Tones**: Enable or disable the app's audio cues.
- **Contacts that are called without asking**: One contact display name per
  line; `call_contact` calls these at once and asks before calling any other
  contact.

There are also built-in **About** and **Model status** screens so you can verify
the speech detection assets are installed correctly.

### Building

```sh
./gradlew assembleDebug
./gradlew installDebug
```

## Stack

- Kotlin, Jetpack Compose, Material 3
- sherpa-onnx for running Silero VAD on-device
- Soniox real-time speech-to-text and text-to-speech over WebSockets
- OkHttp for the bot's Chat Completions calls and the Soniox connections
