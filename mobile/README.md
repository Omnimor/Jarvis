# Jarvis Mobile (Android)

The Android version of Jarvis: a replay buffer for games. It keeps the last 30 seconds of your screen
in memory as hardware-encoded video and saves them as an MP4 when you clip. It is built to use as
little battery and CPU as possible.

**Status: phase 2 of 7.** Replay buffer with Clip / Pause buffer / Stop in the notification, clips
saved to `Movies/Jarvis`; Jarvis now notices when a game opens and shows a floating bubble and a "tap to
start" notification, and you choose which apps count as games. Audio, the voice trigger, the setup
wizard, the gallery, sound and icons come in the next phases (see [Roadmap](#roadmap)).

## Install on your phone

1. Open the repository's **Actions** tab, the **Android** workflow, and the newest green run.
2. Download the **jarvis-mobile-apk** artifact (a zip) and unzip it on the phone.
3. Open `Jarvis-Mobile-<version>.apk`. Android asks to allow installing apps from your browser or file
   manager once; allow it, then install.
4. Android 10 or newer is required.

If the run shows "One-off signing key", that build's signature differs from your previous build:
uninstall the old Jarvis first (Settings → Apps → Jarvis → Uninstall). Builds signed with the
repository key (the `JARVIS_SIGNING_KEYSTORE_B64` secret) install over each other.

## Set it up

Open Jarvis. The **Start with games** card lists what it still needs, each with an **Allow** button:

* **Notifications.** The Start, Clip, Pause buffer and Stop buttons live in Jarvis' notification.
* **Usage access** (required for games). Lets Jarvis see which app is in front, so it gets ready when
  a game opens. Jarvis keeps nothing it reads.
* **Display over other apps** (for the bubble). Without it, use the notification.
* **Run in the background** (optional, recommended on Samsung). Stops Android and One UI's "sleeping
  apps" from closing Jarvis while it waits for a game. Waiting costs very little: nothing is recorded
  until you start.

**"Restricted setting" or a greyed-out switch** (Android 15 and newer, because Jarvis is installed
from a file rather than an app store): tap the switch once, go back, open Jarvis' **App info** (the
card has a button), tap **⋮** at the top right, choose **Allow restricted settings**, and try again.

## Use it

1. **Open a game.** Jarvis gets ready: a small bubble appears on the edge of the screen, and the
   notification says **Armed: tap to start**.
2. **Tap the bubble** (or **Start** in the notification). Android shows its screen-capture dialog:
   choose **A single app** and pick your game (or **Entire screen**). Android asks this every time
   capture starts; apps cannot skip it. **Not now** hides Jarvis until you next open that game.
3. **Play.** The bubble turns into a red dot, and the notification says **Recording buffer**.
4. **Clip:** long-press the bubble, or tap **Clip** in the notification. The last 30 seconds are saved
   to `Movies/Jarvis`, named after the game (30 to 31 seconds long, because a video has to start at
   a keyframe and there is one every second).
5. **Tap the bubble** (or the notification) for the control panel: Clip now, the clip length for this
   game, Pause/Resume, Stop, Open last clip, Settings and Hide bubble.
6. **Leave the game** (home screen, another app) and recording pauses at once, so nothing outside the
   game is recorded. Come back within 15 seconds and it continues; otherwise capture stops, and the
   next time you open the game Jarvis is armed again.

The bubble can be dragged anywhere; it snaps to the nearest edge and fades after a few seconds. With
**Entire screen** capture (and on Android 10 to 13, which only offer that) it shrinks to a thin handle
while recording, because Android would record it otherwise; long-press the handle to clip.

**Games & apps** lists your apps with Games / All / Selected filters and a search box. Each app is
**Auto** (counts as a game if its developer says it is one), **Always** or **Never**. Tap an app for
its own clip length and quality (and the voice trigger, from phase 4). Games that don't declare
themselves as games need **Always**.

**Settings:** Start with phone (watch again after a restart), Ask for capture as soon as a game opens
(the dialog appears by itself), Keep the bubble after the game, bubble size, faded visibility and fade
time, and the clip length.

**Start replay buffer now** on Jarvis' home screen still records any app by hand. The home screen's
**Debug** card shows encoder fps, bitrate, buffer memory, CPU and what Jarvis is watching; **Share
debug report** sends a text report (phone model, Android version, permissions, encoders, recent log),
which is the most useful thing to send when something does not work.

## Build from source

Requirements: JDK 17 or newer, the Android SDK with `platforms;android-37.2` and
`build-tools;37.0.0` (or Android Studio, which installs them).

```bash
cd mobile
./gradlew :app:assembleDebug          # APK in app/build/outputs/apk/debug/
./gradlew :app:testDebugUnitTest      # unit tests (ring buffer, clip window, names, cooldown, settings,
                                      # game arming, foreground tracking, bubble placement)
./gradlew :app:lintDebug
./gradlew :app:installDebug           # install on a connected phone (USB debugging on)
```

End-to-end tests run on an emulator (Linux with KVM, as in CI). They press Android's real
screen-capture dialog, the notification's buttons and the bubble, then check the saved MP4s. The
game test opens a small stand-in game from the test package (it declares itself a game, like real
games do): it checks that Jarvis recognises and arms for it, that Not now works, that the bubble
starts the capture and clips with the game's own clip length and name, that the control panel opens
and clips, that a saved clip does not add a second notification, and that leaving the game pauses,
resumes and finally stops the capture:

```bash
scripts/emulator-test.sh 34 google_apis
```

CI runs them on Android 10, 14 and 16, and on Android 17 with 16 KB memory pages. The Android 17
emulator image currently crashes some of its own system services after boot, so that job's result
is informational until the image is fixed. Emulators have no hardware video encoder, so these tests
use the software one (a test-only switch); the APK you install never does.

## How it works

```
ArmService ("Watching for games", foreground service while Start with games is on)
  Usage access: which app is in front (checked every few seconds while the screen is on)
     ─► ArmController: a game (or an app set to Always) in front ─► armed: bubble + "tap to start"
  tap the bubble / Start ─► CaptureActivity ─► Android's screen-capture consent
Android screen-capture consent ─► CaptureService (foreground service)
  MediaProjection ─► VirtualDisplay ─► hardware H.264 encoder (MediaCodec, Surface input)
     ─► EncodedRingBuffer: encoded frames in one block of shared memory (never raw frames)
  Clip (bubble, panel, notification) ─► TriggerGate (cooldown) ─► ClipSaver thread
     ─► pick frames from a keyframe ─► MediaMuxer ─► MP4 in MediaStore Movies/Jarvis
  the game leaves the front ─► pause at once ─► stop after 15 s away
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
* **Capture stops completely** when you tap Stop, when the screen turns off, when the game has been
  away for 15 seconds, or when Android ends it. Only the watcher keeps running, and it does nothing
  while the screen is off.
* **Watching is cheap.** Android has no event for "another app came to the front", so Jarvis asks
  Usage access for the latest app switches: every 3 seconds while the screen is on and no game is
  open, and every 5 seconds while armed or recording the entire screen. While recording one app,
  Android itself reports when the game leaves the screen and comes back, so Jarvis only checks every
  30 seconds until the first such report and then not at all. Never while the screen is off.

## Android limitations

These are rules of Android itself (checked against the Android developer documentation in December
2026, Android 17); no app can get around them.

* **Permission every time.** Since Android 14, the screen-capture permission is valid for one
  capture session only. Jarvis has to show Android's dialog each time capture starts, so even when it
  detects a game, capture starts with one tap on its bubble or notification (or the dialog opens by
  itself, with "Ask for capture as soon as a game opens").
* **The bubble in clips.** Android has no way to hide an app's own overlay from a whole-screen
  recording. With **A single app** capture (Android 14+, the default in Jarvis), only the game is
  recorded, so the bubble, notifications and pop-ups never appear in clips. With **Entire screen**,
  and on Android 10 to 13 (which only offer the entire screen), they can appear; Jarvis shrinks the
  bubble to a thin edge handle while recording.
* **Which app is in front.** Android offers no event for this. Jarvis needs Usage access and checks
  every few seconds while the screen is on (see above). An Accessibility service could report it
  instantly, but Android shows those as able to read the screen; it is an option for phase 4, which
  needs one for the volume-button clip anyway.
* **"Watching for games" notification.** Android only lets an app wait in the background as a
  foreground service, which always has a notification. It is silent and low priority; you can hide
  it by long-pressing it and turning off its category, and Jarvis keeps working.
* **Restricted settings.** Android 15 and newer block Usage access and Display over other apps for
  apps installed from a file until you choose **Allow restricted settings** in the app's info screen
  (see [Set it up](#set-it-up)).
* **After a restart** Android 15+ does not let apps start screen capture or the microphone on their
  own, so Jarvis only starts watching for games; capture still starts with a tap.
* **Screen lock ends capture.** On Android 15 QPR1 and newer, Android stops screen capture when the
  phone locks, and shows a status-bar chip while capturing. Jarvis stops on screen-off on every
  version.
* **Protected content is black.** Apps and games that mark their window as secure (FLAG_SECURE,
  typical for banking and some games with anti-cheat) record as black.
* **Starting from the background.** Android only lets an app start screen capture (and, from phase 3,
  the microphone) after a tap on its notification, its bubble or its own screen. The bubble and the
  "ask as soon as a game opens" option also need "Display over other apps".
* **Game audio (phase 3).** Android only lets apps record other apps' sound if those apps allow it
  (games can opt out), and only for media and game sound.
* **Microphone sharing (phase 3).** If the game itself records the microphone (voice chat), Android
  gives Jarvis silence.
* **Samsung battery management.** One UI can put apps to sleep ("Sleeping apps", "Deep sleeping
  apps"), which stops the watcher. Allow **Run in the background** in Jarvis (or set Settings → Apps
  → Jarvis → Battery → Unrestricted). Game Booster can block notifications during games; the bubble
  keeps working. The setup wizard (phase 5) walks through this.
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
2. **Games** (done): game detection, bubble and control panel, "tap to start" notification, pause and
   stop when the game leaves, app selection with per-app clip length and quality, restart after a
   reboot.
3. Audio: game sound (playback capture) and microphone, in sync.
4. Voice trigger "Jarvis clip that" with Vosk (restricted grammar, voice-activity gate).
5. Setup wizard, full settings, clips gallery.
6. Clip sound and app icons (shared with the desktop app).
7. Battery and thermal tuning with the debug screen.
