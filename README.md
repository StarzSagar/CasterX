# CasterX

CasterX is a Kotlin Android app for selecting downloaded lecture videos and casting them to Google Cast devices over the phone's local Wi-Fi network.

## Requirements

- Android Studio with Android SDK Platform 36 installed
- JDK 17

The minimum Android version is API 24 (Android 7.0), required by the current Google Cast Android Sender SDK. This excludes Android 6.0 devices.

## Open and build

1. Open this folder in Android Studio.
2. Allow Gradle to sync and install Android SDK Platform 36 if prompted.
3. Run the `app` configuration on an Android phone or emulator.

To build a debug APK from a terminal:

```powershell
.\gradlew.bat assembleDebug
```

The APK is written to `app\build\outputs\apk\debug\app-debug.apk`.

## Selecting a lecture

Select Lecture opens Android's document picker for `video/*` files. The app stores the selected content URI in ViewModel state, attempts to persist its read grant, and uses `ContentResolver` to read the display name, size, and MIME type. Duration is shown when Android's media metadata retriever can read it. Missing provider metadata is shown as unavailable; the video itself is never copied into memory or converted to a filesystem path.

Select Another Lecture replaces the current selection after the new file is validated. Clear selection removes the current URI from the screen and releases its persisted read grant. Cancelling the picker leaves the selection unchanged. Unsupported, missing, or inaccessible files display an error. The app does not request broad storage permissions.

The project uses Gradle Kotlin DSL, Jetpack Compose, Material 3, a lightweight ViewModel, a content-URI repository, a small embedded HTTP server, and the Google Cast Android Sender SDK. There is no backend, database, account system, custom receiver, or transcoding.

## Local Wi-Fi streaming

Local Streaming has independent **Start Server** and **Stop Server** controls and does not require a Cast device or session. It runs in its own foreground service on port 8766 and displays a LAN URL such as `http://192.168.1.24:8766/video` as soon as the server is ready. The Cast playback path uses a separate server on port 8765, started only by **Cast Lecture** after a Cast session is connected. Both bind to the phone's current Wi-Fi IPv4 address (not all network interfaces) and serve the selected video at `/video`. Starting or stopping either server does not affect the other; connecting or disconnecting from Cast does not start or stop Local Streaming. Clearing or replacing the selected video stops both servers to avoid serving an old selection. A Wi-Fi address change restarts the corresponding server and updates its URL.

The endpoint serves only `/video` and supports `GET`, `HEAD`, and single byte ranges (`bytes=0-1023`, `bytes=1024-`, and `bytes=-1024`). Valid ranges return `206 Partial Content`; invalid or unsatisfiable ranges return `416 Range Not Satisfiable`. Responses include `Accept-Ranges`, `Content-Type`, `Content-Length`, and, for partial responses, `Content-Range`.

The server opens the selected content URI through `ContentResolver`. Seekable descriptors are read directly at the requested offset. If a provider supplies a non-seekable descriptor, CasterX streams it into a temporary disk cache using a fixed-size buffer before the server reports itself running, then serves ranges from that file; the cache is deleted when the server stops and stale CasterX cache files are removed when the app next starts. The video is never buffered in full in app memory.

### Network and privacy limitations

- The phone and receiving device must be on the same reachable Wi-Fi network. Guest-network or router client isolation can prevent access.
- Wi-Fi disconnection stops the server; a changed Wi-Fi address causes it to bind again and publish an updated URL. Mobile data is not used as a substitute.
- The endpoint has no authentication or HTTPS. Any device that can reach the phone on that Wi-Fi can request the selected video. Use only a trusted network and stop the server when finished.
- The server binds to a private Wi-Fi address and does not provide an internet relay. Router port forwarding could still expose a LAN device; do not configure port forwarding for CasterX.
- A non-seekable provider requires a full disk-backed copy before the server can start. This can delay startup and requires enough free cache space; the original video remains untouched.
- Android may revoke a provider's URI grant or the file may be removed. In that case the server returns `404` and the user must select the video again.

### Repeatable HTTP checks

Start Local Streaming in CasterX without connecting to Cast, then use its displayed URL from a device on the same Wi-Fi. In Windows PowerShell, replace the example address with the URL shown in the app:

```powershell
$url = "http://192.168.1.24:8766/video"
curl.exe -I $url
curl.exe -H "Range: bytes=0-1023" -o first.bin $url
curl.exe -H "Range: bytes=1024-" -o remainder.bin $url
curl.exe -H "Range: bytes=-1024" -o last.bin $url
curl.exe -i -H "Range: bytes=999999999999-" $url
```

The first four commands should return `200` for HEAD and `206` for each valid range; the final command should return `416`. The range files can be compared with the same offsets in the original video. Tap **Stop Server** to confirm that subsequent requests fail to connect. The Cast-only server uses port 8765 and has an independent lifecycle.

Instrumentation tests cover GET/HEAD, all three range forms, `416`, MIME and response headers, route isolation, stopping, a 32 MiB streamed file, non-seekable provider caching/cleanup, Wi-Fi-bound manager startup/reconnect, deleted-video errors, and local foreground-service startup without an active Cast session. To run them on a connected Android device or emulator:

```powershell
.\gradlew.bat connectedDebugAndroidTest
.\gradlew.bat assembleDebug
```

For the separation check, start Local Streaming with the Cast section disconnected and verify the `:8766/video` URL from another Wi-Fi device. Then connect/disconnect Cast and confirm that local URL still works. Stop Local Streaming and confirm the local URL closes while the Cast session remains connected; separately, with Local Streaming stopped, start Cast playback and confirm the Cast server on port 8765 works.

To test access from a separate LAN device, start **Local Streaming** without connecting to Cast. Both devices must be on the same Wi-Fi and the access point must allow peer-to-peer clients. Emulator tests validate binding and HTTP behavior on the emulator's Wi-Fi address, but do not replace this physical-LAN check.

To check Wi-Fi lifecycle handling manually, connect to a Cast device, select a video, and tap **Cast Lecture**. Turn Wi-Fi off and confirm the UI reports the streaming error. Turn Wi-Fi back on; CasterX should bind to the new/current Wi-Fi address and retry playback using the updated URL while the Cast session remains active.

## Google Cast device connection

CasterX uses Google Play services Cast Framework `22.3.1` and AndroidX MediaRouter `1.8.1`, which are compatible with the project's Kotlin 2.2, compile SDK 36, and AGP 8.13.2 toolchain. Cast Framework 23.0.0 requires Kotlin 2.4 metadata, while MediaRouter 1.9.0 requires compile SDK 37 and AGP 9.1. The receiver is Google's Default Media Receiver (`CC1AD845`). The SDK discovers devices and presents its official route chooser/control dialog through `CastButtonFactory` and `MediaRouteButton`. The Cast session is managed by `CastManager`; its listener is registered while the Activity is started and removed when it stops.

The Cast button starts or ends a Cast session using Google's Default Media Receiver (`CC1AD845`). Connecting requires Google Play services and a Cast-capable receiver reachable on the same local network. If Cast initialization is unavailable, the button remains visible but disabled and the connection card explains the issue. No-device discovery displays a Wi-Fi/device availability message.

## Casting a lecture

Select one video, connect to Google TV / Android TV with the Cast button, then tap **Cast Lecture**. CasterX verifies that a receiver session is active, starts the separate Cast-only HTTP server on port 8765, and loads its LAN URL on the receiver with the video's MIME type, title, buffered stream type, autoplay enabled, and position zero. This Cast server is not started when the app opens or when a Cast session alone begins. The independent Local Streaming server on port 8766 remains controlled only by its own buttons. The home screen reports loading, playing, paused, buffering, finished, and error states. The Cast-only server is stopped when the Cast session ends; replacing or clearing the selected video also stops both servers.

The sender passes the provider's video MIME type to the receiver and does not transcode. The Default Media Receiver's support depends on the container and codecs used by an individual file; a video MIME type alone does not guarantee playback. Receiver load failures display a message that the format or codec may not be supported. The phone and TV must remain on a mutually reachable Wi-Fi network during playback. A Wi-Fi address change restarts the server and reloads the media at the new URL; playback may briefly pause while the network reconnects.

### Real-device manual checklist

Use an Android phone and Google TV / Android TV with Cast support on the same Wi-Fi network. Ensure Google Play services is installed and updated on the phone.

1. Launch CasterX and confirm the Cast icon appears.
2. Tap it and wait for the official device chooser; confirm the Google TV appears.
3. Select the TV. Confirm the UI shows connection progress and then `Connected to <device name>`.
4. Tap the Cast icon again and use the official Cast controls to stop casting. Confirm the UI returns to `Not connected`.
5. Select the TV again and confirm a new session connects.
6. Confirm connecting does not start either HTTP server or video playback. Start Local Streaming separately; Cast playback begins only after tapping **Cast Lecture**.
7. With no available receiver, open the chooser and confirm the app remains responsive and reports that no devices were found.
8. Select an MP4, connect, and tap **Cast Lecture**. Confirm the TV loads it and playback status changes on the phone.
9. Try a video with a different container/codec and confirm either playback or a useful receiver-format error.
10. Disconnect while casting and confirm the Cast-only server stops; if Local Streaming is running, confirm it remains available. Reconnect and cast again.
11. While casting, briefly disconnect/reconnect Wi-Fi and confirm the app reports the interruption and retries using the updated LAN URL.
12. Start a lecture and confirm the remote-control screen opens. Pause and resume from the phone and verify the TV and status update.
13. Test both 10-second seek buttons and drag/tap the progress bar; confirm the receiver position and phone progress stay synchronized.
14. Try `1x`, `1.25x`, `1.5x`, and `2x`. Confirm each selection only becomes active when the receiver reports it, and that an unsupported request retains the previous active speed with an explanatory message.
15. Return home with Android Back and confirm playback continues. Reopen controls after starting another lecture.
16. Change playback on the TV or another Cast controller and confirm status, position, and supported speed reflect the receiver. Disconnect during playback and confirm CasterX returns home and stops the Cast-only server without stopping Local Streaming.

Cast state and playback instrumentation tests cover session transitions, receiver playback-state mapping, request metadata/autoplay/range URL validation, and Cast Lecture enablement conditions. No physical Google TV / Android TV was available for this implementation, so device discovery, receiver launch, actual TV playback, codec compatibility, and real-device disconnect/reconnect remain unverified manually. Automated tests do not emulate receiver playback.

To run the automated tests and build:

```powershell
.\gradlew.bat connectedDebugAndroidTest
.\gradlew.bat lintDebug assembleDebug
```

## Remote playback controls

After a video transitions from loading to active playback, CasterX opens a dedicated remote-control screen. It shows the receiver name, current lecture, actual playback state, and receiver-reported progress/duration. The large play/pause button, 10-second skip buttons, and seek bar send commands through the Cast `RemoteMediaClient`; seek commands are disabled when the receiver reports that seeking is unavailable. Progress uses the Cast SDK's progress listener and status callbacks rather than app-side polling. The seek bar is unavailable when duration is unknown.

The speed selector offers only `1x`, `1.25x`, `1.5x`, and `2x`. CasterX checks the receiver's playback-rate capability, submits the request through the Cast SDK, and highlights a requested speed only after the receiver reports that rate. Rejected or unconfirmed requests retain the last receiver-confirmed speed and show an explanation. The Default Media Receiver and media formats/devices can differ in playback-rate support; speed availability is determined at runtime. CasterX never requests a rate above 2x.

Use the back button or Android Back to return to the home screen without stopping receiver playback. **Disconnect** ends the Cast session and returns to home; session cleanup stops the Cast-only HTTP server. If the Cast session ends externally, the app also returns home and clears remote playback state. Local Streaming uses a separate server and is not affected. Controls affect only the Cast receiver; the phone does not play the video locally.

Remote-control instrumentation tests cover receiver status snapshots and progress/rate state reduction, play/pause command selection, seek bounds, speed-option limits and confirmation logic, and remote-screen navigation transitions. These tests exercise local state/decision logic on an emulator; they do not mock a connected Cast receiver or verify transport commands against a TV. No physical Google TV / Android TV was available, so play, pause/resume, seeking, rate acceptance, external-controller synchronization, and disconnect behavior must be checked with the real-device checklist above.

## Background casting and notification controls

Background casting starts only after the user taps **Cast Lecture** with a video selected and a Cast session connected. Local Streaming starts only from its own **Start Server** control. On Android 13 and newer, CasterX requests notification permission when either foreground service is started; permission is required so the user can see its persistent notification. If permission is denied, that service does not start. Enable CasterX notifications in Android Settings and try again.

Each server is owned by its own `mediaPlayback` foreground service, with a separate port, notification, state flow, and `StreamingManager`. The Local Streaming service has no Cast manager/session dependency; it starts only from **Start Server** and remains independent when Cast connects or disconnects. The Cast service starts only for **Cast Lecture** after a receiver session is active and stops when the Cast session ends. Both services retain the selected content URI and use the existing disk-backed byte-range path without copying the full video into memory. Each owns its Wi-Fi callback, so Activity backgrounding, recreation, or navigation does not stop its server; a Wi-Fi address change updates that server's URL, and the Cast service reloads its media at the new URL.

Each foreground service has its own ongoing notification. The Cast SDK's separate media notification is disabled to avoid duplicate Cast notifications; the Cast notification shows the lecture, receiver, playback state, Play/Pause, and **Stop Casting**. The Local Streaming notification shows the lecture and URL with **Stop Server**. Stopping either service removes only its own notification and server; stopping Cast does not stop Local Streaming, and stopping Local Streaming does not affect Cast playback.

Android may still terminate an app after a force-stop, explicit force-kill, or device-specific background restriction; CasterX does not claim to survive those conditions. A temporary Cast suspension keeps the service alive while the SDK attempts session recovery. If access to the selected document is revoked, CasterX stops serving it and reports that it must be selected again. An active notification and foreground service do not guarantee continued streaming when Wi-Fi is disabled or the network isolates the phone from the receiver.

### Background-casting manual checklist

On Android 13+ grant notification permission when prompted. On an Android phone and Google TV / Android TV on the same Wi-Fi:

1. Select a video, connect to the TV, and tap **Cast Lecture**. Confirm the notification appears only after the cast request starts.
2. Minimize CasterX, turn off the phone screen, and verify playback continues on the TV.
3. Use notification **Pause** and **Play**; verify receiver playback and the notification state change.
4. Reopen CasterX and confirm the active playback screen and receiver state are restored.
5. Recreate the Activity (for example, rotate is unavailable due to portrait lock; use Android's app recreation tooling) and confirm playback/server remain active.
6. Use **Stop Casting** in the notification. Confirm the receiver session ends, the Cast-only server becomes unavailable, and its notification is removed; Local Streaming, if running, remains available.
7. Repeat and disconnect the TV with the Cast controls; verify only the Cast service, Cast server, and Cast notification stop.
8. Briefly suspend/reconnect the Cast session and verify the service remains during recovery and updates the notification.
9. Temporarily disconnect/reconnect Wi-Fi and verify the server rebinds and playback recovers with its updated URL.
10. Deny notification permission on Android 13+ and confirm the requested foreground service is blocked with an explanation; grant permission in Settings and try again.

Automated instrumentation tests cover the service's Cast-session retention decision, notification playback labels, and Play/Pause presentation. Existing streaming tests cover server shutdown and Wi-Fi restart behavior. This environment has no connected Android emulator or physical Google Cast receiver, so background/screen-off survival, notification actions, service recreation, TV playback continuity, and actual receiver reconnection are **not physically verified** here.

Build and run available validation with:

```powershell
.\gradlew.bat lintDebug assembleDebug
.\gradlew.bat connectedDebugAndroidTest
```
