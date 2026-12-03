# Watch

RMNG has a Wear OS app for the watch and an Android companion app for the phone. The watch app
shows the fleet, a clone's agent sessions and its host agent chat, and sends text into a session
by voice. The phone app carries the watch's traffic to the control server and posts a
notification when a clone needs you. The source is in [`watch/`](../watch): the modules
`shared`, `wear` (the watch app), `phone` (the companion) and `watchface` (the RMNG watch
face). The design is in
[`watch/design/`](../watch/design): `DESIGN.md` for motion and behavior, `TOKENS.md` and the
`mockups/` artboards for color, type and layout.

Nothing here has run on a real watch, a real phone or an emulator yet. Read
[Not tested on a device](#not-tested-on-a-device) before you rely on it.

## What it does

### The watch app

The watch app is named RMNG. A clone "needs you" when it is unread, top level and not muted, a
parent's mute covering its sub clones. That is the web app's notification filter, and the server
sends it as the summary's `attention` list.

- **Fleet.** This is the first screen. Its big number counts the clones that need you, and the line
  under it counts working and idle clones, and offline ones when there are any. Rows list the
  clones that need you first, then working ones, then the rest. Idle and offline rows show only
  their title. On the other rows, the second line is the ticket, then what the host agent is
  doing, else the session counts, else the state. Running
  operations, such as a clone being made, show their progress under the rows. Settings is at the
  end of the list, also before the watch has reached the server. Usage joins it once the watch
  has a summary, and Remote stands over the two while the summary has clones.
- **Bezel ring.** The fleet screen's edge has one arc per clone, in list order. When a clone
  starts to need you, its arc flashes and the watch plays two strong clicks with the ripple.
  Scrolling the list lights the arc of the row in focus. When the server cannot be reached, the
  ring dims and goes still, and Retry shows at the bottom edge. With no stored summary, the
  screen says "Can't reach RMNG" and the path it tried. With one, the counts stay, and a line
  under them gives the error and the summary's age.
- **Clone.** Tap a row. The clone screen has the title, state and ticket, then Sessions with the
  session counts. Under them are the host agent's activity and its last 3 messages. The buttons
  are Screenshot, Mark seen, Mute or Unmute, Show on desk and Desk remote, which opens the [desk
  remote](#desk-remote). Speak sends what you say to the host agent, as text. Show on desk asks
  first, because it switches the clone on every open desk and phone. Screenshot is off for a
  headless clone. When the clone has exactly one waiting session, Sessions opens the list and then
  that session.
- **Opening at a clone.** The tile, the complication, the RMNG watch face, the phone's "Open on
  watch" and Continue's Open start the app at a clone. The clone opens over the
  fleet, so back returns to the fleet. When the fleet is already on screen, the clone grows out
  of its card as a tap would open it. A link that asks for the waiting session opens Sessions
  over the clone too, if the summary still shows exactly one waiting session. The clone then
  fades in under Sessions instead of growing out of its card. A link that comes while the app
  shows another screen goes back to the fleet first. A clone the fleet does not have leaves the
  app on the fleet with "No clone <id>", or "No such clone" when the id cannot be a clone's name.
  Before the first summary, the link waits up to 10 seconds. After a moment it shows "Waiting
  for the fleet", and at the end "No fleet data yet". Opening another screen during the wait, or
  leaving the app, drops the link. Reopening the app from Recents does not follow its first link
  again.
- **Sessions.** One card per agent session in the clone (Claude Code, Codex or Cursor): its
  status, the tool it runs or the question it asks, and its last words. The list refreshes every
  3 seconds while it is on screen. While the screen is dimmed, it refreshes about once a minute,
  when the watch wakes the app.
- **Session.** A live transcript of one session. Speak, "Interrupt and speak" and Talk
  sit at the bottom. Quick replies show as one-tap chips while the session takes messages and is
  neither busy nor waiting, and "More replies" opens the full list. When you have scrolled up, a
  pill counts the new rows. While the session waits, its question scrolls to the top of the
  screen, and new rows or reading aloud do not move it from there. If its tmux pane is known,
  number keys follow the question in the list and Esc is the bottom button, until it stops
  waiting. "Talk it through" follows the keys. A tap on a tool row shows its result. A result over 900 characters is cut there and
  ends with Open on phone. See
  [Talking to sessions](#talking-to-sessions).
- **Voice.** Speak opens a listening screen that shows the words as they are heard. When you
  stop talking, the text goes out. "Send now" ends listening early, and Cancel drops it. After a
  miss, it offers Keyboard, and "Try again" when another try may work. A watch with no speech
  recognition service, or an app without the microphone permission, uses the system recognizer,
  then the system keyboard.
- **Double pinch.** On Wear OS 7 (API level 37) and later, Pixel Watch's one-handed double pinch
  does the one thing a screen leads with. On the fleet it opens the clone that needs you, and on
  that clone it presses Sessions, which leads to the waiting session. On a waiting session it
  starts Talk, which sends nothing. On a session that is not waiting it presses Speak, and on
  the voice screen Send now. During a call it presses Confirm on a proposal card. A wrist turn
  stays the system's back. See [Double pinch](#double-pinch).
- **Talk.** A voice call with Gemini about the open session: it explains what the session asks,
  talks it through with you, and acts on the session only after you agree. See [Talk](#talk).
- **Read aloud.** With "Auto read aloud" on, an open session or host chat screen reads new
  assistant text as it arrives and highlights the word being read. A tap stops it. On a
  session, the Talk button shows a moving equalizer while it reads. The host chat keeps its
  Read aloud button, which speaks the newest message.
- **Host chat.** The clone's host agent thread (the per-clone assistant chat in the web app).
  Tap the host agent card on the clone screen to open it. Speak sends a message. While the host
  agent works, a stop button ("Stop the host agent") ends its turn. Read aloud works as on a
  session.
- **Screenshot.** Monitor 0 of the clone as an image sized to the watch screen, or twice that on
  the Direct path. The crown and a pinch zoom, a drag pans a zoomed image, a double tap toggles
  2x, and Refresh fetches a new image. Open on phone sits left of Refresh. Swipe right to go
  back. While the image is zoomed in, the swipe can pan it instead, so double tap or turn the
  crown back to the fitted size first.
- **Open on phone.** It opens the clone in the web app in the phone's browser, at
  `<Server URL>/?clone=<clone id>`. That is the watch's Server URL, the one the phone sends, not
  the Wi-Fi URL. The web app puts the clone on the screen, as a tap on it there does, so it
  also switches the clone on every open desk. The watch shows Material's Open on phone
  dialog, "Check your phone", for 4 seconds. A tap while the phone has not answered sends
  nothing more and shows that dialog again. The watch says "No server URL" when none is set,
  and "Phone not connected" when the watch reports no reachable phone or the phone goes away
  during the launch. When the phone does not take the link within 10 seconds, or reports a
  failure, it says "Not opened" and asks you to check that the phone has a browser. The watch
  cannot tell a missing browser from other failures. When the watch cannot tell whether the
  phone is connected, it tries.
- **Usage.** Each account's 7 day window, with a second window inside it: the Fable window for a
  Claude account, the 5 hour window for a Codex account. It also shows the 7 day reset time and
  a mark where an even pace would be now. Every other account is a row below, one crown turn
  down, by 7 day use, highest first. A row has a small gauge of both windows, the account's
  label, its 7 day percentage and its 7 day reset time. The crown scrolls the rows and ticks as
  each passes the middle of the screen. A tap on a row picks that account, and the list goes
  back to the top.
- **Desk remote.** Remote on the fleet, or Desk remote on a clone, opens it. The crown steps
  through the clones, in the fleet's order, and the screen shows the clone's state and title
  large. When the crown rests on a clone for half a second, that clone goes on the desk. See [Desk
  remote](#desk-remote).
- **Settings.** Server URL, Wi-Fi URL, Transport, Quick replies, Auto read aloud, Haptics and the Voice test. See
  [On the watch](#on-the-watch).
- **Always on.** When you lower your wrist, the open screen stays up, dimmed: fills turn to thin
  outlines, rings to thin lines, and Speak and the other bottom buttons hide. A Talk call goes on. Nothing moves.
  Streams keep running, but the screen shows their news, the time and the ages only about once
  a minute, when the watch wakes the app. A dialog, such as Open on phone's, steps aside, and a
  double pinch does nothing. Raise your wrist and the screen comes back where you left it, with
  its dialog.

Haptics: a click on each press. A tick then a click when a message or an action (a key, Mark
seen, Stop, a desk remote switch) is delivered or the phone takes an Open on phone link, and a
heavy click when a send or an action fails or may not have gone out. While the app is open, each
change in the fleet has its own feel:

- A clone starts to need you: two strong clicks, at once also while the screen is dimmed.
- A clone starts working: one soft, low tick. It stays silent while the screen is dimmed,
  because the dimmed screen shows the change only at its next once a minute update.
- A clone stops working and does not need you: a swell that ends in a click. When it stops
  and needs you, you feel the two clicks instead.

These follow the "needs you" filter: a muted clone or a sub clone plays nothing. A change you
caused from the watch plays nothing either, because your send already confirmed it: the run
start after a reply, a number key or a host agent message, and the run end after Esc or the host
agent's stop, within 3 minutes. A send that failed for sure, such as a refusal or no connection,
does not count, so the clone's next change still plays. The end of a run you started still
plays. A summary that changes several clones plays one haptic, the strongest, and what changed
while the app was closed or reconnecting plays nothing.

The crown ticks as it turns a list. On a list of cards on API 36 and later, it ticks once as
each card passes the middle of the screen. On a transcript, and on API 34 and 35, it plays the
system's crown tick. Turning past the end of a list gives a bump, and a click marks the crown
moving an open session to the next or previous one. On a screenshot, the crown ticks at each
zoom step (1.4x, 2x, 2.8x, 4x and 5.7x) and bumps once at the fitted size and at 6x. On the desk
remote, it ticks at each clone and bumps once at the first and the last. On API 34 and 35 the
zoom steps and the remote's clones tick and the ends do not bump. A double pinch clicks once, as
a tap on the same button does. The Haptics setting turns them all off.

The watch builds each pattern from the vibration primitives it supports, and falls back to
plainer ones, then to the system's click, tick and double click. The app logs what the watch
supports, and the pattern each haptic plays, when it starts: `adb logcat -s RmngHaptics`.

### Tile and complication

- **Tile "RMNG fleet".** A ring with one arc per state group, the count of clones that need
  you, the working and idle counts (and offline, when there are any), and an edge button. The
  title of one clone that needs you shows above the button when it fits. On a small screen or at
  a large font size it does not, and the counts line wraps. The button is Continue when a clone
  needs you, else Open. A tap anywhere else opens the app at the clone that needs you, or at
  the first of several, and at its waiting session when it has exactly one.
- **Age line.** The top line of the tile says when the watch stored the summary: "Just now",
  "4m ago", "2h ago" or "3d ago". It counts up by itself between tile updates, and turns amber
  after 30 minutes. The phone pushes only changed summaries, so a quiet fleet ages it too.
- **Continue.** Sends "continue" to the first clone that needs you. The tile names that clone
  above the button when its title fits. A screen always names the clone and the session, and
  counts down 3 seconds, with Undo. Swiping it away also cancels. Leaving it with the side
  button, or the screen turning off, does not: the countdown runs on and sends. Then it sends
  with priority `next`, as Speak does, shows how the send went, and closes. It sends only to a
  session that waits for its next prompt: idle, and able to take messages. When the clone has a
  dialog open, or not exactly one such session, it opens the clone in the app instead, at the
  dialog's session when there is one. A failed send offers Retry and Open. Retry reads the
  sessions again and counts down again, so it too sends only to an idle session. A send that
  may have gone out offers only Open. A finished or failed screen closes when you leave it. A
  tap on Continue while an earlier screen is still open keeps that screen's countdown when it
  is for the same clone. Otherwise the earlier Continue stops before it sends, and the new one
  starts. Only the tile's own tap starts a countdown: it carries a random key the app keeps for
  this install. A launch from another app lacks the key, so it opens the clone in the app
  instead and sends nothing.
- **Complication "RMNG attention".** As short text, the count of clones that need you. As a
  ranged value, working clones out of the clones that are not offline, with the same count as its
  text. As weighted elements, the tile's ring: one segment each for the clones that need you,
  working, idle and offline, in the tile's colors, with the count as its text. As long text, the
  title of the first clone that needs you under "2 need you", or "Nothing needs you" with the
  working, idle and offline counts. Every type counts what the tile counts. A tap opens the app
  at the first clone that needs you, and at that clone's waiting session when it has exactly
  one. When none needed you at the last update, the app opens whichever clone needs you when it
  opens, or stays on the fleet.
- **Complication updates.** The watch pushes a new count, or a different first clone that needs
  you, to the watch face as soon as it stores the summary. It pushes any other change at most
  once every 5 minutes, the average rate the complications guide allows. Such a push can wait
  until the watch wakes or the app opens.

Both read the fleet summary the watch has stored. The phone pushes each changed summary while it
holds the attention stream, and the watch app writes it while the app is open. With neither, the
tile and the complication keep showing the last summary.

The watch asks the system to redraw the tile at once when who needs you changes: the count, or
the first clone that needs you. For any other newly stored summary it asks at most once a
minute, and a change inside the minute waits for the minute to end. That wait is lost if the
watch app's process ends, and the age line then shows how old the tile's data is.

### The phone app

The phone app is named RMNG Watch.

- **Relay.** The watch sends its requests and opens its event streams through the phone over the
  Wear Data Layer (the Wearable API in Google Play services). The phone makes them against the
  server with its own network, Tailscale included.
- **Attention stream.** With "Hold the attention stream" on, the phone holds
  `GET /api/watch/events`. It pushes each changed fleet summary to the watch and posts a
  notification for each clone that starts to need you.
- **Notifications.** One per clone, titled with the clone's name. The message is the agent's last
  words sized for a watch (see [Alert summaries](#alert-summaries)), else "The clone is now idle."
  or "The clone went offline.". The actions are Reply (the choices Show on desk, Mark seen,
  continue, yes and stop, or your own words), Mark seen and Mute. Android
  bridges phone notifications to a paired watch. There the actions are Reply, shown inline, Open
  on watch, Mark seen and Mute. Open on watch opens the RMNG watch app at the clone.
- **Screen.** The fleet as a ring with its counts, the stream's status, whether a watch is
  connected, and "Recent attention": the newest event of each clone, at most 8.
- **Home screen widget "RMNG fleet".** The fleet ring with the count of clones that need you
  inside it, and the time the phone stored the summary ("as of 14:32", "as of Mon 14:32" or "as
  of Nov 28"). At 2 by 2 that is all. Wider, the working, idle and offline counts stand beside the
  ring. Taller, they sit under it, as on the app's screen. A tap opens the app. The widget shows
  the summary the attention stream last stored, so with the stream off it keeps the last one. The
  phone stores a summary only when the fleet changes, so on a quiet fleet the time stays put while
  the stream runs.

## What it needs

- **A control-server with the watch routes.** The apps call `/api/watch`, `/api/watch/events`,
  `/api/hosts/:id/sessions` and the other routes in the [Agent sessions](API.md#agent-sessions)
  and [Watch](API.md#watch) sections of API.md. A server without them answers a GET on those
  paths with the web app's page (`index.html`). The phone's Test button then says the server
  "answered, but not with a watch summary. Its RMNG may predate the watch routes." The watch
  shows "Can't reach RMNG" and keeps retrying. To check a server, run
  `curl -s https://<server>/api/watch | head -c 40`. A server with the routes answers text that
  starts with `{"v":1`, and one without answers `<!DOCTYPE html>`.
- **A phone** with Android 12 (API level 31) or later and Google Play services. If the server URL
  is a `ts.net` name, the phone also needs Tailscale on that tailnet.
- **A watch** with Wear OS 5 (Android 14, API level 34) or later, paired with the phone. Both apps
  target API level 37, which is Android 17 on the phone and Wear OS 7 on the watch.
- **One package name and one signing key for both apps.** The Data Layer pairs the two apps by
  package name and signing key. Both apps are `dev.rmng.watch`. Both sign their debug and release
  builds with `watch/keystore/debug.jks`: a PKCS12 store, alias `androiddebugkey`, store and key
  password `android`. Its certificate SHA-256 is
  `65:F9:40:1B:C3:A9:31:51:E0:D7:E1:96:A6:46:C1:68:E2:39:76:B8:35:8C:CF:85:57:63:92:0E:3C:2C:6B:12`.
  An app built with another key cannot talk to these.
- **To build:** a Java Development Kit (JDK), and the Android SDK (software development kit) with
  the `platforms;android-37.1` platform. The builds here ran with JDK 21. The Gradle wrapper
  downloads Gradle 9.9.3 on its first run.
- **To install:** `adb` from the Android SDK Platform Tools, version 30.0.0 or later.

## Build

1. If `watch/local.properties` does not exist, create it with one line: `sdk.dir=<path to the Android SDK>`. Git ignores this file.
2. Build both release apps:

   ```sh
   cd watch
   export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64   # the JDK the builds here used
   ./gradlew :wear:assembleRelease :phone:assembleRelease
   ```

The APK (Android application package) files land here:

| App | Release build | Debug build |
| --- | --- | --- |
| Watch | `watch/wear/build/outputs/apk/release/wear-release.apk` | `watch/wear/build/outputs/apk/debug/wear-debug.apk` |
| Phone | `watch/phone/build/outputs/apk/release/phone-release.apk` | `watch/phone/build/outputs/apk/debug/phone-debug.apk` |

The release APKs are minified with R8 and carry a Baseline Profile, a list of the classes and
methods that Android compiles ahead of time. Both apps, debug and release, are versionCode 5,
versionName 0.3.0. The build also writes the watch's profile as a separate file,
`watch/wear/build/outputs/apk/release/baselineProfiles/0/wear-release.dm`, for the install in
[Watch over Wi-Fi](#watch-over-wi-fi).

R8 renames most classes, so a stack trace from a release build needs that build's mapping file:
`watch/wear/build/outputs/mapping/release/mapping.txt` for the watch and
`watch/phone/build/outputs/mapping/release/mapping.txt` for the phone. Keep both next to the APKs
of each build you publish. To read a trace, run
`<sdk>/cmdline-tools/latest/bin/retrace mapping.txt trace.txt`.

`./gradlew :wear:assembleDebug :phone:assembleDebug` builds the debug APKs, signed with the same
key. They are debuggable, and Android runs a debuggable app without ahead-of-time compiled code,
so judge speed on the release build.

Each watch app build also builds the [watch face](#watch-face) of the same build type and
bundles it for Watch Face Push. The build gets Google's `validator-push-cli` 1.1.0-alpha01 from
Google Maven and runs it on the face APK for the package `dev.rmng.watch`. The face then goes in
as `assets/default_watchface.apk`, and its validation token as `@string/default_wf_token` and the
manifest meta-data `com.google.android.wearable.marketplace.DEFAULT_WATCHFACE_VALIDATION_TOKEN`.
If the validator cannot be fetched or run, or the face fails one of its checks, the build still
succeeds. It logs a warning that starts with `RMNG watch face not bundled` and gives the reason.
That APK holds no face, and its Settings shows no watch face entry.

## Install

Install from any computer with `adb`. The steps use the release APKs. The menu names come from
the Android developer pages on [developer options](https://developer.android.com/studio/debug/dev-options),
[adb over Wi-Fi](https://developer.android.com/tools/adb#wireless-adb-android-11) and
[debugging Wear OS over Wi-Fi](https://developer.android.com/training/wearables/get-started/debug-wifi).
Menus can differ by device. Install the phone app first.

### Phone over USB

1. On a Pixel phone, open **Settings > About phone**. On other phones, find **Build number** with the [developer options table](https://developer.android.com/studio/debug/dev-options#enable).
2. Tap **Build number** seven times, until the phone says "You are now a developer!".
3. Open **Developer options** and turn on **USB debugging**.
4. Connect the phone to the computer with a USB cable.
5. On the phone, accept the dialog that asks to allow debugging from this computer.
6. Run `adb devices` and note the phone's serial number.
7. Install the app:

   ```sh
   adb -s <phone-serial> install -r watch/phone/build/outputs/apk/release/phone-release.apk
   ```

### Phone over Wi-Fi

The phone must be on the same Wi-Fi network as the computer.

1. Turn on developer options as in steps 1 and 2 of [Phone over USB](#phone-over-usb).
2. Open **Developer options** and tap **Wireless debugging**.
3. Allow wireless debugging on this network.
4. Select **Pair using pairing code**. Note the IP address, port and pairing code.
5. Run `adb pair <ip-address>:<port>` with that IP address and port.
6. Enter the pairing code when `adb` asks for it.
7. Run `adb devices` and look for the phone.
8. If the phone is not listed, run `adb connect <ip-address>:<port>` with the values on the **Wireless debugging** screen.
9. Note the phone's serial, the first column of `adb devices`.
10. Install the app:

    ```sh
    adb -s <phone-serial> install -r watch/phone/build/outputs/apk/release/phone-release.apk
    ```

### Watch over Wi-Fi

The watch and the computer must be on the same Wi-Fi network. A network with access point
isolation keeps them apart. If that happens, connect both to a mobile hotspot.

1. On a Pixel Watch, open **Settings > System > About > Versions**. On other watches, find **Build number** with the [developer options table](https://developer.android.com/studio/debug/dev-options#enable).
2. Tap **Build number** seven times, until the watch says "You are now a developer!".
3. Open **Settings > Developer options** and turn on **ADB debugging**.
4. Turn on **Wireless debugging**. In the dialog, select **Allow** or **Always allow on this network**.
5. Open **Settings > Developer options > Wireless debugging** and select **Pair new device**.
6. Note the **Wi-Fi pairing code**, the **IP address** and the **Port**.
7. On the computer, run `adb pair <ip-address>:<pairing-port>` with those values.
8. Enter the pairing code. `adb` prints `Successfully paired to <ip-address>:<pairing-port>`.
9. On the **Wireless debugging** screen itself, note the **IP address** and **Port**. Use these, not the ones under **Pair new device**.
10. Run `adb connect <ip-address>:<connection-port>`. The connection port usually differs from the pairing port.
11. Run `adb devices` and check that the watch is listed as `<ip-address>:<connection-port>`.
12. Install the app:

    ```sh
    adb -s <ip-address>:<connection-port> install -r watch/wear/build/outputs/apk/release/wear-release.apk
    ```

To have Android compile the watch app with its Baseline Profile during the install, install the
APK and its `.dm` file together instead. Their file names must match, as they do here:

```sh
adb -s <ip-address>:<connection-port> install-multiple -r \
  watch/wear/build/outputs/apk/release/wear-release.apk \
  watch/wear/build/outputs/apk/release/baselineProfiles/0/wear-release.dm
```

To check it, run `adb -s <ip-address>:<connection-port> shell dumpsys package dexopt | grep -A 1 dev.rmng.watch`.
The output should show `[status=speed-profile]`. After a plain `install -r`, Android compiles
with the profile only when its background optimization runs, which is likely overnight.

Pairing is needed once. Run `adb connect` again each time wireless debugging restarts or the
watch changes Wi-Fi networks. If the watch does not connect, run `adb kill-server` and then
`adb start-server`, or turn **Wireless debugging** off and on.

### Updates and a different key

`install -r` replaces an installed app and keeps its data. With the attention stream on and a
URL saved, the phone starts the stream again after an update. Release and debug builds have the
same package name and key, so a release APK installs over a debug one, and the other way, with
its data kept. If `adb` refuses the install because the installed app was signed with
another key, remove it first with `adb -s <serial> shell pm uninstall dev.rmng.watch`. That also
deletes the app's settings.

Watch app 0.3.0 has no "Agent working" Live Update. The first time it opens after an update
from 0.2, it removes what that notification left: a posted notification, its "Agent runs"
channel, the alarm that ended a run, and the two settings it kept (`wear.liveRuns` and
`wear.liveUpdates.asked`). It then stores `wear.liveUpdates.cleared`, so later starts skip the
work.

## First run and settings

Set up the phone first. It sends the server URL to the watch. To set the URL on the watch
instead, use Settings at the end of the fleet list. It is there before the first connection too.

### On the phone

1. Open RMNG Watch.
2. In **Server URL**, enter the server, for example `https://<machine>.<tailnet>.ts.net`. A URL without a scheme gets `https://`.
3. Tap **Test**. It sends `GET /api/watch` to the URL in the field, saved or not.
4. Check the result line. Success reads `Reached <host> in <N> ms: <N> clones, ...`.
5. Tap **Save**. It stores the URL, starts the attention stream when that is on, and sends the URL to the watch.
6. Under **Permissions**, tap **Allow** next to **Notifications**.
7. If the server is on your local network, tap **Allow** next to **Local network** as well. This row shows on Android 17 and later.
8. Under **Watch**, check that your watch is listed. If it is not, pair it with the phone in the Wear OS app.

- **Hold the attention stream** is on by default. It runs the notifications and keeps the
  watch's tile current. Off stops the stream and its ongoing notification. The ongoing
  notification's Stop does the same.
- **Sync to watch** sends the saved URL again. The watch gets it whenever it is connected. A
  synced URL replaces the watch's Server URL.
- After one permission request, **Allow** opens the app's page in the system settings instead.
  On Android 12, the **Allow** for notifications always opens that page.

### On the watch

1. Open RMNG on the watch. It reads the URL the phone sent.
2. If the fleet shows "Can't reach RMNG", check the path it names under the message.
3. Scroll to the end of the fleet list and tap the Settings icon button.

| Setting | What it does |
| --- | --- |
| Server URL | The server. "(phone)" after it means the phone sent it. Tap to type a new one on the watch's input screen. |
| Wi-Fi URL | The server URL for the Direct path, for example `http://192.168.1.20:9000`. Empty uses the Server URL. "Use the server URL on Wi-Fi" clears it. |
| Transport | Auto, Phone relay or Direct. See below. |
| Quick replies | The replies a session offers. Add, edit, move up, delete, or reset to the defaults: "continue", "yes, go ahead", "looks good, commit and push", "stop and summarize". At most 12. |
| Auto read aloud | Reads new assistant text on an open session or host chat screen. Off by default. |
| Haptics | On by default. |
| Watch face | Installs the RMNG watch face bundled in the app and makes it your watch face. See [Install the face from the watch](#install-the-face-from-the-watch). |
| Voice test | Measures what [Talk](#talk) needs from this watch. Its screen also has the "Talk full duplex" switch. See [Voice test](#voice-test). |

The line at the top of Settings shows the path in use, such as `Live via <phone name>`.

### Voice test

The Voice test checks the watch's audio and network for Talk, and opens one real Gemini Live
call on Vertex AI. It needs a Vertex AI service account on the server (Settings, LLM, Talk on the
watch) and at least one live agent session in the fleet. The call talks about that session, a waiting one first.

1. Open Settings and tap **Voice test** at the end.
2. Tap **Run** for the watch's default network, or **Run on Wi-Fi** to ask for Wi-Fi first.
3. If the watch asks for the microphone, allow it.
4. Keep the screen open for about 30 seconds. Gemini speaks about the session, and the mic
   sends 6 seconds of sound, so say something.
5. Read the lines on screen, or get them all with `adb logcat -s RmngVoiceProbe`.

| Line | What it measured |
| --- | --- |
| `aec` | Whether the platform echo canceler and noise suppressor exist, and whether the echo canceler turned on |
| `capture` | Whether 16 kHz capture from the `VOICE_COMMUNICATION` source starts, one second of it read, its level, and the input device |
| `playback` | Whether a 24 kHz voice track plays a short tone, and the output device |
| `wifi`, `network` | How long Wi-Fi took to come up, and which network carried the call: its transports, its reported bandwidth, and on Android 16 and later whether it is bandwidth constrained |
| `live` | The time to get a token from `POST /api/voice/session`, to `setupComplete`, and to Gemini's first audio after the opening turn, then how much audio came back and the captions |
| `send queue` | Audio frames sent and dropped, and the most audio the send queue held |

Leaving the screen stops the test. The mic, the speaker, the socket and the network request are
released when it ends.

Under the lines, **Talk full duplex** keeps the mic open while Gemini talks, so you can talk
over it. It is off by default. Turn it on only if the `aec` line shows the echo canceler
attached and enabled, and a call of a few turns over the speaker shows no captions of Gemini's
own words as yours. It takes effect at the next call.

| Transport | What the code does |
| --- | --- |
| Auto (default) | The phone relay when the phone app is a reachable Data Layer node, else Direct with the Wi-Fi URL or Server URL. With neither, "No phone and no server URL". |
| Phone relay | Only the phone. Without it, "Phone not reachable". |
| Direct | Only the watch's own network. It asks Android for Wi-Fi, binds the app to it, and waits up to 8 seconds. If Wi-Fi does not come up, the call goes over the watch's default network. Without a URL, "No server URL. Set one in Settings or on the phone." |

The watch keeps its answer about the phone for 15 seconds, and asks again on the next call after
a relay call fails. A change of transport or URL moves every open stream to the new path.

Permissions the watch asks for:

- **Local network**, on Wear OS 7 or later, when the path first becomes Direct after the app
  opens. An app that targets API level 37 needs it to reach an address on the local network.
- **Microphone**, when you tap Speak on a watch that has a speech recognition service. If you
  deny it, Speak uses the system recognizer. Talk asks for it too, and does not start without it.
- **Notifications**, once, with the microphone when you first start Talk. Without it the call
  still runs, but its notification with End does not show.
- **Set the watch face** (`com.google.wear.permission.SET_PUSHED_WATCH_FACE_AS_ACTIVE`), when
  the watch face entry in Settings installs the face. It is asked once. After a denial, the entry
  opens the app's page in the system settings.

## Watch face

The RMNG fleet watch face is its own APK, built from [`watch/watchface`](../watch/watchface). It
is a Watch Face Format version 4 face: resources only, with no code. It needs Wear OS 6 (API
level 36) or later. Its package is `dev.rmng.watch.watchfacepush.fleet`. Watch Face Push accepts
only a package named `<app package>.watchfacepush.<name>`, so the same APK can be sideloaded or
installed by the watch app from its Settings.

The face reads the fleet from the watch app's "RMNG attention" complication. Install the watch
app first.

### What the face shows

- **Fleet ring.** The bezel holds one segment per state group, sized by its clone count: rose
  for the clones that need you, blue for working, grey for idle and purple for offline. The ring
  starts at 12 o'clock. Before the first summary it is one grey segment. It is the
  complication's weighted elements type, the same ring as the tile's.
- **Time and date.** The time is large in the middle, with the date above it.
- **Count.** Under the time, the number of clones that need you, over "need you". It is rose
  while any clone needs you, white at 0, and "?" before the first summary.
- **Complications.** Three slots you can change: left (battery by default), right (step count)
  and bottom. The bottom slot shows RMNG's long text by default: the title of the first clone
  that needs you, or "Nothing needs you". When RMNG cannot fill it, it shows the next calendar
  event.
- **Taps.** A tap on the ring or the count opens the watch app through its `AttentionLauncher`
  alias, at the first clone that needs you and its waiting session, as the complication's tap
  does. When no clone needs you, the app opens on the fleet.
- **Accent.** Snow (the default), Blue or Emerald. It colors the time, the date, the bottom text
  and the complications.
- **Always on.** In ambient mode only the ring, as a thin line, and the time, as outlined
  digits, stay lit. The time moves to the center. In the screenshot tests about 6% of the face
  is lit, under the 15% that Google's always-on guide allows.
- **Motion.** When the watch wakes, the ring's segments turn 24 degrees into place as they
  thicken, the time rises and fills in, and the rest fades in after it. Tilting the wrist shifts
  the time and date by up to 4 px.

Without the watch app, the ring shows the battery level and the count is empty. If the watch
does not bind the weighted elements type, the ring shows the working clones out of the live
ones as one arc instead.

### Build and install the face

1. Build the face:

   ```sh
   cd watch
   export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64   # the JDK the builds here used
   ./gradlew :watchface:assembleDebug
   ```

   The APK is `watch/watchface/build/outputs/apk/debug/watchface-debug.apk`.
   `./gradlew :watchface:assembleRelease` builds
   `watch/watchface/build/outputs/apk/release/watchface-release.apk`. Both builds are minified,
   so neither holds a dex file. Both are signed with `watch/keystore/watchface.jks`, not the
   apps' key, as Google's Watch Face Push guide asks. A sideloaded face and a pushed one carry
   the same key.
2. Connect to the watch, as in [Watch over Wi-Fi](#watch-over-wi-fi).
3. Install the face:

   ```sh
   adb -s <ip-address>:<connection-port> install -r watch/watchface/build/outputs/apk/debug/watchface-debug.apk
   ```

### Select the face

These steps follow Google's Pixel Watch help page
[Customize your watch face and background](https://support.google.com/googlepixelwatch/answer/12662644).
Other watches can differ.

1. Touch and hold the watch face.
2. Swipe from right to left to **Add new**, and tap it.
3. Find **RMNG fleet** in the list and tap it.
4. To change the accent or a complication, touch and hold the face and tap **Edit**.

Where a sideloaded face shows in that list is not checked.

### Install the face from the watch

The watch app carries the face (see [Build](#build)) and installs it with Watch Face Push,
through `androidx.wear.watchfacepush` 1.0.0. That needs Wear OS 6 (API level 36) or later. On an
older watch, and in a build without the face, Settings has no watch face entry.

1. On the watch, open Settings at the end of the fleet list.
2. Scroll to **Watch face** and tap **Install RMNG watch face**.
3. When the watch asks whether RMNG may change the watch face, allow it.

The entry shows the state of the install:

| Entry | State | A tap |
| --- | --- | --- |
| Install RMNG watch face | Not installed, and a slot is free. | Installs the face, then sets it as the watch face. |
| Installing, Updating or Setting watch face | A call to the watch is running. | Does nothing. |
| RMNG watch face: Your watch face now | Installed, and it is the watch face. | Checks the watch again. |
| Use RMNG watch face | Installed, not the watch face, and the app has not set it before. | Sets it as the watch face. |
| RMNG watch face: Touch and hold your watch face to pick it | Installed, and the app has used its one set. | Checks the watch again. Pick the face as in [Select the face](#select-the-face). |
| Allow face change | Installed, without the permission to set it. | Shows the permission prompt the first time, then opens the app's page in the system settings. Back in Settings, the face is set once the permission is on. |
| No watch face slot left | Every slot the watch gives this app holds another face. | Tries again. |
| Watch face failed | A call failed. The second line gives the reason. | Tries again. |

- **Set once.** Watch Face Push lets an app set its face as the watch face only once. The app
  remembers that it did. After that, if you change faces, pick RMNG again yourself.
- **Updates.** When Settings opens, and when the watch app is updated, the app compares the
  installed face's version code with the bundled one. It replaces an older face in its slot,
  which keeps the face's own settings, such as the accent. A changed face reaches watches only
  when `versionCode` in `watch/watchface/build.gradle.kts` goes up. Android sends the update
  broadcast only to an app that has run since it was installed
  ([Further explorations with Watch Face Push](https://android-developers.googleblog.com/2025/08/further-explorations-with-watch-face-push.html)).
- **Slots.** Google documents one slot per app on Wear OS 6, and no number for Wear OS 7. The
  app reads the free slots from the watch.

### Check the face off the watch

Google publishes two checkers as assets of the
[google/watchface releases](https://github.com/google/watchface/releases): `wff-validator.jar`
checks the face XML against the format's schema, and `memory-footprint.jar` checks the APK
against the memory limits. Both ran here with Java 25.

```sh
java -jar wff-validator.jar 4 watch/watchface/src/main/res/raw/watchface.xml
java -jar memory-footprint.jar --watch-face watch/watchface/build/outputs/apk/debug/watchface-debug.apk \
  --schema-version 4 --ambient-limit-mb 10 --active-limit-mb 100
```

On 2026-11-30 the face passed both, with a footprint of 2,371,712 bytes in each mode. The Watch
Face Push validator, `validator-push-cli` 1.1.0-alpha01 from Google Maven, passed all 10 of its
checks on both APKs with `--package_name=dev.rmng.watch`.

The preview image, `watch/watchface/src/main/res/drawable-nodpi/preview.png`, comes from the wear
module's screenshot tests, which draw the face from its XML. To redraw it, record the shots:
`./gradlew :wear:testDebugUnitTest -Proborazzi.test.record=true`. A plain test run fails when the
image no longer matches the face.

## How the watch reaches the server

The control server is reachable over Tailscale, usually at a `ts.net` name. The phone runs
Tailscale. Wear OS has no Tailscale app (the open request is
[tailscale#3972](https://github.com/tailscale/tailscale/issues/3972)), and a `ts.net` name
resolves only on the tailnet, unless Tailscale Funnel publishes it. A watch connected to its
phone over Bluetooth generally sends its own traffic through the phone, and the app does not
count on that traffic reaching the server.

So Auto, the default transport, prefers the phone relay: the watch hands each request and stream
to the phone app, which makes it against the server. Direct is the fallback for a watch with no
phone in reach. It needs a server address the watch's own network can reach, such as a local
network address in the Wi-Fi URL. Auto picks the relay whenever the phone app answers, and Direct
otherwise.

## Talking to sessions

The watch, the web app's Sessions view and [`rmng session`](CLI.md#rmng-session-ls-clone) use the
same server routes. The [Agent sessions](API.md#agent-sessions) section of API.md has the full
delivery rules.

### How a message reaches the agent

Speak sends with priority `next`, and "Interrupt and speak" sends with priority `now`. The server
delivers the text one of two ways. The bubble shows which.

| Label under the bubble | How it arrived |
| --- | --- |
| typed into tmux | The server typed the text into the session's tmux pane and pressed Enter. It is a real user turn. `now` presses Escape first. |
| via Claude socket | The server wrote the text to the Claude Code session's messaging socket. The session reads it as a message from the operator. `now` interrupts the running turn. |

A session with neither a tmux pane nor a messaging socket is read only, and the session screen
says "Read only: no tmux pane or messaging socket". The host chat shows "to the host agent" under
a message it sent.

A waiting session has a dialog open, and typed text would answer the dialog. When the session's
tmux pane is known, the watch shows the keys in place of Speak, "Interrupt and speak" and Read
aloud, so answer the dialog first. A waiting session without a pane keeps Speak. The server then
puts the text on the session's messaging socket, which queues the message and leaves the dialog
open.

Codex reports no waiting. A Codex with a tool call open may sit at its approval prompt, where
typed text would pick an option. So Speak on such a session fails with 409, and the server types
nothing. The bubble shows "Failed" with the server's reason. The watch shows no keys for a busy
session, so use "Interrupt and speak". The server presses Escape first, which declines the prompt
or interrupts the running call, and then types the text.

### Keys

While a session waits and its tmux pane is known, the bottom buttons lower out of the way. The
number keys follow the question and its options in the list, one crown turn down, and Esc is the
button at the bottom edge. A question gets one key per option, 2 to 4. Anything else gets 1, 2
and 3. When one row cannot give each key 48 dp, the keys sit two by two. Each tap presses that
key in the session's tmux pane, and the screen confirms it, as in "Pressed 1".

### Moving between sessions

An open session moves to the next or previous session of the same clone, in the order the
sessions list showed them. The list keeps that order while a session is open. A session that
starts in the meantime shows up once you go back to the list.

At the newest message, stop, then turn the crown further. A card of the next session rises in
above the bottom buttons, and its ring fills as you turn. When the ring is full, the watch
clicks and the next session opens out of the card, at its newest message. At the title,
turning further up does the same with the previous session, whose card drops in under the
status line. A turn that runs into the end without the stop only shows the card, its ring at
most about a third full. A fast spin therefore never leaves the session. One turn moves one
session at most. A new turn you start while the next session still opens scrolls that session
once it has opened.

The card shows the session's title, its agent and its place, as in "Next · 3 of 5". With two
sessions it gives the state instead, as in "Next · Busy · 4 min". The first session has no card
past its title, and the last none past its newest message. Touch scrolling never moves to
another session. For TalkBack, the session screen has "Next session" and "Previous session"
actions.

Back returns to the sessions list on the card of the session that shows, whichever one you
opened. When the watch reduces motion, the transcript does not lift and the next session fades
in.

### When a send fails or times out

- **Sent.** The bubble shows its label. When the server's transcript echoes the message, the
  bubble becomes that row.
- **Failed.** The bubble shows "Failed" and Retry, with the first line of the error under them.
- **Maybe sent.** The request went out and no answer came back in time. On the relay, the phone
  gives up on the server after 15 seconds, and the watch gives up on the phone after 25. On
  Direct, a call can time out after it connected. The text may already be in the session. If
  its echo arrives, the bubble turns sent. "Send again" sends the text again, so it can arrive
  twice.

### Alert summaries

An agent's last message can run to 700 characters, and a watch shows about 140 at a glance. So
a notification's message is sized for the watch:

- A message of at most 140 characters shows as the agent wrote it.
- A longer one first shows cut down on the phone: code blocks, code ticks and markdown marks go,
  the lines join, and it keeps its first sentence, or as many words as fit, with an ellipsis.
- When the web app's Settings has Stuck detection set up (a Gemini API key, or a ChatGPT
  account), the server also asks that model for one sentence of at most 120 characters. Once the
  model answers, the server sends it as a `brief` event after the attention event
  ([API](API.md)). The phone then puts it in place of the cut, silently, on the phone and on the
  watch. A brief that arrives before the phone posts the notification is the message from the
  start.
- Notifications posted when the stream reconnects get the cut only. The server writes briefs
  for live attention events.
- Stuck detection already sends each session's last message to that model, so the summary sends
  it nothing new. With Stuck detection not set up, the cut stays.

The whole message stays one tap away: a tap on the notification opens the clone in the web app,
and Open on watch opens it on the watch.

### Replying from a notification

Reply works on the phone, and on the watch's copy of the notification. Its first two choices,
Show on desk and Mark seen, send no text (see below). For any other reply, the phone picks a session
in the clone that takes messages: an idle one first, then a busy one, then one with no status.
Within each, the newest status change wins. It never picks a waiting session, where the text could
pick a menu option, or a shell, where the text would run as a command. The text goes as a normal
message (`next`).

- With no such session, the reply goes to the host agent chat. So does a reply whose sessions
  list answers 404 or 405, and one whose session ended or stopped taking messages, or is a Codex
  with a tool call open (404 or 409 on the send).
- Any other error shows on the notification as "Not sent: <reason>". A 503, the server failing to
  read the clone, is one of these: the reply does not go to the host agent in its place. So is a
  server older than the sessions routes: it answers the list with the web app's page, which does
  not parse.
- After a successful send, the notification adds "Sent to <agent>: <session title>" or "Sent to
  the host agent". The phone then marks the clone seen.
- Marking it seen clears `unread`. The clone leaves the attention list, its notification goes,
  and the clone's next stop notifies again.
- The whole reply has 9 seconds. If they run out during the send, the notification shows "May
  not have been sent: timed out". The server may already have the text, so it can still arrive.
  If they run out during the mark seen, "Sent to ..." stays the last line, and the clone may
  stay unread.

Mark seen and Mute also have 9 seconds. They act on the server and remove the notification.

The first reply choice is Show on desk, because a Pixel Watch double pinch sends the first Smart
Reply of an alerting notification. Picking it, or replying "show on desk" in any case, sends no
text to the clone. The phone calls `POST /api/activate` for the clone, which selects it on every
open desk. Selecting a clone also clears its `unread` on the server, so the phone makes no
separate mark seen call. Then the notification goes, as with Mark seen. It has 9 seconds too.
While the clone stays selected, its stops raise no alerts, the same as after a tap on the
notification. Its stops alert again once a desk selects another clone.
When it fails, the notification adds "Not shown on desk: <reason>".

The second choice is Mark seen. Picking it, or replying "mark seen" in any case, works as the
Mark seen action and sends no text to the clone.

Open on watch shows only on the watch. Like every bridged action it runs on the phone, which
sends `rmng-watch://clone/<clone id>` to the connected watches as a remote intent through
`RemoteActivityHelper`. The watch app's main activity has an intent filter for that link. If no
watch is connected, a watch reports a failure, or 9 seconds pass, the notification adds "Not
opened on the watch: <reason>".

A tap on the notification opens that clone in the web app, at `<Server URL>/?clone=<id>` as Open
on phone does, and leaves the notification. Like Open on phone, it also switches the clone on
every open desk. With no server URL set, the tap opens the phone app. The notification goes when
the clone leaves the attention list, for example once you open the clone in the web app. A swipe or Clear all removes it, and the phone does not post that clone
again until it raises a new attention event. When the stream reconnects, the phone posts up to 6
clones that need you, have no notification and were not dismissed. It skips a clone that stops
needing you before its turn. Only the first one posted makes a sound.

## Talk

Talk is a voice call with Gemini Live on Vertex AI about one session. Gemini reads the session's
question and recent work from the server, explains it in a few words, and talks it through with
you. It acts on the session only after you agree, and only through the watch's checks. It needs a
Vertex AI service account on the server (Settings, LLM, Talk on the watch, and
[API.md](API.md#vertex-ai-credentials)). The watch never gets the account's key. It gets a Google
access token that works for at most one hour, and connects to Vertex AI with it over its own
network.

### Start a call

- On a session, tap **Talk**, right of Speak.
- On a waiting session, tap **Talk it through** under the keys, or double pinch. The pinch
  sends nothing to the session.

The first time, the watch asks for notifications, and for the microphone unless Speak already
has it. Without the microphone, the call does not start. Talk is off while the
session's stream cannot reach the server, and on a session that ended.

### During the call

- The top line shows the session's state dot and title.
- The orb in the middle is green and follows your voice while you talk. It is grey and follows
  Gemini's voice while Gemini talks. The ring around it is blue while the call connects, amber
  while it reconnects or the connection is slow, and a still grey line when the call is live.
- Captions show what Gemini says in white and what you say in green, newest at the bottom.
  Turn the crown to read earlier lines.
- The watch talks in turns. While Gemini speaks, the mic sends nothing. A tick tells you when
  the mic opens again. To cut Gemini off, tap anywhere or double pinch. Its voice stops and the
  mic opens. While a proposal card shows, the pinch and the card's buttons belong to the card.
- Gemini speaks through the watch speaker. Auto read aloud stays quiet during a call.
- When the session sends news, such as the question being answered at the desk or the host
  agent replying, Gemini hears it. Anything it should say waits until neither of you is
  talking.

### Confirm an action

When you tell Gemini what to do, a card rises with the exact action, such as "Answer 2. Move to
the server store", and the watch plays two clicks. Then either:

- **Say yes.** Gemini asks a yes or no question. Answer it after Gemini has finished. Only
  your reply to Gemini's latest question counts: when Gemini reads the session again, what you
  said before no longer does. Once Gemini's voice has played out, the watch shows a 2 second
  ring around Confirm, with Undo. When the ring fills, the action runs. Undo, saying anything
  but more yes, naming another option, or lowering your wrist stops it.
- **Tap Confirm, or double pinch.** The action runs at once. A card takes neither for its first
  0.6 seconds, so a tap meant for End or for an earlier card does nothing.

Cancel on the card drops the action and tells Gemini. Gemini does not answer a menu that
asks several questions: answer it with the number keys or at the desk. A permission prompt that runs a
destructive command shows "Needs a tap": only Confirm runs it. So does a prompt a subagent
asks, because the server cannot see its command. Nothing runs while the screen is
dimmed or off. Gemini asks you to raise your wrist. A delivered action plays the confirm
haptic. A refusal, a failure or an unsure result plays the heavy click, and Gemini says what
happened. An action that timed out is never sent again.

Text you dictate for the session goes out with "(spoken on the watch)" in front, so the agent
knows it came from speech.

### End a call

- Tap **End**, press back, or swipe the session away.
- Tap **End** on the "Talking about <session>" notification.
- Say goodbye. Gemini ends the call when its goodbye has played.
- After 3 minutes with neither of you talking, Gemini asks whether to keep talking. After about
  5 minutes the call ends. While the host agent works on a job you gave it during the call, the
  call waits up to 10 minutes.
- When a phone call takes the audio, also one that was on before the call started, the call
  pauses: Gemini is silent and hears nothing, and its news waits. If the audio is not back
  within a minute, the call ends.

The watch plays one low tick, and returns to the session. The mic, the speaker, the socket, the
Wi-Fi request and the wake lock are released at once.

### When a call does not start

| The screen says | Why | What to do |
| --- | --- | --- |
| Set up Vertex AI in RMNG Settings | The server has no Vertex AI service account, or its key, project or location is not usable. The server's line follows | Fix it in the web app's Settings, press Test Talk, then start again |
| Talk is off in RMNG Settings | Talk is turned off on the server | Turn it on in the web app's Settings |
| Vertex AI unreachable | The server could not get an access token from Google, or Google refused the service account. Google's line follows | Try again. If Google refused the account, check its key and role in Settings |
| Can't reach RMNG | The token request did not reach the server | Check the path on the fleet screen, then Try again |
| Session not found | The server has no such clone or session | Close, then pick the session again on the fleet screen |
| Talk did not start | The server answered with another error, such as an archived clone, or the request outran the phone relay's 15 seconds. The server's line follows | If Try again shows, try again. Otherwise fix what the line says |
| Update the RMNG server | The server is older than Talk and has no `/api/voice` routes. It answers HTTP 405 | Deploy the server from the same release as the watch app |
| Microphone unavailable | Another app holds the mic, or the mic stopped | Try again |
| Connection lost | The connection to Gemini dropped and did not come back after 3 tries in a row. A connection that stays up 30 seconds starts the count over. Vertex AI also closes the connection this way when it refuses the token, the model or the setup | Try again. If it happens at once every time, press Test Talk in the web app's Settings to see Google's reason |

While the call reconnects, the captions say "Reconnecting". "Slow connection" means the audio
backs up on the way out, over half a second of it. Past 2 seconds, the watch drops your audio
until the backlog drains.

### The notification and the battery

A call runs in a foreground service with one silent notification, "Talking about <session>",
with End. It shows only during a call. Android requires it for a mic that keeps working with the
screen off. The watch asks for no Live Update or Ongoing Activity.

To save the watch's battery and CPU, the watch does no audio processing of its own beyond the
platform's echo canceler and noise suppressor. It records at 16 kHz and plays at 24 kHz with no
resampling. It sends 40 ms frames and leaves voice detection to Gemini. It sends no
`audioStreamEnd` when the mic closes, because Vertex AI does not take that message. The call asks for Wi-Fi and waits
up to 3 seconds for it. With Wi-Fi it keeps that request for the whole call, so Wi-Fi stays up
with the screen off. Without Wi-Fi, or once Wi-Fi goes, it reconnects over the default network.
Nothing of Talk runs when no call does.

## Desk remote

The desk is the clone the web app has selected. `POST /api/activate` switches it on every open
desk, as a click on a clone there does. The desk remote on the watch turns the crown into a
remote for it. Open it with Remote at the end of the fleet list, or with Desk remote on a clone
screen. Desk remote on a clone that the remote opened goes back to that remote.

- **Opening.** The remote opens on the clone the desk shows, from the summary's `selected`. With
  no selection, or one the summary does not list, it opens on the first clone.
- **Turning.** The crown steps through the clones in the fleet's order: the clones that need you
  first, then working ones, then the rest. One step is 36 dp of crown turn, and it ticks as
  each clone comes up. A turn past the first or the last clone bumps once. The bezel ring holds
  one arc per clone, and the shown clone's arc is lit.
- **Showing.** A card in the middle has the clone's state, its title on up to three lines and
  its ticket. On the 41 mm screen the title takes two lines and the ticket is left out. A new
  clone rolls in from the way the crown turned.
- **Switching the desk.** When the crown rests on a clone for 500 ms and the desk does not show
  it, the watch calls `POST /api/activate` for it. Under the card, "Showing on desk" stands
  while the call runs, then "On desk" in green with the confirm haptic. A failure shows "Not
  shown: <reason>" with a heavy click. The remote does not try again on its own: turn away and
  back to try again. A quick turn through the list switches nothing until the crown rests.
- **One switch at a time.** While a switch runs, the watch starts no other. When it ends and the
  crown has rested on another clone meanwhile, that clone goes next. A switch for a clone the
  crown has left plays no haptic and shows no error. Leaving the remote drops a switch that has
  not answered yet. The server may still have received it, so the desk may still switch.
- **Another desk.** When the summary says the desk shows another clone, the line under the card
  reads "Desk: <title>". The remote does not switch the desk back.
- **Opening the clone.** A tap on the card, or a double pinch, opens that clone's screen on the
  watch. Back returns to the remote.
- **Always on.** The card is an outline and the ring a thin line. The crown moves nothing while
  the screen is dimmed, and a double pinch does nothing.
- **TalkBack.** The remote has "Next clone" and "Previous clone" actions.

Selecting a clone clears its `unread` on the server, so a clone that needed you leaves the
attention list once the desk shows it.

## Double pinch

On Wear OS 7 (API level 37) and later, the watch app takes the double pinch, the one-handed
primary gesture of Pixel Watch. Each screen gives it to one element at a time, and a tap or a
crown turn does the same thing. Below API level 37 the app takes no gesture. A wrist turn stays
the system's back, and on the voice screen it cancels, as back does.

| Screen | What a double pinch does |
| --- | --- |
| Fleet | Opens the clone the "need you" count leads with, from its card. |
| Clone | Presses Sessions while one of the clone's sessions waits. |
| Sessions | Opens the first waiting session. |
| Session | When you have scrolled up, goes to the newest message. At the newest message, presses Speak. On a waiting session, starts Talk. |
| Talk | Presses Confirm on a proposal card, except during its countdown. With no card, stops Gemini while it talks. |
| Voice | Presses Send now once words show. After a miss, presses Try again. |
| Desk remote | Opens the clone the remote shows. |

On the fleet and the sessions list, the card may stand low on the round screen, or out of view.
The first pinch then brings it to the middle of the screen, and the next one opens it. On the
41 mm watch the fleet's first card can start low.

A clone or a session takes no pinch while it opens or closes, also when it fades in or out
instead of growing from its card. A pinch aimed at the screen coming into view does nothing.

A reply is a raise of the wrist, a pinch for Speak, your words and a pinch to send. If you had
scrolled up, one more pinch comes first. A pinch never:

- answers a waiting session from the session screen. Its question or permission prompt takes a
  tap on a number key, and the voice screen over a waiting session takes no pinch either. The
  pinch there starts Talk, which sends nothing. Only Confirm on a Talk card, which shows the
  exact action, answers by pinch.
- presses Esc, "Interrupt and speak", a quick reply, Retry or "Send again".
- acts on the voice screen that "Interrupt and speak" opened.

The app shows where a pinch will act. On a button or a card, a pinching hand stands in for its
label or icon for a moment. For a list, a bubble with the hand shows beside the scroll bar at
3 o'clock. The system decides when hints play: on Pixel Watch, see Settings > Gestures > Hand
gestures > Gesture hints. With reduced motion, the hand swaps in and out without its pop.

The system sends no gestures with the screen off. While the screen is dimmed in ambient mode,
the app takes none either: the dimmed screen shows no hint, so you cannot see what a pinch
would do. A hint that plays as you lower your wrist stops at once. Raise your wrist, and the
pinch works again.

### Check the double pinch on the watch

1. Check that the watch reports API level 37 or later: `adb shell getprop ro.build.version.sdk`.
2. If the watch is off your wrist or on its charger, keep gestures on:
   `adb shell cmd IWearGestureService override-constraints offbody-state`.
3. List the gesture names: `adb shell cmd IWearGestureService get-supported-actions -readable`.
   The steps below use `DoublePinch`, the `PrimaryAction` under `local`.
4. Wake the screen with `adb shell input keyevent KEYCODE_WAKEUP`. Open a session that is not
   waiting, at its newest message.
5. Check the subscription: `adb shell cmd IWearGestureService get-active-gestures -readable`. It
   lists `DoublePinch` while a screen offers a pinch. An empty list means the app holds none,
   or its window lost focus.
6. Send a pinch: `adb shell cmd IWearGestureService gesture DoublePinch`. The voice screen
   opens, if the app has the microphone. Say something, then send the same command again. The
   words go out.
7. Repeat on the fleet, a clone with a waiting session, and a sessions list.
8. When you are done, run `adb shell cmd IWearGestureService override-constraints reset`.

To see the hints again, clear the hint history. On an emulator or a userdebug build, run
`adb shell cmd IWearGestureService hint clear dev.rmng.watch`. A retail watch blocks that
command, so clear the app's data with `adb shell pm clear dev.rmng.watch`. That also clears the
app's settings.

## Limits

### Background rules

The watch app holds no connection in the background. It holds the summary stream while it is
open, and asks for Wi-Fi only then and while the Continue screen shows. A Talk call is the one
exception: its foreground service keeps the mic, the Gemini socket and a wake lock for as long as
the call runs, also with the screen off. The tile, the complication and the notifications depend on
the phone.

The phone holds the attention stream in a foreground service, with an ongoing "Holding the
attention stream" notification.

- **Service type.** The service runs as `connectedDevice` while the Wearable API lists a connected
  watch, and as `dataSync` otherwise. The phone checks every 60 seconds, and when a network comes
  up.
- **The 6 hour rule.** Android 15 and later give an app that targets API level 35 or higher
  6 hours of `dataSync` in 24 hours. `connectedDevice` has no such limit, so the 6 hours count
  only while no watch is connected. At the limit, the stream stops and posts "Attention stream
  stopped". Opening the app resets the budget and starts the stream again.
- **Disconnect after the budget.** When the watch disconnects, the service switches to
  `dataSync`. If Android refuses that switch, for example once the budget is used up, the stream
  stops with a notification that says so.
- **Phone restart.** With the stream on and a URL saved, the phone looks for a connected watch at
  boot. If it finds one, the stream starts as `connectedDevice`. If not, it posts "The phone
  restarted. Tap to start the attention stream again.", because Android 15 and later refuse to
  start `dataSync` from a boot receiver.
- **Opening the app** starts the stream whenever it should run.
- **Live views with the stream off.** If the attention stream is off, a stream the watch opens
  through the phone starts a "Relaying to the watch" notification, as `connectedDevice`. It ends
  10 seconds after the last stream closes. Android may refuse it while the phone app is in the
  background. The watch reopens any relayed stream that sends nothing for 45 seconds.

### Not tested on a device

The build machine had no emulator, so the apps have only run in unit tests and Robolectric
screenshot tests on that machine. These are unchecked:

- **The relay.** The two apps never ran together over the Data Layer. The size and time limits
  of a Data Layer request are not measured.
- **Notifications on the watch.** Whether they show there, Reply by voice from the watch, and
  whether a dismissal on the watch reaches the phone. Also the inline Reply, Open on watch, and
  which reply a double pinch sends: the Show on desk choice, or a reply the watch generated,
  since Reply also allows generated replies.
- **Alert summaries.** No real model has written a brief: the tests check the prompt's request
  body, the clean-up of an answer, and the phone's swap. Unchecked: how good the Gemini and
  ChatGPT summaries are and how long they take, and whether the watch's copy of the notification
  shows the brief once the phone swaps it in.
- **Voice and sound.** The microphone prompt, the in-app recognizer and its fallbacks, and the
  timing of the read aloud highlight.
- **Voice test and Talk.** Nothing has opened a Gemini Live session on Vertex AI with a real
  service account yet, because none was available. Checked against Google: the server's signed
  JWT reaches Google's token service and is read (a made-up account gets "account not found"),
  and the Live endpoint reads the `Authorization: Bearer` header (a made-up token gets close
  code 1008). The token request, the setup message and the client's reconnects are otherwise
  checked against Google's documentation, Google's google-genai SDK and fakes only. Unchecked:
  whether Vertex AI takes every setup field (`behavior: BLOCKING` on the tools,
  `customVocabulary`), binary or text frames from Vertex AI, the resumption of a session on a
  newer token, and everything the Voice test measures. Test Talk in Settings checks the setup
  fields with a real account.
- **A Talk call.** The call has run only against a fake Gemini link, fake audio and a fake
  server in unit tests, and its screen in Robolectric. Unchecked on a watch: capture and
  playback through `AudioRecord` and `AudioTrack`, where the voice track plays (speaker or a
  Bluetooth headset), the 200 ms prebuffer, the 250 ms tail before the mic opens, whether the
  echo canceler keeps Gemini's voice out of the mic in full duplex, and Gemini's voice detection
  on the watch's mic. Also the foreground service and its notification, audio focus during a
  phone call, the wake lock with the screen off, the Wi-Fi request, how the captions' pieces
  join (the watch adds no spaces of its own), whether the countdown and Confirm feel right, and
  the battery cost per minute of a call.
- **Haptics.** Which vibration primitives Pixel Watch 5 supports, so which pattern each haptic
  plays there (the `RmngHaptics` log line says), and how each one feels on the wrist. Whether the
  fleet haptics come too often on a busy fleet. Whether the system's crown haptics, which the
  zoom steps use, feel like detents on the screenshot. The tests only record what the app hands
  the vibrator.
- **Crown.** No real crown has turned the app. Unchecked: the move to the next or previous
  session (the stop at the end, the ring filling, the click as the session opens, one session
  per turn, and a fast spin that only shows the card), the tick as each card passes the middle
  of the screen on API level 36 and later, the bump at a list's end, and how lists and
  transcripts glide under the crown while new rows arrive. The tests fling the crown with test
  values for its speed limits, not a watch's. Also unchecked: how TalkBack offers the session
  screen's "Next session" and "Previous session" actions.
- **Network.** The Wi-Fi request, the local network prompt, and whether that permission covers
  Tailscale's 100.x addresses.
- **Phone service.** The start as `connectedDevice` at boot, the restart after an update,
  switching the service type while in the background, and the 6 hour stop.
- **Watch screens.** The tile and the complication on a real watch face, and which faces accept
  the weighted elements and long text types. On a watch with API level 34 or 35, whether a swipe
  to close a clone or a session closes only that screen. For a clone, it may close the app
  instead.
- **A question's place.** Whether a waiting session's question lands at the top of the screen
  on the watch: opened from its card, opened on its own when a clone has one waiting session,
  reached by the crown from another session, opened before its transcript has loaded, and
  arriving while the screen is dimmed. The tests check the order of the scrolls only in
  Robolectric, whose frame timing differs from a watch's.
- **Tile on the watch.** Whether the watch's tile renderer counts the age line up between
  updates, and whether Continue starts its screen from the tile with its key, so the countdown
  runs. The tests use the renderer library, not the watch's own. Also unchecked: that a second
  Continue reaches an earlier Continue screen still in the background through `onNewIntent`,
  also after the app's process ended. To try it, tap Continue, press the side button during the
  countdown, then tap Continue for another clone.
- **Opening at a clone.** The tests start the activity in Robolectric, which does not run
  Android's task rules. Unchecked: that each surface's tap, the face's alias, the phone's remote
  intent and Continue's Open all reach the one running app through `onNewIntent`, with one RMNG
  entry in Recents, also when the alias started the task. Also how the clone's grow out of its
  card looks under the system's own animation as the app comes forward. The app is
  `singleTask`, so a link, or a launch from the launcher, is expected to close a system keyboard
  or permission prompt the app had open.
- **Phone widget.** The widget on a launcher, its preview in the widget picker, and its sizes on
  a real home screen grid. The tests draw it from Glance's RemoteViews on Robolectric, in that
  machine's font. A launcher's font can be wider, so the widget leaves 15 percent spare width for
  the text outside the ring.
- **Trusted watch face.** Whether the complication's `SAFE_WATCH_FACES` entry for
  `dev.rmng.watch.watchfacepush.fleet` lets the RMNG watch face fill its slot when it first shows.
- **Watch Face Push.** Installing the face, the permission prompt, setting the face, the slot
  count on Wear OS 7 and the update after an app update have not run on a watch. Also unchecked:
  whether a watch installs the bundled face on its own when the app comes from `adb`, and what
  an install does when the same face was sideloaded with `adb` first. If it fails, remove the
  sideloaded face with `adb uninstall dev.rmng.watch.watchfacepush.fleet` and tap the entry again.
- **Watch face.** The face has not rendered on a watch or an emulator. The screenshot tests draw
  it with their own reading of the format. Unchecked: whether the watch binds weighted elements
  as the ring's default type (the format's schema allows it, and its reference page does not
  list it), whether the ring and count fill without a permission prompt, and how the watch draws
  the ring's tap band, the outlined digits, the transitions and the tilt shift.
- **Always on.** Ambient mode has run only against a fake ambient manager in Robolectric.
  Unchecked on a watch: that Wear OS 7 reports ambient mode and its about once a minute tick
  through `rememberAmbientModeManager`, whether Pixel Watch 5 asks for burn-in protection, how
  the dimmed screens look at ambient brightness, and the battery cost. The share of the screen
  that the dimmed screens light, 14.4% at most, was measured on the test renderer's pixels. The
  app draws the same dimmed form when the display reports low-bit ambient: anti-aliasing stays
  on.
- **Removing the Live Update.** No watch has updated from 0.2 to 0.3.0. Unchecked: that the
  first start after the update cancels a posted "Agent working" notification, deletes its
  channel and cancels its alarm. Robolectric ran the cleanup against its own notification and
  alarm managers. Whether a notification or an alarm of 0.2 is still there after the update is
  not known either.
- **Desk remote.** No real crown has turned it. Unchecked: whether 36 dp of turn per clone
  feels like one detent on Pixel Watch 5's crown (`RemoteDial.STEP_DP`, a starting value), the
  tick per clone and the bump at the ends, and whether 500 ms of rest is the right wait before
  the desk switches. Also unchecked: how fast a switch reaches an open desk over the phone relay,
  and how TalkBack offers the "Next clone" and "Previous clone" actions.
- **Usage with many accounts.** The rows have run with 12 sample accounts in Robolectric only.
  Unchecked: how long labels read on the 41 mm screen, and the crown's tick per row on the
  watch.
- **Double pinch.** No gesture has reached the app on a watch. Unchecked: that each screen's
  subscription reaches the system, the hints and their pace, the click, and Speak's ripple on
  a pinch. Also unchecked: that the subscription goes as the screen dims, and comes back on
  wake. Robolectric dispatches no gestures, so the tests run the registered action directly.
- **Open on phone.** No remote launch has run from a watch. Unchecked: that the phone's
  browser opens the page, also on a locked phone, and what the watch reports when the phone has
  no browser: a failure, or a success with nothing opened. Also unchecked: the reachability
  status the Pixel Watch 5 reports, and how fast it changes when the phone goes out of range.
- **The release build.** R8 has passed only build-time checks: no missing keep rules, and the
  serializers and exception names kept in `mapping.txt`. The phone's `proguard-rules.pro` also
  keeps the constructors WorkManager calls by reflection, for its Room database and its input
  merger. The libraries' own rules keep those classes but not their constructors. The phone
  release has not been started on a phone. Something else a library reaches by reflection could
  still fail at run time. The release build bundles no Roboto Flex, so its text depends on the
  watch's system font. No one has measured its frame times on a watch (`dumpsys gfxinfo`), or
  checked that installing it with its `.dm` file gives `[status=speed-profile]`.

### Other limits

- **Always on needs wear-sdk.** The dimmed form depends on the watch's wear-sdk library, which the
  manifest does not require. On a watch without it the app does not learn of ambient mode. The
  Continue screen from the tile has no dimmed form of its own.

- **Relay replies under 90,000 bytes.** A larger relayed reply arrives without its body. A call
  that needs the body fails with "The reply to <path> was too large for the phone relay".
  Screenshots over the relay are requested at screen size for this reason. A screenshot over the
  limit is requested once more at two thirds of the size, and fails with that message if it is
  still too large.
- **Summary push under 95,000 bytes.** The phone does not push a larger summary, so the tile and
  the complication keep the last one.
- **The phone's URL wins.** Each sync from the phone replaces the watch's Server URL. The Wi-Fi
  URL stays.
- **No sound and no microphone into the clone.** The watch does not play the clone's sound. Speech
  becomes text before it is sent.
- **Watch list on the phone.** It shows connected watches, not whether RMNG is installed on them.
- **Widget updates.** A new count of clones that need you reaches the widget at once. Any other
  change waits for the end of the minute after the widget's last update, and only the newest
  change of that minute shows. That wait ends with the attention stream. The widget also redraws
  once an hour, which keeps the day in its time line right.
- **Widget preview.** On Android 15 and later the widget picker shows the widget drawn on a sample
  fleet. The app sets that preview when it opens, once per preview version, because Android limits
  how often an app may set it. Earlier Android shows a fixed picture of the 2 by 2 widget.
- **Short attention while disconnected.** A clone that needed you and stopped needing you while
  the phone was disconnected is never notified.
