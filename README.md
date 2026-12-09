# Graham

Graham turns your Android phone into a fast voice interface for whatever
backend you want to talk to. You speak naturally, Graham streams your words
to Soniox for transcription, sends the transcript to your server, and answers
out loud with Soniox speech synthesis. Only the chat request, the audio for
transcription and the text of the replies leave the device.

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
- **Fits your backend instead of forcing theirs**: point Graham at any HTTP
  endpoint, shape the request body with a template, and even use URL-embedded
  basic auth when needed.
- **Made for real use, not just demos**: it can keep a conversation alive while
  you switch apps, pauses other media while talking and resumes it when you are
  done, and ends the conversation when a phone call comes in or the headset
  disconnects.
- **Actually pleasant to use**: live waveform feedback, adjustable TTS speed,
  optional tones that mark each turn and pulse while the server works,
  Markdown-rendered replies, and built-in model status screens make it feel
  polished instead of experimental.

## How it works

1. Press **Start** to begin a conversation.
2. Speak naturally. Silero VAD detects when you stop talking.
3. Your speech is transcribed by Soniox's real-time `stt-rt-v6` model over a
   WebSocket. The audio is streamed while you speak, so the transcript is ready
   shortly after you stop talking.
4. The transcript is POSTed to your configured server URL.
5. The server's response is spoken back by Soniox. The connection to Soniox is
   opened while the server is thinking, so the reply is heard as soon as it
   arrives.
6. The app listens again automatically for your next turn.
7. Press **Stop** to end the conversation.

Replies can be plain text or JSON with a `response` field. Bot responses are
rendered with Markdown in the conversation view, then spoken back as natural
speech.

The app pauses other media when a conversation starts and resumes it when you
stop. If another app takes the audio, or the audio is already in use when you
start, the conversation ends with a message and an error tone. A headset that
disconnects mid-conversation also ends it and stops the reply, so the reply
does not continue on the phone's loudspeaker. A failure of the speech services
or of your server is shown as a message and marked with the same error tone. A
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

- **Server URL**: The HTTP endpoint that receives transcripts.
- **Body template**: The JSON body sent to the server. Use `$transcript` as a
  placeholder for the transcribed text.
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

The server should return a JSON object with a `response` field, or plain text.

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
- OkHttp for the chat backend and the Soniox connections
