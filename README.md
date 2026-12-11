# SmartHome v9 — Ultron Main App + Receiver App with WebRTC calling

Carrier phone calls are gone. Calls now run over the internet (Wi-Fi or SIM mobile data) with
WebRTC: voice both ways plus a data channel for commands. SMS messaging is unchanged.

## Modules
| Module | What it is |
|---|---|
| `:app` | **Main App** (Ultron assistant). New: Calls screen (phonebook + "my number"), voice/text "call <name>", receives call-backs from paired receivers and runs their commands. |
| `:receiver` | **Receiver App**. Gets a unique 7-digit number on first launch, shows it big with Copy/Share, pairs with ONE Main App number, no contacts, executes commands. |
| `:callcore` | Shared Android library: `UniqueIdManager`, `SignalingClient`, `WebRtcCallManager`, `CallController`, services, notifications, premium call screens, call network (STUN/TURN) screen. |

Key classes: `callcore/.../UniqueIdManager.kt`, `SignalingClient.kt`, `WebRtcCallManager.kt`, `CallController.kt`,
`CallServices.kt`, `CallSettings.kt`, `ui/CallScreens.kt`; `app/.../MainAppContactsRepository.kt` (+ `ContactMatcher`),
`ContactsActivity.kt`, `MainCallHost.kt`, `PhoneComms.call()`; `receiver/.../ReceiverCore.kt`, `ReceiverHomeActivity.kt`.

## Firebase setup (once)
1. https://console.firebase.google.com → Add project.
2. **Build → Realtime Database → Create database** (any region, start in *locked mode*).
3. **Rules** tab → paste `firebase/database.rules.json` → Publish.
4. **Build → Authentication → Get started → Sign-in method → Anonymous → Enable.**
5. Project settings → **Add app → Android** twice: package `com.amirjon.smarthome` and `com.amirjon.smarthome.receiver`.
6. Download **google-services.json** (after step 2 and 5, so it contains the database URL and both apps).
7. GitHub repo → Settings → Secrets and variables → Actions → **New repository secret**
   `GOOGLE_SERVICES_JSON` = output of `base64 -w0 google-services.json` (macOS: `base64 -i google-services.json`).
   The workflow writes it to `app/` and `receiver/` before building. Never commit the file.

Without the secret both APKs still build; the apps then show "Firebase is not configured" and calling is disabled.

## Pairing
1. Install the Receiver on the home phone → open it → it creates its number (e.g. `739 1042`).
2. In the Main App tap the green phone icon (top bar) → **Add receiver** → name "Living Room", number `7391042`.
3. Copy the Main App's own number from the top of the Calls screen → enter it in the Receiver under **Paired Main App** → Save.
4. Say or type **"call Living Room"** (assistant, or the mic in Calls), or tap the contact.
   "call Living Room and say dinner is ready" speaks the message on the receiver once connected.

## Commands over the call (data channel)
- Main → Receiver: `say <text>`, `battery`, `status`, `time`, `volume up|down|50`, `ring` (find phone), `stop`, `ping`.
- Receiver → Main: `light on/off`, `fan on/off`, `temperature`, `good night`/`I'm leaving`/`I'm home`/`fresh air`, `say <text>` (SinricPro).
- Gas danger (Settings → Home alerts): the Main App internet-calls the chosen phonebook contact and the receiver speaks the warning at full volume.

## TURN (mobile data / CGNAT)
STUN (Google + Cloudflare) is preset. Many SIM data networks need a TURN relay: open **Calls → ⚙ (Call network)** on
BOTH phones and enter the same TURN server, e.g.
```
turn:YOUR_HOST:3478?transport=udp
turn:YOUR_HOST:3478?transport=tcp
turns:YOUR_HOST:5349
```
plus username/password. Options: your own coturn on a VPS (`use-auth-secret` or static user), or a hosted service
(Metered.ca free tier, Twilio NTS, Xirsys, Cloudflare Calls TURN). Use **Test connection**: it reports whether a
STUN address and a TURN relay were found. "Relay only" forces all audio through TURN.

## Android version notes (minSdk 25 → targetSdk 34)
- Microphone runtime permission (all), notification permission (13+), notification channels (8+).
- Call service = foreground service type `microphone` (11+, `FOREGROUND_SERVICE_MICROPHONE` on 14+).
- Background listener = foreground service type `specialUse` (14+) with a low-priority "Ready for calls" notification; restarts after reboot. Can be turned off in Call network.
- Incoming calls: full-screen intent + CallStyle notification; Android 14+ users may need to allow "full-screen notifications" (banner in the app links to it). Battery optimisation exemption is recommended for unattended receivers.
- Android 14+ does not allow starting the microphone from the background: auto-answer and the gas-alarm call work while the screen is locked/off via the full-screen screen, but if Android refuses, the command/alert still goes over the data channel and a notification is shown.

## Removed (carrier calling)
`CallSpeaker.kt`, `CallListen.kt`, `CallOverlay.kt`, the carrier path in `PhoneComms.call()` and `GasCaller.kt`,
permissions `CALL_PHONE`, `ANSWER_PHONE_CALLS`, `READ_PHONE_STATE`, `SYSTEM_ALERT_WINDOW`, the `tel:` dial query,
and the Settings rows "Show Ultron's face during calls", "Wait for hello", "Seconds to wait before speaking".
Kept: SMS messaging (`send_sms`, `READ_CONTACTS`, `SEND_SMS`, `smsto:` query).

## Build
GitHub Actions (`.github/workflows/build.yml`) builds `app-debug.apk` and `receiver-debug.apk` and runs unit tests.
Locally: JDK 17 + Gradle 8.9: `gradle :app:assembleDebug :receiver:assembleDebug`.
Release builds use R8 with `app/proguard-rules.pro`, `receiver/proguard-rules.pro` and `callcore/consumer-rules.pro`.

---

# Previous builds

# Ultron (SmartHome V8, build 15)

Voice and text AI assistant for Android (Kotlin, minSdk 25). Gemini is the brain; SinricPro runs the home; YouTube plays inside the app.

## What you need to enter (nothing is hard-coded)
| Where | What | Needed for |
|---|---|---|
| Settings | Gemini API key | Everything AI, voice input, web search |
| Settings | SinricPro API key | Light, ventilation, sensors |
| Home tab | 4 Device IDs: light, ventilation, DHT11, gas | Switches and gauges |
| Settings (optional) | YouTube Data API key | In-app YouTube search. If empty, the Gemini key is used, and "YouTube Data API v3" must be enabled for it in Google Cloud |
| Settings (optional) | Claude key | Fallback only when Gemini is unreachable |

## Ultron and memory
The assistant is called **Ultron** and knows your name (**Amirjon**) as built-in facts. Say "remember that ..." (or "eslab qol ...", "запомни ...") and it saves the fact; "forget ..." deletes it. Memories are listed, added and deleted under Settings > Memory. Stored only on the phone, capped at 60 facts, and passwords/keys are refused. It never saves on its own.

## Screens
- **Assistant**: animated AI face (idle, listening, thinking, speaking, executing, error, muted; emotions happy, excited, curious, sad, surprised, thinking, alert), chat, YouTube player, mic, text box.
- **Home**: Light and Ventilation switches, temperature, humidity and gas gauges, gas warning banner, Device ID setup with "Save and test".
- **Settings**, **History**.

## Permissions (asked only when needed)
Microphone; notifications (radio playback, Android 13+); Bluetooth connect (Android 12+); Modify system settings (brightness), Do Not Disturb access: both opened in system settings on request. Android blocks direct Wi-Fi/Bluetooth toggling on newer versions; the assistant then opens the settings panel and says so.

## Not included
Flashlight control was removed on request.

## Build
Open in Android Studio (JDK 17) or push to GitHub (workflow in `.github/workflows`). Debug APK: Build > Build APK(s), or the GitHub workflow. Unit tests: Gradle `test` task. (No Gradle wrapper is included in this zip.)

## What is new in this build (v11)

- **No more "model not found" for voice.** The app keeps an ordered list of Gemini models (`ModelChain`), skips any model Google reports as missing, remembers the one that works, and falls back to the `-latest` aliases. Voice now uses the phone's speech recognizer by default (about 1 second, no AI model involved) and only uses Gemini audio for Uzbek or as a silent fallback. Settings has a switch for each.
- **No raw errors.** `GeminiException`, `Assistant.friendlyAiError`, `MainActivity.addError` and `ToolLabels` turn every failure into a short calm sentence. Technical text (HTTP codes, exceptions) never reaches the screen.
- **Instant commands.** "turn on the light", "fan off", "temperature?", "pause", "next", "play <song>", "open wifi settings", "remember ..." run locally in milliseconds (English, Russian, Uzbek), with the AI used for everything else (`LocalCommands`). The AI is also asked not to "think" (thinking budget 0 / minimal).
- **Live tool activity.** Under the conversation, each tool shows a line while it runs and when it ends: "Searching the web...", "Opening YouTube...", "Phone setting: wifi...", then done or "could not ...".
- **Gas level.** `SensorParser` reads gas from many key styles (gas, ppm, MQ, AQI, Air Quality pm2_5/pm10, nested payloads, Temperature-type registrations) and from live events. Home setup has an optional "Gas value name" box if your sensor uses an unusual name; "Save and test" lists the fields your sensor actually reports and the last live event.
- **Structure.** Back end: `SinricClient`, `SensorParser`, `HomeRepository`, `GeminiClient`, `ModelChain`, `Assistant`, `LocalCommands`, `ToolRegistry`. Front end: `MainActivity`, `HomePanel` (draws only), `ChatAdapter`, `FaceView`, `GaugeView`.
- **Colours.** New indigo / violet / cyan theme with a colour per device card.

### Honest status
Pure logic is unit-tested (85 tests: parsing, gas levels, model chain, commands, memory, tool labels). The Android code, the YouTube player, live Gemini and live SinricPro were **not** compiled or run in the environment that produced this zip; the first GitHub build is the first real compile. If it reports an error, send it back and it will be fixed.

## What is new in build 12

- **Gas history chart** on the Home tab (1 h / 6 h / 24 h, with the warning and danger lines, min / avg / max). Readings are stored privately on the phone, also by the background monitor.
- **Scenes:** Good night, Leaving, I am home, Fresh air. Tap a button or say "good night", "I'm leaving", "I'm home", "fresh air".
- **Wake word:** turn it on in Settings, then say "Ultron" (or "Ultron, turn on the light") while the app is open. It listens through the phone's speech recognizer, so it works only while the app is on screen, uses the microphone continuously and some phones play a small sound at each restart. Android does not allow a hidden always-on microphone.
- **Timers and alarms:** "set a timer for 5 minutes", "alarm at 7:30" (English, Russian, Uzbek). They are handed to the phone's Clock app, which the app cannot read back.
- **Calls and messages:** "call Dad" (needs contacts and call permission; without call permission the dialer opens). Text messages are only sent after you confirm the exact text and recipient; without SMS permission the message is opened for you to send.
- **Call me on dangerous gas:** Settings > "Call me when gas is dangerous". Enter a number, use "Test the call now", and grant the call permission. It calls once per 10 minutes at the DANGER level only. If Android refuses to start a call in the background, a high-priority "tap to call" notification is shown instead. This is a convenience, not a certified safety device; keep a real gas alarm and know your emergency number.
- **Web search:** "search ..." now runs at once without waiting for the AI to decide, Google Search is retried on other models within a time limit, and if Gemini search fails the app falls back to Open-Meteo (weather) and Wikipedia (facts), naming the source.
- **Tool lines** now also appear for timers, alarms, calls, messages and scenes.

### Not verified
All new Android code (calls, SMS, contacts, alarm intents, wake word, chart, scenes UI) was written without being compiled or run. Unit tests cover the logic only (107 tests). Real phones differ in how they treat background calls and alarm intents, so test the gas call with the test button first.

## Build 13

- **Music is never stopped by listening.** The music is only lowered while Ultron listens or speaks. If Android's speech recognizer pauses the in-app YouTube player, the app resumes it at once (unless you paused it yourself). This does not apply to the separate YouTube Music app, which the app can only send media keys to.
- **While a music session is open, the wake word and hands-free listening are off.** Tap the mic button to talk. They come back when the music is stopped.
- **SinricPro configuration moved to Settings** (device IDs, gas limits, gas value name, "Save and test"). The Home tab now only shows switches, gauges, scenes and the gas chart.
- **Memory:** "Ultron was created by Amirjon." is built in and cannot be deleted.

## Build 14

- **First launch asks your name** and uses it in greetings, the AI's instructions and calls. Change it later in Settings. The built-in memory no longer contains a user name (only the assistant's name and its creator).
- **Ultron speaks during calls.** "Call Dad and say the plants are watered" dials on the speakerphone and, about 10 seconds later (configurable in Settings), says: "Hi, I am Ultron, <name>'s assistant. <name> asked me to tell you: the plants are watered." It repeats up to three times until the call ends. Android does not let apps play sound into a call or detect that the other person answered, so the phone's loudspeaker is used and the other person hears it through the microphone. Grant call and phone-state permissions. Messages that talk as you ("I will be late") are rephrased by the AI.
- **Gas danger call speaks a warning:** "Warning! This is Ultron ... A dangerous gas level was detected ... reading N ... check the house, ventilate, call emergency services." The Settings test call speaks a short test message instead.
- Not verified on a real phone with a SIM; ringing time varies, so adjust the wait time if the message starts too early or late.

## Build 15

- **Ultron's face during calls.** While a call placed by Ultron is running, the animated face floats over the phone's call screen (it shows the speaking animation while Ultron talks). Drag it anywhere; tap it to return to the app. Turn it on or off in Settings; Android asks you to allow "Display over other apps" once. Without that permission nothing is shown and the call still works. The bubble disappears when the call ends (this needs the phone-state permission; otherwise after about 2.5 minutes).

## Build 16 — greeting-triggered call speech

- When Ultron calls with a message it listens for the person who picks up to say "Alo / Hello / Алло / Salom", then speaks the message at once. Anything they say while Ultron talks is ignored (it does not listen while speaking). Afterwards they can say "repeat" or "louder".
- If no greeting is heard, Ultron starts after the delay set in Settings. A Settings switch turns the greeting wait off.
- The call volume is set to maximum and the speakerphone is forced on before each round.
- **Not verified:** none of this has been run on a phone. Android often silences the microphone for apps during calls, so greeting detection is best-effort and the timer fallback is the normal path on many phones. Speaker/volume enforcement may not work on every device.

## Build 17

- Settings: the name field sat inside the "Instant commands" row and squeezed it out, leaving an empty gap; it now has its own place.
- Calls: on the test phone the microphone did not pick up the other person's voice from the loudspeaker (only the phone owner's own voice). Android does not give apps the call audio, so this is a platform limit. The owner can now start the message by saying "Alo", "go", "speak" or "давай" near the phone, and the timer fallback still applies. Not verified on a real call.

## Build 18

- After Ultron has said the call message twice it ends the call (Android "phone calls" permission, asked together with the call permission). If that permission is refused the call stays open for the user to end. Not verified on a real call.
