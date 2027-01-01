# Luna Station

[![Discord](https://img.shields.io/badge/chat-Discord-5865F2?logo=discord&logoColor=white)](https://discord.com/invite/zCP5wZm5VZ)

An Android app that turns a phone or tablet into a room device for
[Luna](https://github.com/fswolf/luna-local-agent): her portrait on the screen, a microphone
to talk to her and a speaker for her voice. Put an old tablet on a stand in the kitchen and
you can talk to her there, see her react, and hear her answer in that room. Think of an
Echo Show, but open source and talking only to your own PC.

Luna does all the thinking on your own PC or server. The app is only the screen, the mic and
the speaker, and it talks to Luna over your home network, never the internet. A phone or
tablet runs it today; other hardware (a Pi with a touchscreen, say) can follow later.

<p align="center">
  <img src="docs/screenshots/chat.png" width="200" alt="The Chat view: her reply as text, with the paperclip in the text box and the mic">
  <img src="docs/screenshots/portrait.jpg" width="200" alt="The Portrait view: her 3D portrait, her words as she speaks them, and the talk button">
  <img src="docs/screenshots/menu.jpg" width="200" alt="The menu under her emblem: the connection, Settings, Forget this PC and Exit">
  <img src="docs/screenshots/settings.png" width="200" alt="Settings: the connection and her certificate, keeping the screen on, which view to open in">
</p>

**Status:** early. Pairing, typing, talking and the Chat view were tested on a Samsung phone
against the test station in `tools/`. The Portrait view and a real Luna are the next round
of testing.

## What you need

- **Luna** running on your PC, with **Relay stations** switched on in her settings page.
  The Portrait view needs a Luna recent enough to serve the portrait to stations.
- **A phone or tablet** on the same Wi-Fi, with Android 11 or newer. Amazon Fire tablets on
  Fire OS 8 work too: the app needs no Google Play services.
- **Open ports** on the PC if its firewall blocks them (8793 and 8794 by default). On Fedora:

  ```bash
  sudo firewall-cmd --permanent --add-port=8793-8794/tcp && sudo firewall-cmd --reload
  ```

## Installing

[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="80">](https://f-droid.org/packages/imbored.luna.station)

**From F-Droid:** search for "Luna Station" in the F-Droid app, or tap the badge. Updates arrive
there by themselves, usually a few days after a release here.

**From GitHub,** as an APK file:

1. Get the APK: download `luna-station-<version>.apk` from this repo's
   [Releases](../../releases) page, or build it yourself (below).
2. Copy it to the device and open it. Android asks to allow installing from that app (Files,
   Chrome) the first time; allow it.
   - **Fire tablets:** Settings, Security and Privacy, **Apps from Unknown Sources**, then
     allow the app you're opening the APK with.
3. Or, with the device connected for debugging: `adb install app-debug.apk`.

**Pick one and stay with it.** F-Droid signs the app with its own key, so Android won't update a
GitHub copy from F-Droid, or the other way round. To switch, uninstall the app, install the other
one and pair again.

## Pairing

1. On the PC: Luna's settings page, **Relay stations**, then **Add a phone or tablet**. A QR
   code appears, with its link underneath.
2. In the app: **Scan the code**. The camera is asked for only at that moment and only reads
   the QR code. No camera, or it won't focus? **Type it instead**: the PC's address and the
   code from the link (or paste the whole link).
3. The app fetches Luna's own certificate from the PC and pairs. From then on it talks to her
   over HTTPS and trusts that certificate and nothing else. Nothing has to be installed in
   Android's settings.

A pairing code works once, for 15 minutes. A paired device stays paired, through restarts of
the app, the device or Luna, until you forget it.

Tap her emblem at the top left for the menu: the connection, **Settings** (her certificate's
fingerprint, keeping the screen on, which view to open in) and **Forget this PC**. To compare the
fingerprint on the PC:

```bash
openssl x509 -noout -fingerprint -sha256 -in ~/.config/ai-voice/station/luna-ca.crt
```

Forgetting clears the pairing on the device only; to remove the device from Luna too, use
**Unpair** on her settings page.

## Using it

The switch at the top picks the view. Both are the same conversation, so switching while she
answers doesn't interrupt her.

**Chat:** your words on the right, hers on the left.

- **Type:** write in the box and tap the send arrow (or the keyboard's Send).
- **Talk:** tap the mic and speak. It sends by itself after a short pause, or tap the mic again
  to send. The mic is only on while you're talking.
- **Her reply** fills in as she writes it, and her voice plays sentence by sentence.
- **Attach:** the paperclip sends her a picture or a document (text, Markdown, PDF) with your
  message, one at a time. It shows up when your Luna can take files, and pictures only when she
  has a model loaded that can see them. The file is used for that answer and not kept.
- **Stop:** while she answers, her reply shows a stop button. The reply so far stays, marked
  "stopped".
- **Her questions** (writing a file, running a command) show up with Allow and Deny.
  Unanswered for two minutes is a no.

**Portrait:** her portrait, the same one the PC shows, full screen, with one big talk button and
her words underneath. Her mouth moves with the voice playing on the device. The 3D is drawn by the
device itself, so a slow tablet may struggle with it; Chat costs almost nothing.

**Room station or phone:** Settings, **Used as**, says what the device is for.

- **Room station** stays in one room, for whoever is there. The chat shows only what's said on
  it. If the PC allows it (the device's switches on Luna's settings page, **Relay stations**),
  its front camera takes one picture when someone starts talking, so Luna knows who it is, and
  one when she asks to look. A **Camera** mark shows at the top while it's in use.
- **Phone** is yours and goes with you. If the PC's **Chat** switch is on for it, the chat shows
  your whole conversation with Luna, what was said at the PC and on other stations too, with
  where each line came from. Scroll up for older lines. The camera isn't used for her.

Both only work while the app is on screen.

## Privacy

- The app only ever talks to the PC it paired with, on your home network.
- The pairing token is encrypted with a key kept in the Android Keystore, and app backups are
  off, so it never leaves the device. The Portrait page needs it as a cookie, which Android's
  web view keeps in the app's private storage while the portrait is open. It's deleted when the
  portrait closes, when you forget the PC, and when the app starts.
- The portrait's 3D model and pictures are kept in the app's cache, so opening it again within the
  hour is quick. Forgetting the PC deletes them.
- The conversation isn't stored on the device; closing the app clears it. In Phone mode it's
  fetched again from the PC when the app opens.
- The camera scans the pairing code. On a Room station it also takes single pictures for Luna,
  only when the PC's switches for that device allow it, and always with the Camera mark showing.
  Pictures go to your PC and nowhere else. It never films, and never runs in Phone mode.
- QR codes are read on the device (with ZXing); no Google services, no analytics.

## Testing without Luna

`tools/fake_station.py` stands in for Luna's station server: same pairing, same turns, canned
replies and beeps instead of her voice, and a plain stand-in page for her portrait. It saves
what the device recorded, so you can hear what the mic actually sent.

```bash
python3 -m venv .venv
.venv/bin/pip install cryptography segno      # segno only draws the QR code in the terminal
.venv/bin/python tools/fake_station.py
```

Pair with the QR it prints. Type `ask` for a permission question, `slow` for a long reply to
try Stop on, `error` for a failed turn, or `look` to have it ask a Room station for a picture
(pictures are saved next to the recordings). Type `pc: hello` in its terminal to add a line as
if said at the PC, for Phone mode's chat sync. `--no-camera` and `--no-chat` turn the PC's
switches off. It has its own certificate, so to go back to the real
Luna: Forget this PC, then pair with her again.

## Building

- **Android Studio:** File, Open, pick this folder, let Gradle sync, then Run. If the API 37
  SDK platform isn't installed, the sync offers to install it.
- **Command line:** `./gradlew assembleDebug`. The APK lands in
  `app/build/outputs/apk/debug/`.
- **Tests:** `./gradlew testDebugUnitTest` (pairing links, certificate checks, WAV files, when
  the mic stops listening).
- **Releases:** GitHub builds and signs the APK from a version tag; how to set that up is in
  [tools/ci/README.md](tools/ci/README.md).

## A warning about Anthropic

Anthropic is actively sabotaging independent AI projects and researchers. While building this one,
every attempt to switch to a higher model for different parts of the work was blocked. Every time I
worked on a security-related section, I was blocked again. Patch training work was actively blocked
for any model higher than Opus 5.5. The quality of their agent's output also steadily declined as
the project progressed.

Anthropic documents this in its own help center: a narrow set of requests, including cybersecurity and frontier LLM development, is switched to an older model or blocked outright ([Why Claude switched models in your conversation](https://support.claude.com/en/articles/16049681-why-claude-switched-models-in-your-conversation-with-opus-models)).

If you're building something similar, I recommend [DeepSeek](https://www.deepseek.com) instead. It's a
paid service too, but it has worked a lot better for me than Anthropic's.

Luna runs on your own hardware with the model you choose, so no one else gets to decide what you're
allowed to do with it.

## Community

Questions, ideas, or a station of your own to show off? Come say hi on
[Discord](https://discord.com/invite/zCP5wZm5VZ), the same server as Luna's. Feature ideas are welcome
there too; bugs still go in the [issues](https://github.com/fswolf/luna-station-android/issues).

## Details

- **Package:** `imbored.luna.station`
- **Runs on:** Android 11 and newer (Fire OS 8 included).
- **Built with:** Kotlin, Jetpack Compose, CameraX, ZXing, Android Gradle plugin 9.3.1,
  Gradle 9.5.0.

Licence: MIT.
