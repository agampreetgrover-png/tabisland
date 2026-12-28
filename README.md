# Tab Island

A Dynamic Island–style overlay for Android. Tab Island draws a black pill around the front camera that shows music, calls, messages, timers, navigation, downloads and system events, and it can replace the system's heads-up pop-ups.

It is measured from the phone's real camera cutout and moves with spring physics, so it sits on the hole instead of floating near it.

<p>
  <img src=".impeccable/review/phone.png" width="240" alt="Settings screen with the idle island showing album art and a sound wave">
  <img src=".impeccable/review/call.png" width="240" alt="Incoming call from Rahul expanded on the island">
  <img src=".impeccable/review/msg.png" width="240" alt="A message from Mom expanded on the island">
</p>

## Features

- **Two at once:** a second activity waits in its own bubble beside the pill. It shows the time left, minutes or progress. Tap it to swap, hold it to pause or resume music and timers or turn off the flashlight, or swipe the pill sideways to cycle.
- **Calls:** incoming, outgoing and in-progress, with answer and decline buttons. A call in progress opens into a card with its timer and the mute, speaker and hang up buttons your dialer offers.
- **Messages:** expand into a card with reply actions. New ones queue instead of replacing each other.
- **Music:** from any player, with cover art, seeking, the player's like button and an audio output switcher.
- **One-time codes:** a code in a notification becomes a pill with a one-tap Copy, gone after a minute. Never on the lock screen. Android 15 and newer need the extra step below.
- **Copied text (off by default):** a brief chip to share or clear what you just copied (Android 13+).
- **Cricket and trips:** a live score, or a cab or train with its minutes, number plate, platform and delay. Tap for the full details.
- **Live activity:** timers (several at once, the soonest first), navigation, screen recording, downloads, deliveries with their arrival time, and the flashlight.
- **In use:** hotspot, microphone and camera.
- **Charging:** time to full, fast charging, and an optional reminder to unplug at 80% or 85%.
- **Quick tools:** swipe down on the idle pill, or double-tap it, for flashlight, ring/vibrate/silent, Bluetooth settings and Do Not Disturb, plus an optional Recorder button.
- **Recent activity:** the last 20 calls, timers, alarms, deliveries, copied codes and notifications, by name and time only. Open it from the settings or, with quick tools on, by holding the idle pill.
- **Quiet when you want it:** hide the island in apps you choose, and let Do Not Disturb hold back charging, copied text, cricket and song pop-ups. Calls, alarms and timers still come through.
- **System:** low battery and ringer changes.
- A settings screen that previews every style on demand, turns each feature on or off, and lets you drag and pinch the island to fit your camera.

## Requirements

- Android 12 (API 31) or newer
- A phone with a centred hole-punch camera works best. It was built and tested on a Pixel 9a.

## Build

```sh
./gradlew assembleDebug   # APK lands in app/build/outputs/apk/debug/
./gradlew installDebug    # or install straight to a connected phone
./gradlew test            # unit tests
```

The only dependency beyond the Android SDK is AndroidX Palette, which picks the album art's colour. It is plain Kotlin with Android Views, with no XML layouts, Compose or Material library.

## Setup

Open Tab Island and follow its three steps:

1. **Accessibility:** turn on Tab Island so it can draw the island.
2. **Notification access:** lets it see music, calls and notifications.
3. **Replace system pop-ups (optional):** run this once from a computer:
   ```sh
   adb shell pm grant com.tabisland android.permission.WRITE_SECURE_SETTINGS
   ```
   To get the system pop-ups back:
   ```sh
   adb shell settings put global heads_up_notifications_enabled 1
   ```

Two more things are optional:

- **One-time codes on Android 15 and newer:** Android hides notifications with codes in them from apps like this one. This lets Tab Island read every notification Android treats as sensitive, not only codes:
  ```sh
  adb shell cmd appops set com.tabisland RECEIVE_SENSITIVE_NOTIFICATIONS allow
  ```
  Then turn notification access off and on again. To undo it, use `default` instead of `allow`.
- **Silent mode in the quick tools:** needs Do Not Disturb access. The settings screen has a row for it. Android turns Do Not Disturb on along with it, and off again when you leave silent. While Do Not Disturb is on for another reason, the button opens the sound settings instead.

Don't force-stop the app. Android switches off its accessibility service when you do, and you'll have to turn on step 1 again.

## Privacy

Tab Island reads your notifications so it can show them on the island. It has no internet permission, so nothing it reads leaves the phone. The recent activity list is kept in memory only, without message text or codes, and a restart clears it. The clipboard is read only when you tap Share.

## Project docs

- [PRODUCT.md](PRODUCT.md): what the app is for and its principles
- [design.md](design.md): the design system (colours, type, motion)

## License

[MIT](LICENSE). The demo caller photo (`app/src/main/res/drawable-nodpi/demo_caller.jpg`) is a stock image under the [Unsplash License](https://unsplash.com/license), not MIT.

"Dynamic Island" is a trademark of Apple Inc. This project is not affiliated with Apple.
