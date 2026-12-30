# Graham

Graham turns your Android phone into a voice interface for Colloquy and
Symphony. Colloquy handles the turn timing, speech recognition, synthesis and
steering on its server, while Graham streams the microphone to it and plays the
replies. A separate Symphony voice mode reads tickets and posts answers using a
Symphony daemon and Soniox speech recognition.

<img src="misc/screenshot.png" alt="Graham conversation screenshot" width="300">

## Why Graham

- **Hands-free conversation**: Colloquy decides when a turn starts and ends, and
  Graham lowers the reply volume while you are speaking so the server can decide
  whether to cancel it.
- **Phone tools stay local**: the assistant can set timers and alarms, read
  location, call numbers and contacts, open Maps, control music, switch to
  Symphony voice and manage Symphony tickets, all from the same conversation.
- **Separate Symphony voice mode**: a dedicated screen listens for replies to
  Symphony tickets, plays the title and reply clips, and sends your answer with
  a short hold so a misrecognised answer can be cancelled.
- **Speech detection on the phone**: Silero VAD runs on-device for speech
  boundaries in both modes. Colloquy handles recognition and synthesis for the
  main conversation; Symphony voice transcribes with Soniox directly.
- **Pauses other media**: Graham takes transient audio focus while it speaks,
  resumes music when the conversation ends, and stops when another app takes the
  audio or a headset disconnects.

## How it works

Colloquy does the remote work: turn timing, speech recognition, synthesis and
steering run on its server. Graham streams audio only when microphone
permission is granted and after `session.ready`, plays replies, runs phone tools
locally, and sends typed input at any time after `session.ready`, including
while Colloquy is working on a reply.

1. Press **Start** to connect a Colloquy session. If microphone permission is
   denied, **Start** opens a manual typed-only session instead: no recorder is
   created and no microphone foreground service starts, but replies still play
   and typing works. Headset voice activation still requires microphone
   permission and does not open a typed-only session.
2. Speak naturally. The microphone streams 16 kHz mono PCM audio to the Colloquy
   server over a WebSocket at `/session`, authenticated with the Colloquy token
   in the `Authorization` header. On-device Silero VAD detects speech and
   lowers the volume of any reply that is playing before reporting
   `speech.started`, leaving the server to decide whether to cancel it.
3. Colloquy returns the recognised transcript, decides when a turn is submitted
   and streams reply text and 24 kHz speech segments back as they are produced.
4. If the assistant calls a tool, Graham runs it on the phone once, returns the
   result, and the conversation continues. Tool data is never shown in the
   conversation view.
5. Type in the **Message** field to send text instead of speech. The text is
   always ordinary `input.text` sent to Colloquy, including `/stop`. Graham does
   not treat `/stop` as a local command or control message; it is ordinary
   typed text like any other message. Only **Stop** ends the session.
6. Press **Stop** to end the session and release the microphone, audio focus and
   Bluetooth call mode, and stop the foreground service if one was started.
   Replies are not saved for replay.

Symphony voice is independent of Colloquy. Press **Start Symphony** or open the
Symphony screen from the drawer. It polls the Symphony daemon for tickets in
Needs Input with an unread reply, plays the ticket title and reply clips through
ExoPlayer, then listens for an answer with Soniox. Saying
`skip this ticket`, `mark this ticket as done` or `stop all tickets` controls the
queue; answers and the done command are held for 3 seconds with a Cancel button
before they are sent. The screen stays on while the mode runs.

## Tools

The Colloquy session declares the phone tools (`hang_up`, `set_speech_speed`,
`set_tones`, `get_location`, `rank_by_distance`, `set_timer`, `set_alarm`, `call_number`,
`call_contact`, `navigate_to`, `resume_music`, `play_song` and `start_symphony`),
`get_current_time`, the six `symphony_` ticket tools and, when configured, the
home tools.

`call_contact` sends only a contact name. A contact in **Contacts that are
called without asking** is dialled at once; any other contact waits for the
in-app confirmation dialog showing the name, number type and number. The
Symphony ticket tools never say ticket IDs aloud; before creating a ticket,
adding a comment or starting a ticket, the model must read the details back and
wait for a spoken yes. `done` and `park` require an explicit user request.

Tool requests are not retried automatically. Home commands, Spotify lookups and
Symphony API calls each make one request and report a failure instead of
repeating a side effect.

### Home tools

When both **Home command catalogue** and **Home command URL** are set in
Settings and the catalogue parses, the session also offers up to seven home
tools. The catalogue is the home automation server's `/api/commands` JSON; only
its recognised forms are offered, and a form or room it leaves out is absent
from the tools. Each call is checked against the catalogue before it is sent as
one POST to the URL with a `command` query parameter and an empty body. A 2xx
response only means the command was sent, not that it ran. A blank URL or a
catalogue that does not parse leaves all home tools off and the conversation
still starts.

| Tool | Arguments | Command |
| --- | --- | --- |
| `set_lights` | `room`: available rooms, `all` when all lights are available, or `living room ceiling`; `state`: `on`, `off` | `<room> light <state>`, `all lights <state>`, or `living room ceiling <state>` |
| `set_light_brightness` | `room`: available dimmable rooms or `living room ceiling`; `percent`: integer from the catalogue range | `<room> light brightness <percent>` or `living room ceiling brightness <percent>` |
| `set_light_color` | `room`: available colour rooms or `living room ceiling`; `color`: six hex digits | `<room> light color <color>` or `living room ceiling color <color>` |
| `set_device` | `action`: available device action, such as `tv off`, `printer on` or `vacuum start` | the chosen action |
| `set_automation` | `room`: available automation rooms or `all` when global automation is available; `state`: `on`, `off` | `<room> automation <state>` or `automation <state>` |
| `wake_computer` | none | `computer wake` |
| `open_building_door` | none | `building door open` |

`living room` is the small lamp and `living room ceiling` is the separate
ceiling light. `set_automation` with room `all` leaves the middle bathroom
alone. Printer off is never offered or accepted, because the home automation
server needs two off commands within 15 seconds to shut the printer down, and
the removed bedroom projector is not exposed. `open_building_door` is the only
command offered outside the catalogue, and only while the catalogue is
available. There is no goodnight tool.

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

- **Colloquy server address**: the server's `https` or `wss` origin without a
  path (for example `https://colloquy.example`). The app adds `/session`.
- **Colloquy token**: the private shared token, sent in the WebSocket
  `Authorization` header. It must be 32 to 1024 printable ASCII characters.
- **Soniox API key** and **Soniox region**: used by Symphony voice mode to
  transcribe speech. The region defaults to `eu`; `us` or an empty value uses
  the default endpoint, and any other value must be a single hostname label of
  lowercase letters, digits and hyphens.
- **Symphony base URL** and **Symphony API token**: the daemon's address and
  token; the app adds `/api/v1`.
- **Home command catalogue**: the `/api/commands` JSON. Settings shows how many
  command forms were recognised, or why the text was rejected.
- **Home command URL**: the secret URL that home tools POST commands to.
- **Spotify client ID** and **client secret**: used by `play_song` for a
  client-credentials search.
- **Contacts that are called without asking**: one contact display name per
  line; `call_contact` dials these at once and asks before calling any other
  contact.
- **Speech speed**: the speaking rate, from 0.7 to 1.3, applied to Colloquy
  reply playback.
- **Enable tones**: enable or disable the app's audio cues.

Settings from earlier versions for the removed modes are deleted on startup.

There are also built-in **About** and **Model status** screens so you can verify
the speech detection assets are installed correctly.

### Building

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
./gradlew installDebug
```

## Stack

- Kotlin, Jetpack Compose, Material 3
- sherpa-onnx for running Silero VAD on-device
- Colloquy WebSocket session for conversation, recognition and synthesis
- Soniox real-time speech-to-text over a WebSocket for Symphony voice
- Symphony HTTP API and Media3 ExoPlayer for speech clips
- Java-WebSocket 1.6.1 for the Colloquy session, OkHttp for HTTP and the Soniox WebSocket
- Multiplatform Markdown renderer for reply text
