# Watch

RMNG has a Wear OS app for the watch and an Android companion app for the phone. The watch app
shows the fleet, a clone's agent sessions and its host agent chat, and sends text into a session
by voice. The phone app carries the watch's traffic to the control server and posts a
notification when a clone needs you. The source is in [`watch/`](../watch): the modules
`shared`, `wear` (the watch app) and `phone` (the companion). The design is in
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
  has a summary.
- **Bezel ring.** The fleet screen's edge has one arc per clone, in list order. When a clone
  starts to need you, its arc flashes and the watch plays a double click. Scrolling the list
  lights the arc of the row in focus. When the server cannot be reached, the ring dims and goes
  still, and Retry shows at the bottom edge. With no stored summary, the screen says "Can't
  reach RMNG" and the path it tried. With one, the counts stay, and a line under them gives the
  error and the summary's age.
- **Clone.** Tap a row. The clone screen has the title, state and ticket, then Sessions with the
  session counts. Under them are the host agent's activity and its last 3 messages. The buttons
  are Screenshot, Mark seen, Mute or Unmute, and Show on desk. Speak sends what you say to the
  host agent, as text. Show on desk asks first, because it switches the clone on every open desk
  and phone. Screenshot is off for a headless clone. When the clone has exactly one waiting
  session, Sessions opens the list and then that session.
- **Sessions.** One card per agent session in the clone (Claude Code, Codex or Cursor): its
  status, the tool it runs or the question it asks, and its last words. The list refreshes every
  3 seconds while it is on screen.
- **Session.** A live transcript of one session. Speak, "Interrupt and speak" and Read aloud
  sit at the bottom. Quick replies show as one-tap chips while the session takes messages and is
  neither busy nor waiting, and "More replies" opens the full list. When you have scrolled up, a
  pill counts the new rows. While the session waits, the screen shows what it asks. If its tmux
  pane is known, number keys follow the question in the list and Esc is the bottom button,
  until it stops waiting. See
  [Talking to sessions](#talking-to-sessions).
- **Voice.** Speak opens a listening screen that shows the words as they are heard. When you
  stop talking, the text goes out. "Send now" ends listening early, and Cancel drops it. After a
  miss, it offers Keyboard, and "Try again" when another try may work. A watch with no speech
  recognition service, or an app without the microphone permission, uses the system recognizer,
  then the system keyboard.
- **Read aloud.** Speaks the newest assistant message and highlights the word being read. A tap
  stops it. With "Auto read aloud" on, an open session or host chat screen reads new assistant
  text as it arrives.
- **Host chat.** The clone's host agent thread (the per-clone assistant chat in the web app).
  Tap the host agent card on the clone screen to open it. Speak sends a message. While the host
  agent works, a stop button ("Stop the host agent") ends its turn. Read aloud works as on a
  session.
- **Screenshot.** Monitor 0 of the clone as an image sized to the watch screen, or twice that on
  the Direct path. The crown and a pinch zoom, a drag pans a zoomed image, a double tap toggles
  2x, and Refresh fetches a new image. Swipe right to go back. While the image is zoomed in, the
  swipe can pan it instead, so double tap or turn the crown back to the fitted size first.
- **Usage.** Each account's 7 day window, with a second window inside it: the Fable window for a
  Claude account, the 5 hour window for a Codex account. It also shows the 7 day reset time and
  a mark where an even pace would be now. The other accounts' small gauges are below, one crown
  turn down. A tap on one picks that account.
- **Settings.** Server URL, Wi-Fi URL, Transport, Quick replies, Auto read aloud and Haptics. See
  [On the watch](#on-the-watch).

Haptics: a click on each press, a tick for a crown step, a tick then a click when a message is
delivered, and a heavy click when a send or an action fails or may not have gone out. While the
app is open, a double click marks a clone that starts to need you. The Haptics setting turns
them all off.

### Tile and complication

- **Tile "RMNG fleet".** A ring with one arc per state group, the count of clones that need
  you, the working and idle counts (and offline, when there are any), and Open. The title of one
  clone that needs you shows above Open when it fits. On a small screen or at a large font size
  it does not, and the counts line wraps.
- **Complication "RMNG attention".** As short text, the count of clones that need you. As a
  ranged value, working clones out of the clones that are not offline, with the same count as its
  text. A tap opens the app. The watch pushes a new count to the watch face as soon as it stores
  the summary. It pushes a change to the working clones alone at most once a minute, and such a
  push can wait until the watch wakes or the app opens.

Both read the fleet summary the watch has stored. The phone pushes each changed summary while it
holds the attention stream, and the watch app writes it while the app is open. With neither, the
tile and the complication keep showing the last summary.

### The phone app

The phone app is named RMNG Watch.

- **Relay.** The watch sends its requests and opens its event streams through the phone over the
  Wear Data Layer (the Wearable API in Google Play services). The phone makes them against the
  server with its own network, Tailscale included.
- **Attention stream.** With "Hold the attention stream" on, the phone holds
  `GET /api/watch/events`. It pushes each changed fleet summary to the watch and posts a
  notification for each clone that starts to need you.
- **Notifications.** One per clone, titled with the clone's name. The message is the agent's last
  words, else "The clone is now idle." or "The clone went offline.". The actions are Reply (the
  choices continue, yes and stop, or your own words), Mark seen and Mute. Android bridges phone
  notifications and their actions to a paired watch.
- **Screen.** The fleet as a ring with its counts, the stream's status, whether a watch is
  connected, and "Recent attention": the newest event of each clone, at most 8.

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
2. Build both debug apps:

   ```sh
   cd watch
   export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64   # the JDK the builds here used
   ./gradlew :wear:assembleDebug :phone:assembleDebug
   ```

The APK (Android application package) files land here:

| App | Debug build | Release build |
| --- | --- | --- |
| Watch | `watch/wear/build/outputs/apk/debug/wear-debug.apk` | `watch/wear/build/outputs/apk/release/wear-release.apk` |
| Phone | `watch/phone/build/outputs/apk/debug/phone-debug.apk` | `watch/phone/build/outputs/apk/release/phone-release.apk` |

`./gradlew :wear:assembleRelease :phone:assembleRelease` builds the release APKs. They are signed
with the same key and are not minified.

## Install

Install from any computer with `adb`. The steps use the debug APKs. The menu names come from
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
   adb -s <phone-serial> install -r watch/phone/build/outputs/apk/debug/phone-debug.apk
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
    adb -s <phone-serial> install -r watch/phone/build/outputs/apk/debug/phone-debug.apk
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
    adb -s <ip-address>:<connection-port> install -r watch/wear/build/outputs/apk/debug/wear-debug.apk
    ```

Pairing is needed once. Run `adb connect` again each time wireless debugging restarts or the
watch changes Wi-Fi networks. If the watch does not connect, run `adb kill-server` and then
`adb start-server`, or turn **Wireless debugging** off and on.

### Updates and a different key

`install -r` replaces an installed app and keeps its data. With the attention stream on and a
URL saved, the phone starts the stream again after an update. If `adb` refuses the install because the installed app was signed with
another key, remove it first with `adb -s <serial> shell pm uninstall dev.rmng.watch`. That also
deletes the app's settings.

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

The line at the top of Settings shows the path in use, such as `Live via <phone name>`.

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
  deny it, Speak uses the system recognizer.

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

### When a send fails or times out

- **Sent.** The bubble shows its label. When the server's transcript echoes the message, the
  bubble becomes that row.
- **Failed.** The bubble shows "Failed" and Retry, with the first line of the error under them.
- **Maybe sent.** The request went out and no answer came back in time. On the relay, the phone
  gives up on the server after 15 seconds, and the watch gives up on the phone after 25. On
  Direct, a call can time out after it connected. The text may already be in the session. If
  its echo arrives, the bubble turns sent. "Send again" sends the text again, so it can arrive
  twice.

### Replying from a notification

Reply works on the phone, and on the watch's copy of the notification. The phone picks a session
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

A tap on the notification opens the server URL, the web app, and leaves the notification. It
goes when the clone leaves the attention list, for example once you open the clone in the web
app. A swipe or Clear all removes it, and the phone does not post that clone
again until it raises a new attention event. When the stream reconnects, the phone posts up to 6
clones that need you, have no notification and were not dismissed. It skips a clone that stops
needing you before its turn. Only the first one posted makes a sound.

## Limits

### Background rules

The watch app holds no connection in the background. It holds the summary stream while it is
open, and asks for Wi-Fi only then. The tile, the complication and the notifications depend on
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
  whether a dismissal on the watch reaches the phone.
- **Voice and sound.** The microphone prompt, the in-app recognizer and its fallbacks, the timing
  of the read aloud highlight, and the haptics.
- **Network.** The Wi-Fi request, the local network prompt, and whether that permission covers
  Tailscale's 100.x addresses.
- **Phone service.** The start as `connectedDevice` at boot, the restart after an update,
  switching the service type while in the background, and the 6 hour stop.
- **Watch screens.** The tile and the complication on a real watch face. On a watch with API
  level 34 or 35, whether a swipe to close a clone or a session closes only that screen. For a
  clone, it may close the app instead.

### Other limits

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
- **Short attention while disconnected.** A clone that needed you and stopped needing you while
  the phone was disconnected is never notified.
