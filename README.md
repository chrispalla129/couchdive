# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Joywatch

Joywatch is a fork of [Joyride](https://github.com/fundotinc/joyride), fun.inc's experimental Android port of OpenAI's Skydive, adapted for **Android TV and Google TV**. You talk to it, and it drives your TV with the same controls as the remote: it opens apps, searches, moves through menus, plays and pauses, and changes the volume.

It was built and tested on a TCL QM851G (Google TV, Android 14, 32-bit ARM). Joywatch still works on phones; the TV changes only switch on when Android reports a TV (the `leanback` feature).

Like Joyride, Joywatch needs access to OpenAI's Skydive, which is currently available to **ChatGPT Pro** users in supported regions outside the EU, Switzerland and the UK. See the [OpenAI announcement](https://openai.com/index/meet-skydive/) for full eligibility criteria.

## What's different from Joyride

### Remote control and setup
- **Sign in from your phone.** The TV shows a QR code and a short code (the same device-code sign-in the Codex CLI uses) instead of opening a Google or ChatGPT sign-in page, which doesn't work with a remote.
- **No tear animation.** The opening "unwrap" gesture needs a touchscreen, so the package starts already open.
- **D-pad navigation.** Every button can be focused and shows a focus ring, and each page starts with something selected.
- **TV launcher support.** Joywatch appears in the TV's app list with a proper 320×180 banner. Widget and Quick Settings options are hidden, since TVs have neither.
- **The Discord link is gone.**

### Starting sessions with a remote button
- Press **Info** on the remote to start a session on top of whatever you're watching, and press it again to stop. The session starts without opening Joywatch, without a screen-sharing prompt and without going Home.
- To use a different button, choose **••• → Remote button**, then press the button you want. Navigation keys (arrows, Select, Back, Home, volume and power) can't be chosen. Buttons the TV keeps for itself, such as the mic button and most streaming-app buttons, never reach Joywatch; if nothing happens, try another one. **Turn off** disables the button.
- The remote's mic button can't be used: the TV sends it straight to Google's assistant, and only a full voice assistant app can replace that.

### How the AI controls the TV
- **Keys only, no clicks.** TV apps report unreliable item positions, so a click could select the wrong tile. Clicks are refused and the AI is told to use the remote keys: arrow keys move the remote's focus, Return presses Select, Escape is Back and the Home key goes to the TV home screen. It's told to send counted arrow presses together, and to spell on an app's own letter grid when there's no real text field.
- **Scrolling uses the list, not swipes.** TVs ignore touch swipes, so a scroll scrolls the list under the pointer through accessibility, or moves one step with the arrow keys.
- **Waits for the screen to settle.** After each batch of actions, Joywatch reports back only once a picture taken at least 0.4 s after the last action has arrived (up to 1.5 s), so the AI doesn't act on a screen that hasn't caught up.
- **The AI is told it's on a TV.** OpenAI's service only offers a macOS profile, so at the start of each session Joywatch sends a short note explaining the remote controls and listing your installed apps.
- **TV tools.** TV sessions declare their own function tools to Skydive (`session.tools`), which the app answers: `tv_open_app` opens an installed app by name, `tv_volume` changes the volume (Android forwards it to an HDMI soundbar), `tv_media` plays, pauses or skips, `tv_app_search` opens an app's own search results without its letter grid (SmartTube through a YouTube search link; other apps through their search screen, where they have one), and `tv_read_screen` returns the app's readable text with the highlighted item marked (password fields are left out). Play and pause each do only one thing, so the AI can't fight a pause you made with the remote, and it's told to leave alone anything it didn't do.
- **Web search without the browser.** `web_search` searches OpenAI's cached copy of the web, which is quicker but can be out of date; `live_web_search` reads pages live, for news, scores, weather and schedules. Both go through the Codex endpoint on your ChatGPT sign-in with Codex's fast model, return a short text answer the AI repeats in its bubble, and count against your ChatGPT usage. "Searching the web..." shows while one runs; searches take about 4–5 seconds. **••• → Fast web search** asks for priority processing, which is faster but uses up your usage faster. Off by default.
- **Your remote wins.** A press on the real remote during a session cancels the AI's queued actions. (The protocol's `computer.input.nack` would also tell the AI, but the service rejects it from this client.)
- **Spotlight still works.** Cmd+Space, then an app's name, opens that app with nothing shown on screen. It also takes `volume up 3`, `volume down 2`, `mute`, `unmute`, `play` and `pause`, in case the AI skips the tools.

### Keeping video smooth
Screen sharing made video stutter badly on the test TV: the GPU had to draw a second copy of the screen 60 times a second, and the TV dropped around 20 frames a second during playback. On TVs, Joywatch now:
- **sends about 3 screenshots a second** through its accessibility service instead of mirroring the screen (Android allows accessibility screenshots at most every 333 ms), at the full 1920×1080 the model reads without downscaling (phones send 540p), so small text stays legible;
- **hides its pointer overlay** after 5 seconds of inactivity, so the GPU doesn't blend a full-screen layer over the video;
- **turns off WebRTC's echo canceller**, which had nothing to cancel because Joywatch never plays audio.

With these changes, a session missed about 1 display frame in 12 seconds during YouTube playback, and Joywatch's own CPU use fell from about 65% to about 29% of one core (with the optimized `tv` build below). Moving the screenshots from 540p to 1080p raised it to about 23–44% during a session.

### Encoder fallback
Some TVs expose no hardware H.264 encoder to apps (the test TV's MediaTek chip registers only decoders), which made sessions fail with "H.264 failed". Joywatch falls back to Android's software encoder.

## Install

There are no prebuilt releases yet; build it yourself.

1. Install JDK 21, Android SDK 37 and Build Tools 37.0.0, set `JAVA_HOME` and `ANDROID_HOME`, and enable network debugging on the TV.
2. Build the optimized TV version and install it:
   ```sh
   ./gradlew assembleTv
   adb connect <tv-ip>:5555
   adb install -r app/build/outputs/apk/tv/app-tv.apk
   ```
   The `tv` build is minified and not debuggable, which makes it noticeably faster on TV hardware. It uses the debug signing key and the package name `inc.fun.joyride.debug`, so it installs over a debug build without losing your sign-in.
3. Open **Joyride** from the TV's app list and sign in with your phone.
4. Turn on **Joyride Controls** in the TV's Accessibility settings. Android blocks this for apps installed outside the Play Store, and Google TV may not show the usual "Allow restricted settings" option. If so, allow it over adb first:
   ```sh
   adb shell appops set inc.fun.joyride.debug ACCESS_RESTRICTED_SETTINGS allow
   ```
5. Press **Start**, or the Info button, and start talking.

During a session, Joywatch shares screenshots and microphone audio with OpenAI. Sessions end automatically after 10 minutes.

## TCL TVs

TCL's startup manager (`TclAppBoot`) blocks apps from waking up in the background. Two consequences:
- After installing an update, open Joywatch once before using the remote button. If **Joyride Controls** stays disconnected, turn it off and on again in Accessibility settings.
- Avoid `adb shell uiautomator dump` and force-stopping apps that have accessibility services (including launchers like Projectivy). Both disconnect the services, and the startup manager may stop them from reconnecting.

## Known limitations
- Copy-protected video (Netflix, for example) shows up black in screenshots, so the AI can't see it.
- Joywatch can't tell when the AI is thinking, because OpenAI's service sends no signal for it.
- The AI sees about 3 pictures a second, so its picture can be up to a third of a second old after each action.

## Develop

```sh
./gradlew assembleDebug testDebugUnitTest   # debug build and unit tests
node --test tests/*.test.mjs                 # protocol tests
./gradlew assembleTv                         # optimized TV build
```

The debug build can be profiled with `simpleperf`; the `tv` build can't.

---

Based on [Joyride](https://github.com/fundotinc/joyride) by [fun.inc](https://fun.inc/). [MIT License](LICENSE). Not affiliated with OpenAI, fun.inc or TCL.
