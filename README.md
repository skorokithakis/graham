# Graham

Graham turns your Android phone into a fast voice interface for whatever
backend you want to talk to. You speak naturally, Graham streams your words
to Soniox for transcription, sends the transcript to your server, and answers
out loud with Piper TTS on the phone. Only the chat request and the audio for
transcription leave the device.

<img src="misc/screenshot.png" alt="Graham conversation screenshot" width="300">

## Why Graham

Graham is built for people who want the convenience of a voice assistant without
giving up control over where their data goes.

- **Feels conversational, not push-to-talk clunky**: speech detection listens
  for when you are done, sends the turn automatically, speaks the reply, and
  drops straight back into listening for the next one.
- **Keeps replies on your phone**: speech detection and text-to-speech run
  on-device. Speech recognition is done by Soniox, so your speech is sent to
  Soniox for transcription.
- **Fits your backend instead of forcing theirs**: point Graham at any HTTP
  endpoint, shape the request body with a template, and even use URL-embedded
  basic auth when needed.
- **Made for real use, not just demos**: it can keep a conversation alive while
  you switch apps, pauses other media while talking, and resumes playback when
  you are done.
- **Actually pleasant to use**: live waveform feedback, adjustable TTS speed,
  optional tones, Markdown-rendered replies, and built-in model status screens
  make it feel polished instead of experimental.

## How it works

1. Press **Start** to begin a conversation.
2. Speak naturally. Silero VAD detects when you stop talking.
3. Your speech is transcribed by Soniox's real-time `stt-rt-v6` model over a
   WebSocket. The audio is streamed while you speak, so the transcript is ready
   shortly after you stop talking.
4. The transcript is POSTed to your configured server URL.
5. The server's response is spoken back with Piper TTS.
6. The app listens again automatically for your next turn.
7. Press **Stop** to end the conversation.

Replies can be plain text or JSON with a `response` field. Bot responses are
rendered with Markdown in the conversation view, then spoken back as natural
speech.

The app pauses other media when a conversation starts and resumes it when you
stop. A foreground service keeps the microphone active if you switch to another
app mid-conversation.

## Setup

### Model files

Model files are not included in the repository. Run the download script before
building:

```sh
./download-models.sh
```

This downloads Silero VAD, Piper TTS, and the sherpa-onnx AAR.

### Configuration

In the app, open the drawer and tap **Settings** to configure:

- **Server URL**: The HTTP endpoint that receives transcripts.
- **Body template**: The JSON body sent to the server. Use `$transcript` as a
  placeholder for the transcribed text.
- **Soniox API key**: The key used to transcribe speech. Speech recognition
  needs the network, so listening does not start without a key.
- **Soniox region**: The region your Soniox key belongs to (`eu` by default;
  `us` or an empty value uses Soniox's default endpoint). It has to be a
  single name made of letters, digits and hyphens.
- **TTS speed**: Tune the speaking rate to feel more natural for your use case.
- **Tones**: Enable or disable the app's audio cues.

The server should return a JSON object with a `response` field, or plain text.

There are also built-in **About** and **Model status** screens so you can verify
the speech detection and TTS assets are installed correctly.

### Building

```sh
./gradlew assembleDebug
./gradlew installDebug
```

## Stack

- Kotlin, Jetpack Compose, Material 3
- sherpa-onnx for TTS (Piper) and for running Silero VAD on-device
- Soniox real-time speech-to-text over a WebSocket
- OkHttp for the chat backend and the Soniox connection
