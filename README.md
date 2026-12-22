# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Couchdive

Couchdive is a fork of [Joyride](https://github.com/fundotinc/joyride), fun.inc's experimental Android port of OpenAI's Skydive, adapted for **Android TV and Google TV**. You talk to it, and it drives your TV with the same controls as the remote: it opens apps, searches, moves through menus, plays and pauses, and changes the volume.

It was built and tested on a TCL QM851G (Google TV, Android 14, 32-bit ARM), and also works on an Onn 4K Pro box (Android 14, Amlogic chip). It needs Android 11 or newer. Couchdive still works on phones; the TV changes only switch on when Android reports a TV (the `leanback` feature).

Like Joyride, Couchdive needs access to OpenAI's Skydive, which is currently available to **ChatGPT Pro** users in supported regions outside the EU, Switzerland and the UK. See the [OpenAI announcement](https://openai.com/index/meet-skydive/) for full eligibility criteria.

## What's different from Joyride

### Remote control and setup
- **Sign in from your phone.** The TV shows a QR code and a short code (the same device-code sign-in the Codex CLI uses) instead of opening a Google or ChatGPT sign-in page, which doesn't work with a remote.
- **Setup that fits the TV.** After sign-in, setup turns on app access, checks that the microphone can hear you from your seat (nothing is saved or sent), shows which remote button starts a session, and lets you choose how the AI sees playing video. The capture chip can be chosen only on TVs that have it. Everything after sign-in can be skipped, and **⚙ → Set up again** repeats it.
- **Settings page.** The cog (**⚙**) on the home page opens every option with its current value. **About this TV** lists the hardware that matters to Couchdive, which is useful for comparing TVs.
- **No tear animation.** The opening "unwrap" gesture needs a touchscreen, so the package starts already open.
- **D-pad navigation.** Every button can be focused and shows a focus ring, and each page starts with something selected.
- **TV launcher support.** Couchdive appears in the TV's app list with a proper 320×180 banner. Widget and Quick Settings options are hidden, since TVs have neither.
- **The Discord link is gone.**

### Starting sessions with a remote button
- Press **Info** on the remote to start a session on top of whatever you're watching, and press it again to stop. The session starts without opening Couchdive, without a screen-sharing prompt and without going Home. Starting from Couchdive's own **Start** button goes Home first, because the AI can't use Couchdive's own screen.
- To use a different button, choose **⚙ → Remote button**, then press the button you want. Navigation keys (arrows, Select, Back, Home, volume and power) can't be chosen. Buttons the TV keeps for itself, such as the mic button and most streaming-app buttons, never reach Couchdive; if nothing happens, try another one. **Turn off** disables the button.
- The remote's mic button can't be used: the TV sends it straight to Google's assistant, and only a full voice assistant app can replace that.

### Ripcord: your phone as the microphone
If the TV has no microphone, or it can't hear you from the sofa, an Android phone (Android 11 or newer) can be the microphone. The phone uses **Ripcord**, a separate, tiny app that only connects to a TV. The TV carries a copy and hands it out itself.

1. On the TV, choose **⚙ → Phone as microphone**, or **Use my phone instead** when setup checks the microphone. The TV shows two QR codes.
2. Scan **1. Get Ripcord** with the phone's camera to download the app, and let the browser install it. Skip this if the phone already has it.
3. Open Ripcord, tap **Scan the code** and point it at **2. Connect**. Tap the picture to zoom in from across the room.

The phone's own camera can read code 2 as well: it opens a page from the TV with a **Connect with Ripcord** button.

From then on, open Ripcord and tap **Start** to talk. It keeps listening with the phone's screen off, until you tap **Stop** on the phone, or stop the session on the TV. Only the TV needs to be signed in, and it has to be on.

- **Same network.** The phone and the TV must be on the same home network. A VPN on either one, or guest Wi-Fi, can keep them apart.
- **Short dropouts are fine.** The phone reconnects by itself for about 10 seconds, and finds the TV again if its address changed. After that the session ends.
- **Privacy.** Sound goes straight from the phone to the TV, encrypted, and then to OpenAI like the TV's own microphone. Code 2 holds the key that lets a phone in, so anyone who scans it can start sessions on this TV. **Forget phones** changes the key and shuts out every phone paired before.
- **The download isn't encrypted.** The TV only offers it while the codes are on screen, but someone already on your network could swap the file. On a network you don't trust, install **Ripcord.apk** from the [latest release](https://github.com/chrispalla129/couchdive/releases/latest) instead. Use the one from the same place as your Couchdive: Android won't install a copy signed with a different key over it.

### Android 11 and 12
Android 13 added the remote buttons Couchdive presses, so on Android 11 and 12 it presses them through Android's debugging connection instead. Setup explains this and asks once: turn on USB debugging in the TV's Developer options, then choose **Allow** on the TV. This gives Couchdive's own key the same powerful access as the capture chip does (below). The TV must also accept debugging on network port 5555; if it doesn't, run `adb tcpip 5555` from a computer, again after each restart.

Without it, Couchdive can't control apps that draw their own screens, such as YouTube; in others it can still move between items and open them. This was tested on Google's Android TV emulators for 11 and 12, not yet on a real TV with those versions.

### How the AI controls the TV
- **Keys only, no clicks.** TV apps report unreliable item positions, so a click could select the wrong tile. Clicks are refused and the AI is told to use the remote keys: arrow keys move the remote's focus, Return presses Select, Escape is Back and the Home key goes to the TV home screen. It's told to send counted arrow presses together, and to spell on an app's own letter grid when there's no real text field.
- **Scrolling uses the list, not swipes.** TVs ignore touch swipes, so a scroll scrolls the list under the pointer through accessibility, or moves one step with the arrow keys.
- **Waits for the screen to settle.** After each batch of actions, Couchdive reports back only once a picture taken at least 0.4 s after the last action has arrived (up to 1.5 s), so the AI doesn't act on a screen that hasn't caught up.
- **The AI is told it's on a TV.** OpenAI's service only offers a macOS profile, so at the start of each session Couchdive sends a short note explaining the remote controls and listing your installed apps.
- **TV tools.** TV sessions declare their own function tools to Skydive (`session.tools`), which the app answers: `tv_open_app` opens an installed app by name, `tv_volume` changes the volume (Android forwards it to an HDMI soundbar), `tv_media` plays, pauses or skips, `tv_app_search` opens an app's own search results without its letter grid (SmartTube through a YouTube search link; other apps through their search screen, where they have one), and `tv_read_screen` returns the app's readable text with the highlighted item marked (password fields are left out). Play and pause each do only one thing, so the AI can't fight a pause you made with the remote, and it's told to leave alone anything it didn't do.
- **What's playing.** `tv_media` can also say what's playing and where it is, jump to a time, and skip by seconds, in apps that report it to Android. Allow it under **⚙ → What's playing**. If your TV has no screen for that, run `adb shell cmd notification allow_listener io.github.chrispalla129.couchdive/inc.fun.joyride.skydive.MediaListener`.
- **Web search without the browser.** `web_search` searches OpenAI's cached copy of the web, which is quicker but can be out of date; `live_web_search` reads pages live, for news, scores, weather and schedules. Both go through the Codex endpoint on your ChatGPT sign-in with Codex's fast model, return a short text answer the AI repeats in its bubble, and count against your ChatGPT usage. "Searching the web..." shows while one runs; searches take about 4–5 seconds. **⚙ → Fast web search** asks for priority processing, which is faster but uses up your usage faster. Off by default.
- **Your remote wins.** A press on the real remote during a session cancels the AI's queued actions. (The protocol's `computer.input.nack` would also tell the AI, but the service rejects it from this client.)
- **Spotlight still works.** Cmd+Space, then an app's name, opens that app with nothing shown on screen. It also takes `volume up 3`, `volume down 2`, `mute`, `unmute`, `play` and `pause`, in case the AI skips the tools.

### Keeping video smooth
Screen sharing made video stutter badly on the test TV, so on TVs Couchdive sends 1920×1080 pictures instead of mirroring the screen (phones send 540p). In menus these are ordinary accessibility screenshots, about 3 a second.

While something plays, an ordinary screenshot can freeze the video. On the test TV the processor has to unpack a whole video frame for each one: about 0.1 s for 1440p and 0.5 s for 4K. Afterwards the video app skips frames for up to a second to catch up with its sound. TVs differ, so Couchdive uses the best way each one supports and steps down by itself if one stops working:

| | How the AI sees a playing video | Used when |
|---|---|---|
| 1 | **Capture chip:** about 3 new pictures a second at 1280×720. No freezes in 14 s of 4K 60 fps video. | A TCL TV with the capture library, once you turn it on (below) |
| 2 | **Screenshots:** about 3 a second | The TV answers a screenshot within 50 ms during video |
| 3 | **Still picture:** the last picture is resent, with a new one every 30 seconds, after each action and when the AI asks | Everything else |

Setup asks which one to use, and **⚙ → Pictures during video** changes it later. *Capture chip* uses 1, *Screenshots* always uses 2, *Still picture* always uses 3, and *Automatic* (the default) measures the TV and picks 2 or 3. If video stutters during a session, choose *Still picture*. When the capture chip can't be used, for example for copy-protected video, Couchdive falls back to the last other choice you made.

*Capture chip* is greyed out unless the TV has TCL's capture library (`libthal_display.so` in `/system_ext/lib` or `/vendor/lib`). Having the library doesn't prove the chip works, so Couchdive takes a test picture before turning it on. Only Android's debugging user may use that hardware, so:
1. Turn on USB debugging in the TV's Developer options. The TV must also accept debugging on network port 5555, as the test TV does, even after a restart.
2. Choose **Capture chip**, then **Turn on**, and when the TV asks, tick "Always allow" and choose **Allow**.

This gives Couchdive's own key debugging access to the TV, which is powerful: it can run any adb command. Couchdive uses it to take pictures with a small helper ([`kernel/tvcapture`](kernel/tvcapture/tvcapture.c)) and to let itself start after a restart. Choosing another option deletes the key. To also remove it from the TV's list, choose **Revoke USB debugging authorisations** in Developer options; that removes your computers too.

**Other TVs.** The capture chip has only been tested on the TCL QM851G. The Onn 4K Pro has none; its screenshots took 42–90 ms during video, so *Automatic* mostly used the still picture there. The library is TCL's, but the hardware service under it is MediaTek's, so TVs from other brands with a MediaTek chip may have it too. [SharpCapture](https://github.com/08Robfin/SharpCapture) uses MediaTek's capture on a Sharp Google TV, also through adb and without root, but with a different program. Couchdive would need its own support for each such TV; until then they use 2 or 3. If **About this TV** says a TV has MediaTek's capture hardware that Couchdive can't use yet, it's a good candidate.

The capture chip may not work on other TCL TVs, and 2 hasn't been tried on a TV that is reliably fast enough for it. `adb logcat -s Couchdive` shows which one is in use, on lines starting with `Pictures:`.

Couchdive also shows a still pointer instead of an animated one, and turns off WebRTC's echo canceller, which had nothing to cancel because Couchdive never plays audio.

### When the AI doesn't answer
Voice and pictures share one connection to OpenAI. In one test session it collapsed from 4,000 to 30 kbps for about 40 seconds, and the AI did nothing in that time. So Couchdive now:
- **puts voice first:** voice is marked as high priority and pictures are limited to 2 Mbps (previously 4). This helps when pictures crowd out your voice, not when the internet connection itself drops;
- **says so on screen:** "Weak connection. I might not hear you." appears when the connection drops below 100 kbps or loses at least 10% of your voice for 2 seconds, and another message appears once it has been good for 5 seconds;
- **keeps a log** of the connection, microphone loudness and what kind of thing the AI sent, because a TV can overwrite its own log within minutes. To read it:
  ```sh
  adb shell cat /sdcard/Android/data/io.github.chrispalla129.couchdive/files/couchdive.log
  ```
  It never contains audio, what you said or the AI's replies, but it does include web searches, names of apps the AI opened and keys it pressed. It stays on the TV, and older lines are dropped at about 256 KB (one previous file is kept).

### Video encoder
On TVs, Couchdive always encodes its pictures with Android's software H.264 encoder. The TCL's MediaTek chip offers apps no hardware encoder. The Onn 4K Pro's Amlogic chip has one, but it labels its video plain Baseline instead of the Constrained Baseline that WebRTC offers, and the AI never answered in a session that used it. At 3 pictures a second the software encoder keeps up easily (about 0.1 s each on the Onn).

## Install

1. Download **Couchdive.apk** from the [latest release](https://github.com/chrispalla129/couchdive/releases/latest). It works on every supported TV; the release page explains the smaller versions.
2. Enable network debugging on the TV, then install it from a computer:
   ```sh
   adb connect <tv-ip>:5555
   adb install -r Couchdive.apk
   ```
3. Open **Couchdive** from the TV's app list and sign in with your phone.
4. Follow the setup steps. The first turns on **Couchdive Controls** in the TV's Accessibility settings. Android blocks this for apps installed outside the Play Store, and Google TV may not show the usual "Allow restricted settings" option. If so, allow it over adb first:
   ```sh
   adb shell appops set io.github.chrispalla129.couchdive ACCESS_RESTRICTED_SETTINGS allow
   ```
5. Press **Start**, or the Info button, and start talking.

During a session, Couchdive shares screenshots and microphone audio with OpenAI. Sessions end automatically after 10 minutes.

## TCL TVs

TCL's startup manager (`TclAppBoot`) blocks apps from waking up in the background. Two consequences:
- Accessibility services, including Couchdive Controls and launchers like Projectivy, can stay off after a restart even though Settings shows them on. Turning on **Capture chip** fixes this for Couchdive. For any other app, or without the capture chip, run this once with the app's package name:
  ```sh
  adb shell "cmd appops set io.github.chrispalla129.couchdive AUTO_START allow; cmd appops write-settings"
  ```
  Some older TCL firmware calls it `APP_AUTO_START`.
- Avoid `adb shell uiautomator dump` and force-stopping apps that have accessibility services (including launchers like Projectivy). Both disconnect the services, and the startup manager may stop them from reconnecting.

## Known limitations
- On the Onn 4K Pro (Amlogic), most video is black in screenshots even when it isn't copy-protected, because the chip keeps the decoded picture to itself. In a test there, H.264 at 1080p was visible, while VP9 and AV1 were black at every size. In SmartTube, either turn on **Settings → Player → Developer options → Codec selection: prefer avc over vp9** (1080p at most), or **Ambilight/Aspect ratio/Video scale/Screenshots fix** with videos at 1440p or lower. With the fix, apps draw video at 1080p on this box anyway, and a bare test player showed 57–59 of 60 frames a second at 1080p and 1440p but only 41 at 4K.
- Copy-protected video (Netflix, for example) shows up black in screenshots, and the capture chip refuses it, so the AI can't see it.
- Couchdive can't tell when the AI is thinking, because OpenAI's service sends no signal for it.
- The AI sees about 3 pictures a second at best, so its picture can be up to a third of a second old after each action. With *Still picture* it can be up to 30 seconds old while a video plays, unless the AI asks for a new one.

## Develop

You need JDK 21, Android SDK 37 and Build Tools 37.0.0, with `JAVA_HOME` and `ANDROID_HOME` set. Work happens on the `tv` branch; `main` holds what's released.

```sh
./gradlew assembleDebug testDebugUnitTest   # debug build and unit tests
node --test tests/*.test.mjs                 # protocol tests
./gradlew assembleTv                         # optimized TV build, with Ripcord inside
./gradlew :ripcord:assembleRelease          # only the phone app
scripts/build-tvcapture.sh                   # rebuilds the capture helper; needs clang, not the NDK
```

To try a build on a TV, run `adb install -r app/build/outputs/apk/tv/app-tv.apk`. The `tv` build is minified and not debuggable, which makes it noticeably faster on TV hardware. Development builds use the debug signing key and the app ID `inc.fun.joyride.debug` (Joyride's, because changing it would lose existing sign-ins and permissions), so they install next to a release instead of over it. Use that ID in the commands above for a development build.

## Release

GitHub builds, tests, signs and publishes a release for every version tag:

1. Set `appVersion` in `gradle.properties`, add a matching section to `CHANGELOG.md`, and merge `tv` into `main`.
2. Tag it: `git tag v0.2.0 main`, then push the tag.

To only build the APKs, run the **Release** workflow by hand from the Actions tab, or `scripts/release.sh` on a computer with the key.

Releases need one signing key, created once with `scripts/make-release-key.sh --github`. Back it up: without it, updates can't install over existing copies.

The debug build can be profiled with `simpleperf`; the `tv` build can't.

---

Based on [Joyride](https://github.com/fundotinc/joyride) by [fun.inc](https://fun.inc/). [MIT License](LICENSE). Not affiliated with OpenAI, fun.inc or TCL.
