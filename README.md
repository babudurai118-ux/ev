# E.V — Autonomous Android Gemini Live Agent

Lightweight native Kotlin Android assistant (`< 70 MB` RAM) powered by **Gemini 4 Live** (`gemini-4-live`) over bidirectional WebSockets (`BidiGenerateContent`) with full `AccessibilityService` UI automation.

## Features Included
- **Gemini Live Bidirectional Audio (`AudioEngine.kt` & `GeminiLiveClient.kt`):** Streams 16kHz PCM mic audio with a local RMS noise gate (prevents token burn during silence) and plays back 24kHz PCM voice replies with instant barge-in interruption support.
- **Floating Control Orb (`EVAccessibilityService.kt`):**
  - **Single Tap:** Toggle Listen (Cyan) / Pause (Gray) — completely stops mic, foreground service, and WebSocket when paused.
  - **Double Tap:** Opens a floating keyboard input panel to type commands silently.
  - **Drag:** Move the orb anywhere on screen.
- **Autonomous UI Control Loop (`UITreeParser.kt` & Tool Handlers):** Supports `get_screen_state`, `open_app`, `tap_coordinates`, `input_text`, `scroll_screen`, and `press_global` (`BACK`, `HOME`, `RECENTS`), plus keyword safety guards against accidental payment/deletion taps.
- **HyperOS Anti-Kill Protections (`MainActivity.kt` & `EVForegroundService.kt`):** Includes one-tap permissions, battery optimization exemption, MIUI/HyperOS Autostart deep-link, and automatic `su` root `deviceidle` whitelist.

## Build via Termux + GitHub Actions
```bash
unzip EV-Agent-Complete.zip -d ev-agent
cd ev-agent
git init
git branch -M main
git add .
git commit -m "Initial E.V complete build"
git remote add origin https://github.com/YOUR_USERNAME/YOUR_REPO.git
git push -u origin main
```
Download the compiled `app-debug.apk` from your repository's **Actions → Build E.V APK** artifact.
