# Jarvis

Jarvis is an offline instant-replay clipper for Windows. Like NVIDIA ShadowPlay's Instant Replay or Medal, it keeps a rolling
buffer of your screen. When you press a hotkey, or (from phase 3) say **"Jarvis clip that"**, it saves the last 30 seconds
as an MP4.

> **Status: phase 1 of 6.** The video replay buffer works from the command line. The hotkey save and the GPU encoders with
> automatic fallback work too. Audio, voice triggers, the tray app and the settings window arrive in the next phases
> (see [Roadmap](#roadmap)).

**Android:** Jarvis Mobile, the Android version, lives in [`mobile/`](mobile/README.md).

## Requirements

- Windows 10 or 11 (64-bit). Windows 10 2004 or newer is recommended.
- To run from source only: Python 3.11 or newer from [python.org](https://www.python.org/downloads/windows/).
- FFmpeg 7 or 8. Jarvis can download it for you (about 100 MB, from gyan.dev, checksum-verified).
- A GPU encoder is recommended:
  - **NVIDIA NVENC**: the default. Any GTX 10-series or newer card.
  - AMD AMF and Intel Quick Sync are detected automatically.
  - Without any of them, Jarvis falls back to the CPU encoder (x264).

## Install (setup program)

1. Download `Jarvis-Setup-<version>.exe`. Open the latest green run on the
   [CI page](https://github.com/Omnimor/Jarvis/actions/workflows/ci.yml) and download the `jarvis-windows-setup`
   artifact. Sign in to GitHub first; the artifact is a zip with the setup program inside.
2. Run it. It installs for your Windows account only, without administrator rights, into
   `%LOCALAPPDATA%\Programs\Jarvis`. At the end it offers to download FFmpeg.
   - The setup program isn't code-signed yet, so Windows SmartScreen may say "Windows protected your PC". Click
     **More info**, then **Run anyway**.
3. Start **Jarvis** from the Start menu. A console window opens with the replay buffer running, and **Alt+F8** saves the
   last 30 seconds. Closing the window stops Jarvis.
4. **Jarvis self-test**, also in the Start menu, checks FFmpeg, your GPU encoder and the hotkeys. It writes
   `Jarvis selftest report.txt` to your Documents folder.

The setup program also puts `jarvis` on your PATH: in a new terminal, every `python -m jarvis ...` command below works as
`jarvis ...`. A newer version installs over the old one and keeps your settings. Uninstall Jarvis from
**Settings → Apps**.

## Run from source (PowerShell)

```powershell
git clone https://github.com/Omnimor/Jarvis.git
cd Jarvis
py -3 -m venv .venv
.venv\Scripts\Activate.ps1
python -m pip install -e .
```

If PowerShell refuses to run `Activate.ps1`, run `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned` once, or call
`.venv\Scripts\python.exe` directly.

## Quick start

```powershell
python -m jarvis ffmpeg download   # once: puts FFmpeg in %LOCALAPPDATA%\Jarvis\ffmpeg
python -m jarvis selftest          # checks FFmpeg, NVENC, capture and hotkeys; writes selftest-report.txt
python -m jarvis record            # starts the replay buffer
```

While `jarvis record` runs:

| Action | How |
|---|---|
| Save the last 30 s | **Alt+F8**, from anywhere, including fullscreen games |
| Save the last 60 s | **Alt+Shift+F8** |
| Pause or resume the buffer | **Alt+Shift+F7**, or **P** in the console |
| Save from the console | **S** or **Enter** |
| Quit | **Q** or **Ctrl+C** |

Clips are saved to `Videos\Jarvis`, named `{game}_{date}_{time}.mp4`. The game name comes from the focused program and is
`Desktop` otherwise.

### Examples

```powershell
python -m jarvis devices                       # list GPUs and monitors (indexes for --monitor)
python -m jarvis record --monitor 1            # record the second monitor
python -m jarvis record --fps 30 --seconds 60  # 30 fps, 60-second clips
python -m jarvis record --encoder x264         # force the CPU encoder
python -m jarvis record --hotkey Ctrl+Shift+S  # different save hotkey
python -m jarvis record --window "Notepad"     # one window (best with FFmpeg 8.1+, which has gfxcapture)
```

`jarvis record --help` lists every option. Options given on the command line apply to that run only; they are not saved.

## Settings

Settings are stored in `%APPDATA%\Jarvis\config.json`. Until the settings window arrives in phase 4, use the `config`
command:

```powershell
python -m jarvis config show                         # every setting with its current value
python -m jarvis config set clip.clip_seconds=45 video.fps=120
python -m jarvis config set video.encoder=nvenc video.bitrate_kbps=50000
python -m jarvis config reset
python -m jarvis config path
```

A damaged or hand-edited file never prevents Jarvis from starting:

- **Invalid JSON:** the file is backed up as `config.corrupt-<time>.json` and the defaults are used.
- **Invalid individual values:** only those values are reset, and Jarvis says which ones.

The most useful settings in phase 1:

| Setting | Default | Meaning |
|---|---|---|
| `clip.clip_seconds` | 30 | clip length (5–600 s) |
| `clip.post_trigger_seconds` | 0 | keep recording this long after the hotkey before saving |
| `clip.cooldown_seconds` | 5 | ignore new triggers for this long after a clip |
| `clip.output_dir` | `Videos\Jarvis` | where clips go |
| `clip.filename_template` | `{game}_{date}_{time}` | also `{length}`, `{trigger}`, `{profile}` |
| `clip.container` | `mp4` | or `mkv` |
| `clip.exact_trim` | false | re-encode so the clip is exactly the requested length |
| `video.fps` | 60 | frames per second |
| `video.encoder` | `auto` | `auto` (NVENC → AMF → Quick Sync → x264), `nvenc`, `amf`, `qsv`, `x264` |
| `video.codec` | `h264` | `hevc` and `av1` if your GPU supports them |
| `video.rate_control` / `video.bitrate_kbps` | `vbr` / 40000 | or `cbr`; `cqp` with `video.quality` |
| `video.resolution` | `native` | or e.g. `1920x1080` to scale down |
| `video.keyframe_interval_s` | 1.0 | clip starts can only snap to keyframes (see below) |
| `hotkeys.save_clip` | `Alt+F8` | any combination with Ctrl/Alt/Shift/Win |
| `advanced.buffer_dir` | `%LOCALAPPDATA%\Jarvis\buffer` | point at a RAM disk to spare your SSD |

### Files

| What | Where |
|---|---|
| Settings | `%APPDATA%\Jarvis\config.json` |
| Logs (rotating) | `%LOCALAPPDATA%\Jarvis\logs` (`jarvis.log`, `ffmpeg-recorder.log`, `ffmpeg-export.log`) |
| Replay buffer | `%LOCALAPPDATA%\Jarvis\buffer` (only the last minute or so; deleted on exit) |
| Downloaded FFmpeg | `%LOCALAPPDATA%\Jarvis\ffmpeg` |
| Clips | `Videos\Jarvis` |

`--home <folder>`, or the `JARVIS_HOME` environment variable, keeps everything under one folder (portable mode).

## How it works

- **Recording.** FFmpeg captures the screen:
  - Desktop Duplication (`ddagrab`) on the GPU is the default.
  - It falls back to `gdigrab` if needed.
  - Specific windows use `gfxcapture`, available in FFmpeg 8.1+.
- **Encoding.** On NVIDIA, frames go straight from capture into NVENC without leaving the GPU. The recording is cut into
  1-second segments in the buffer folder, and old segments are deleted as new ones arrive.
- **One clock.** Every frame is stamped with Windows system time, so Jarvis knows exactly which segments cover "the last
  30 seconds". The audio tracks in phase 2 use the same clock.
- **Saving.** A background worker joins the segments without re-encoding, which is fast and has no quality loss, then
  checks the result with ffprobe. Recording never pauses while a clip is saved.
- **Clip length.** A copy without re-encoding must start on a keyframe, so a 30-second clip is 30–31 s long; the end is
  exact. Set `clip.exact_trim` to `true` for exactly 30.0 s, at the cost of a slower save.
- **Reliability.** If FFmpeg fails, Jarvis restarts it with backoff and falls back to another encoder or capture method,
  with a visible warning. FFmpeg is tied to Jarvis by a Windows Job Object, so it can never outlive Jarvis.

## Troubleshooting

| Problem | What to do |
|---|---|
| "FFmpeg was not found" | Run `python -m jarvis ffmpeg download`, or set `advanced.ffmpeg_path` to your own `ffmpeg.exe`. |
| NVENC not used | Run `python -m jarvis ffmpeg check --refresh`. Update the NVIDIA driver. Close other recorders: GeForce Instant Replay and OBS also use NVENC sessions. |
| Hotkey "already used by another application" | Another program owns the combination. Pick another with `--hotkey` or `config set hotkeys.save_clip=...`. |
| Hotkey does nothing in one game | If the game runs as administrator, run Jarvis from an administrator terminal too. |
| Clips look washed out | Windows HDR is on for that monitor. HDR capture comes later; turn HDR off while clipping for now. |
| Black video on a laptop | The monitor is driven by the other GPU. Try `--monitor N` for the right screen, or `--source gdigrab`. |
| Anything else | `python -m jarvis selftest` writes `selftest-report.txt`. The logs are in `%LOCALAPPDATA%\Jarvis\logs`. |

## Development

```powershell
python -m pip install -e ".[dev]"
nox                 # lint + typecheck + unit tests
nox -s e2e          # integration tests: real FFmpeg recordings using a synthetic test source
pytest -k segments  # or run pytest directly
```

- **Unit tests** cover config loading and recovery, segment selection and trimming, hotkeys, naming and the FFmpeg
  command builders.
- **Integration tests** record with FFmpeg's test pattern, save clips, and check them with ffprobe. They need `ffmpeg` on
  `PATH`.

### Building the setup program

On Windows, with [Inno Setup 6](https://jrsoftware.org/isdl.php) installed (`winget install JRSoftware.InnoSetup`):

```powershell
python -m pip install -e ".[build]"
python scripts/build_windows.py     # or: nox -s build
```

PyInstaller freezes Jarvis into `build\windows\dist\jarvis\` (`jarvis.exe` plus its support files). The script checks
that `jarvis.exe` starts, then Inno Setup packs the folder into `dist\Jarvis-Setup-<version>.exe`
(`packaging/windows/jarvis.iss`).

CI runs on every push (`.github/workflows/ci.yml`):

- **Linux (Python 3.11 and 3.13):** lint, mypy, unit tests and integration tests.
- **Windows:** the same tests, plus a desktop end-to-end run (`scripts/ci_windows_e2e.py`) on a real Windows runner:
  - Jarvis downloads FFmpeg itself.
  - It records the desktop with each capture method.
  - A simulated **Alt+F8** press must produce a clip.
  - Killing Jarvis must also end FFmpeg.
  - `jarvis selftest` runs, and its report is kept as a build artifact.
  - Hosted runners have no GPU, so NVENC is only checked on your PC by `jarvis selftest`.
- **Windows setup program:** CI builds `Jarvis-Setup-<version>.exe` and installs it silently, without administrator
  rights. The installed `jarvis.exe` downloads FFmpeg and passes the same end-to-end checks. CI then uninstalls it and
  checks that the program, the PATH entry and the shortcuts are gone. The setup program is uploaded as the
  `jarvis-windows-setup` artifact.

## Roadmap

1. ✅ Config system, FFmpeg replay buffer, save with a hotkey (command line)
2. Desktop audio and microphone tracks, in sync
3. Voice trigger with Vosk (offline, restricted grammar) on the shared microphone stream
4. Tray app and full settings window
5. Clips browser, notifications, profiles, first-run wizard
6. Optional Whisper verification and OBS backend. The setup program (PyInstaller + Inno Setup) already exists; see
   [Install](#install-setup-program).
