# Jarvis Mobile (Android)

The Android version of Jarvis: a replay buffer for games. It keeps the last 30 seconds of your screen
in memory as hardware-encoded video and saves them as an MP4 when you clip. It is built to use as
little battery and CPU as possible.

**Status: phase 1 of 7.** Capture core: replay buffer, Clip / Pause buffer / Stop in the notification,
clips saved to `Movies/Jarvis`. Game detection, the overlay bubble, audio, the voice trigger, the
setup wizard, settings, the gallery, sound and icons come in the next phases (see [Roadmap](#roadmap)).

## Install on your phone

1. Open the repository's **Actions** tab, the **Android** workflow, and the newest green run.
2. Download the **jarvis-mobile-debug-apk** artifact (a zip) and unzip it on the phone.
3. Open `app-debug.apk`. Android asks to allow installing apps from your browser or file manager
   once; allow it, then install.
4. Android 10 or newer is required.

If the run shows "One-off signing key", that build's signature differs from your previous build:
uninstall the old Jarvis first (Settings → Apps → Jarvis → Uninstall). Builds signed with the
repository key (the `JARVIS_SIGNING_KEYSTORE_B64` secret) install over each other.

## Use it (phase 1)

1. Open Jarvis and tap **Start replay buffer**. Allow notifications when asked; the Clip button
   lives in the notification.
2. Android shows its screen-capture dialog. Choose **A single app** and pick your game (or
   **Entire screen**). Android asks this every time capture starts; apps cannot skip it.
3. Play. The notification says **Recording buffer**.
4. Tap **Clip** in the notification: the last 30 seconds are saved to `Movies/Jarvis` (they are 30 to
   31 seconds long, because a video has to start at a keyframe and there is one every second).
5. **Pause buffer** stops recording until you tap **Resume**; **Stop** ends capture.
6. The home screen's **Debug** card shows encoder fps, bitrate, buffer memory and CPU. **Share debug
   report** sends a text report (phone model, Android version, encoders, recent log), which is the
   most useful thing to send when something does not work.

## Build from source

Requirements: JDK 17 or newer, the Android SDK with `platforms;android-37.2` and
`build-tools;37.0.0` (or Android Studio, which installs them).

```bash
cd mobile
./gradlew :app:assembleDebug          # APK in app/build/outputs/apk/debug/
./gradlew :app:testDebugUnitTest      # unit tests (ring buffer, clip window, names, cooldown, settings)
./gradlew :app:lintDebug
./gradlew :app:installDebug           # install on a connected phone (USB debugging on)
```

End-to-end tests run on an emulator (Linux with KVM, as in CI). They press Android's real
screen-capture dialog and the notification's buttons, then check the saved MP4:

```bash
scripts/emulator-test.sh 34 google_apis
```

CI runs them on Android 10 and 14, and on Android 17 with 16 KB memory pages. The Android 17
emulator image currently crashes some of its own system services after boot, so that job's result
is informational until the image is fixed. Emulators have no hardware video encoder, so these tests
use the software one (a test-only switch); the APK you install never does.

## How it works

```
Android screen-capture consent ─► CaptureService (foreground service)
  MediaProjection ─► VirtualDisplay ─► hardware H.264 encoder (MediaCodec, Surface input)
     ─► EncodedRingBuffer: encoded frames in one block of shared memory (never raw frames)
  Clip ─► TriggerGate (cooldown) ─► ClipSaver thread: pick frames from a keyframe ─► MediaMuxer
     ─► MP4 in MediaStore Movies/Jarvis
```

* **Hardware encoding only.** Jarvis picks an H.264 encoder that Android reports as hardware
  accelerated, and refuses to run otherwise. The capture is drawn straight into the encoder's input
  surface, so frames never pass through the app.
* **720p at 30 fps by default** (Balanced, 4 Mbps). Battery saver is 540p30 at 2.5 Mbps, Quality is
  1080p60 at 12 Mbps. The encoder is told the real frame rate (`KEY_OPERATING_RATE`) so it can run at
  its lowest clock, never encodes more than the chosen fps on 120 Hz screens
  (`KEY_MAX_FPS_TO_ENCODER`), uses no B-frames, and makes a keyframe every second.
* **The replay buffer** is a ring of encoded frames in shared memory (about 30 MB at Balanced),
  outside the Java heap. On phones short of RAM it is a memory-mapped file in the app's cache
  instead. MP4 files are only written when you clip.
* **Saving never stalls recording.** Clips are written by their own thread, frame by frame, holding
  the buffer's lock only while copying one frame. The buffer keeps 10 extra seconds so the oldest
  frames of a clip are not overwritten while it is saved.
* **Pause** detaches the capture from the encoder: nothing is drawn or encoded. A clip never mixes
  frames from before and after a pause or a rotation.
* **Capture stops completely** when you tap Stop, when the screen turns off, or when Android ends it.

## Android limitations

These are rules of Android itself (checked against the Android developer documentation in December
2026, Android 17); no app can get around them.

* **Permission every time.** Since Android 14, the screen-capture permission is valid for one
  capture session only. Jarvis has to show Android's dialog each time capture starts. Jarvis makes
  that one tap from its notification and (phase 2) from its bubble.
* **The bubble in clips.** Android has no way to hide an app's own overlay from a whole-screen
  recording. With **A single app** capture (Android 14+, the default in Jarvis), only the game is
  recorded, so the bubble, notifications and pop-ups never appear in clips. With **Entire screen**,
  and on Android 10 to 13 (which only offer the entire screen), they can appear; Jarvis will shrink
  the bubble to a faint edge handle while recording (phase 2).
* **Screen lock ends capture.** On Android 15 QPR1 and newer, Android stops screen capture when the
  phone locks, and shows a status-bar chip while capturing. Jarvis stops on screen-off on every
  version.
* **Protected content is black.** Apps and games that mark their window as secure (FLAG_SECURE,
  typical for banking and some games with anti-cheat) record as black.
* **Starting from the background.** Android only lets an app start screen capture (and, from phase 3,
  the microphone) after a tap on its notification, its bubble or its own screen, never on its own.
  That is why capture starts with a tap even when Jarvis detects a game.
* **Game audio (phase 3).** Android only lets apps record other apps' sound if those apps allow it
  (games can opt out), and only for media and game sound.
* **Microphone sharing (phase 3).** If the game itself records the microphone (voice chat), Android
  gives Jarvis silence.
* **Samsung battery management.** One UI can put apps to sleep ("Sleeping apps") and Game Booster can
  block notifications during games; the setup wizard (phase 5) shows where to turn this off.
* **CPU numbers.** Encoding runs in Android's media service, not in Jarvis' process, so the CPU shown
  in the debug card is only Jarvis' own work (buffering and saving).

## Signing

There is no signing key in this public repository: anyone could use one to sign an APK that installs
as an "update" over Jarvis. CI signs with a key from the repository secrets
`JARVIS_SIGNING_KEYSTORE_B64` (a base64 PKCS12 keystore with key alias `jarvis`) and
`JARVIS_SIGNING_PASSWORD` when they exist; otherwise each build gets a one-off debug key, and you
have to uninstall Jarvis before installing the next build (that deletes its settings, not your clips).

To create the key once, on your own computer:

```bash
python -m pip install cryptography
```
```bash
python mobile/scripts/make_signing_key.py
```

It writes the key and two text files to a `jarvis-signing` folder in your home folder. On GitHub,
open the repository's **Settings → Secrets and variables → Actions → New repository secret** and
add `JARVIS_SIGNING_KEYSTORE_B64` and `JARVIS_SIGNING_PASSWORD`, each with the whole content of the
text file of the same name. Keep `jarvis-signing.p12` as a backup and never commit it. The first
build signed with it still needs one uninstall; after that, builds install over each other.

## Roadmap

1. **Capture core** (done): foreground service, MediaProjection, hardware encoder, ring buffer,
   clip from the notification.
2. Game detection (auto notification and bubble when a game opens), app selection screen.
3. Audio: game sound (playback capture) and microphone, in sync.
4. Voice trigger "Jarvis clip that" with Vosk (restricted grammar, voice-activity gate).
5. Setup wizard, full settings, clips gallery.
6. Clip sound and app icons (shared with the desktop app).
7. Battery and thermal tuning with the debug screen.
