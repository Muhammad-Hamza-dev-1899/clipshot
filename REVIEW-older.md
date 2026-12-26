# Notes for the reviewer: 2.4 → 2.5

What was asked for: files that wait on the phone should survive its restart; the phone's battery on the laptop, with a
message when it is low or full and a sign for charging; fetching a file from the laptop while out; finding and copying the text in
screenshots; ringing the phone from the laptop. Both sides changed. A 2.4 app and a 2.5 laptop, or the other way round, still
do everything that 2.4 did.

| Area | Change | Where |
|---|---|---|
| Waiting files | copied into the app's own folder when they can't be sent, because Android takes back the permission to read them at a restart. Name and data are written first and renamed last, so a file is there completely or not at all. Not kept when less than 500 MB would stay free | `Waiting`, `SyncService.keepFiles` |
| Waiting pictures | a shared picture waits as a file of kind "shot", with its age, so the laptop treats it as before | `SyncService.keep` |
| Another laptop | pairing with a different one deletes what waits for the first | `MainActivity` |
| Battery | the phone reports when level, plug or charging change, not on a timer. The laptop decides when to say something: once at 20%, once at 10%, once when full | `Health`, `phone.py`, `POST /phone` |
| Laptop's files | none until folders are chosen on the laptop. The phone gets a key for each folder, never its path; hidden names, `..` and links that lead out are refused after resolving them | `folders.py`, `GET /folder`, `GET /get` |
| Two versions of a file | size and time are part of the request, so a file that changed halfway is refused, not mixed | `folders.py`, `Link.Task.fetch` |
| Text in pictures | Tesseract, on the laptop. It overlooks light writing on coloured boxes, so the background is evened out first; the plain picture is read too, only for finding | `words.py` |
| Ringing | with the screen off, one request waits for up to 5 minutes, only for this, and the phone sleeps meanwhile. An alarm is the way out when the laptop left without a word | `SyncService.receiveLoop`, `lookAgain`, `/next?asleep=1` |
| Screens that broke off | the laptop reads and writes a screen's connection from two threads, and OpenSSL doesn't allow both at the same moment. Now and then reading then claimed that the phone had hung up. Also in 2.4, in both directions. Now they take turns; a stream's reading thread ends before its connection is closed | `Connection` in `clipshot.py`, `capture_laptop` |
| No file watchers left | Linux allows 128 per user. When other programs had taken them all, the service ended at the start, also in 2.4. Now it looks for new screenshots itself every 2 seconds | `ScreenshotWatcher` |

## Measured

- Reading text: 153 words in five phone screenshots with coloured boxes. Tesseract alone 125, a usual way to separate writing from
  background (Sauvola) 81, `words.py` 147; about 0.8 s for each picture.
- Ringing in the emulator, from the click to the sound: 0.16 s with the screen just off, 0.4 s in Android's forced deep sleep.
- Listening with the screen off, in the emulator for 6.5 minutes: ClipShot kept the phone awake for 7 seconds when the screen went
  off and for about 5 seconds at the renewal after 5 minutes, otherwise not at all. Rung after that, it answered in 0.9 s.

## Checked

In a new emulator (Android 14) with a service of its own: pairing, looking through folders, searching, fetching (same
SHA-256), a PDF and a shared picture that wait through a restart of the phone and arrive afterwards although the original was
deleted, the message for a low and a full battery, ringing on silent and in deep sleep, stopping by unlocking and from the
laptop, and that the alarm volume is put back. In a GNOME session without a screen: the window, the search, *Copy text*, the
choice of folders, the top bar. The networking tests of the 2.4 app pass against the 2.5 laptop. `LinkTest` has folders and
ringing on all three routes, `WaitingTest` and `test_about.py` are new.

`LinkTest` also had a mistake: its "other certificate" was the right one when that began with 00. That is one in 256.

Screens that broke off showed up as a test that failed about once in ten full runs. Alone, with 1500 small messages per
connection, 476 of 528 connections ended wrongly without the fix and 0 of 215 with it. `test_reading_while_writing` passed 5 of 5
times with the fix and failed 5 of 5 times without. After it, three full runs in a row passed.

## Not checked, please look here first

- A real phone. How much battery the listening costs, and whether Samsung lets it go on for hours, can only be seen there. *Let
  the laptop ring this phone* turns it off.
- Ringing over the relay and Bluetooth with a sleeping phone; the tests cover the routes, but no real radio.
- Reading text in languages other than English, and in photos.
- The laptop's files over mobile data, and very big ones.
- The relay's connection is made by the `websockets` library, which also uses two threads. It waits without a time limit, where the
  mistake shouldn't occur, but that wasn't measured.

---

# Notes for the reviewer: 2.3 → 2.4

What was asked for: a file sent from the laptop should also be on the phone's clipboard, to be pasted into other apps. Only the
phone app changed.

| Area | Change | Where |
|---|---|---|
| Clipboard | received files are copied like texts and screenshots; on a locked phone after unlocking | `SyncService.received`, `copy` |
| Several files | what is sent together is copied together. The list is asked for again after the last file, because the laptop adds files one after the other | `SyncService.doTodo` |
| Types | several files are never announced as text, or Chrome pastes the first one as text, even a picture | `TempFiles.announced` |
| Apps that don't paste files | *Share* in the message about the files; one message for each delivery, not one for each file | `SyncService.received` |
| Android 8 and 9 | files are in the app's own folder there, so the app hands them out itself; nothing outside of that folder, nothing half received | `ImageProvider`, `TempFiles.inside` |
| Lost report | when the connection broke right after a file had arrived, the file was fetched and stored a second time | `SyncService.doTodo` |
| *Copied text* | with a document on the clipboard it sent the laptop an internal address; now it sends the document | `ClipActivity` |

## Checked

In the emulator (Android 14), with a small app that pastes and compares SHA-256: a PDF, a text file, a 3 MB document, several
files at once, pasting twice, a file arriving while the phone is locked with a PIN, a lost report (test build), the way of
Android 8 and 9 (test build), sharing one and several files. In the emulator's Chrome, pictures can be pasted, PDFs can't:
Chrome doesn't pass them on. `TempFilesTest` covers the two rules in `TempFiles`.

`ChooserTest` failed once while the computer was busy: it worked with 150 ms. It now runs on a clock four times slower, with the
same proportions, and passes three at a time next to eight busy processes. `Chooser` itself is unchanged.

## Not checked, please look here first

- Which of the apps people use accept a pasted document. Nothing reliable was found about WhatsApp.
- A real phone (Samsung has a clipboard of its own), and a real Android 8 or 9.
- When the service is stopped between receiving a file and unlocking the phone, the file is stored but not copied.

---

# Notes for the reviewer: 2.2 → 2.3

What was asked for: the phone's screen on the laptop should be as sharp over Bluetooth as the other way round.

## The cause

Over Bluetooth the phone sent its screen 640 pixels high (288x640), and everywhere it threw away pictures that were already
encoded when the connection was full. After that it needed a new complete one, the biggest kind there is.

## What changed

| Area | Change | Where |
|---|---|---|
| Size | always the phone's own, up to 1920 | `CastService.Screen` |
| Slow connection | the same rules as on the laptop: one picture at a time when there is room, none thrown away | `Pace` (as `Pace` in `screen.py`) |
| Between screen and encoder | Android gives an encoder every picture at once. `Painter` holds the newest one back (OpenGL) until there is room, and can pass it on again to sharpen a still screen | `Painter`, `Pace.Still` |
| Size of a picture | a limit on how **fine** it may get (H.264 QP 32 over Bluetooth, 28 elsewhere) | `Screen.start` |
| Scrolling over Bluetooth | waits up to 0.7 s for the scrolling to end, so that a half-scrolled screen doesn't keep the final one waiting | `Screen.run` |
| Other phones' encoders | if one refuses these settings, fails, or gives no picture for 3 s, plain settings are used instead | `Screen.start`, `Screen.run`, `CastService.share` |
| Stopping | the row in the app becomes *Stop showing this phone*; before, only the notification had that, three taps deep | `MainActivity` |
| Finding problems | the laptop's log says how the phone shows its screen, how many pictures came, and how big the largest was | `clipshot.py`, `screen.py` `show_phone` |

The limit on fineness is there because Android's own encoder ignored the amount of data it was asked for: with a fifth or a
tenth of it, every new screen was still about 75 kB, which is 2.6 s over Bluetooth. With the limit it is 23 to 32 kB. The
difference can't be seen at twice the size.

## Measured

In the emulator (Android 14, 720x1600, its software encoder) through a slowed-down connection: the settings app is opened,
then scrolled. Sharpness is SSIM against a screenshot of the phone, without the clock; 1 is identical.

| Connection | 2.2: 1.5-2 s after scrolling / at best | 2.3: 1.5-2 s after scrolling / at best |
|---|---|---|
| Bluetooth, 240 kbit/s | 0.953 / 0.954 | 0.994 / 0.994 |
| Slow internet, 2 Mbit/s | not there yet; 0.997 after 4 s | 0.996, in another run only after 3 s / 0.996 |
| Fast Wi-Fi | not measured | 0.995 (from 1 s on) / 0.995 |

These are single runs, and the emulator's own speed varies. Also tried there: turning the phone while sharing, the
connection cut for 4 s (back 1 s after it returned), screen off and on, stopping from the app and from the notification,
and two test builds with an encoder that refuses the settings and one that never answers.

## Not checked, please look here first

- **Any real phone.** Each maker has its own video encoder. If one doesn't know the limits (they exist from Android 12 on,
  and not in every encoder), it only has the amount of data to go by. The picture is still sharp then, but may take longer
  over Bluetooth. The line "phone's screen: … the largest … kB" in the laptop's log shows it: above 40 kB over Bluetooth
  means that the limit isn't in effect. The two broken encoders above were made up; a real one may fail in another way.
- Over a real Bluetooth radio.
- `Painter` when the phone takes its graphics away (`EGL_CONTEXT_LOST`): the code makes a new one, but nothing here could
  provoke it.
- Android versions other than 14.

---

# Notes for the reviewer: 2.1 → 2.2

What was reported: the laptop's screen is too blurry on the phone.

## The cause

Over Bluetooth the phone asked for a picture of 640x360, over the internet for 1280x720. The log showed that the phone was on
Bluetooth while its user was watching. No amount of data makes text readable at that size. In addition, a delay of
0.6 s took away 40% of the quality, which came back only slowly, and phones on Wi-Fi do answer up to 0.4 s late.

## What others do, and what was taken over

- Chromium limits how coarse a shared screen may get (H.264 QP 35) and lowers the picture rate instead:
  <https://www.androidauthority.com/google-chrome-edge-screen-sharing-improvement-3693721/>. Here: 34, over Bluetooth 45.
- VMware's PCoIP and Microsoft's RemoteFX show a rough picture first and sharpen it while nothing changes:
  <https://cloudblogs.microsoft.com/enterprisemobility/2012/08/06/remotefx-adaptive-graphics-in-windows-server-2012-and-windows-8/>.
  Here: `Encoder.next` sends a screen that stands still again until nothing is left to improve.
- scrcpy starts at 8 Mbit/s and sends the full size: <https://github.com/Genymobile/scrcpy/blob/master/doc/video.md>. The
  same here on Wi-Fi, up to 20 when the connection carries it.

## What changed

| Area | Change | Where |
|---|---|---|
| Size | always the laptop's own (up to what the phone decodes), also for apps before 2.2 | `clipshot.py` `watch`, `WatchActivity.longest` |
| Slow connection | pictures are left out **before** encoding, so none is lost and no new complete one is needed | `screen.py` `Pace.room`, `Encoder.news` |
| Amount of data | measured from what the phone confirms instead of guessed from delays | `Pace.learn` |
| Scrolling | the encoder searches further for moved text (`me=umh`, `merange=64`): 5 times as many pictures for the same data | `Encoder` |
| Phone | opens sideways, shows a picture as soon as it is decoded, double-tap zooms in | `WatchActivity` |
| Finding problems | the log names the route of a viewer, `clipshot status` the version of the phone's app | `clipshot.py`, `Link` |

## Measured

The real sending code over a simulated connection: a full page of small text stands still for 6 s, scrolls for 2.4 s, then
stands still. Sharpness is SSIM against the original at the size a 720p phone shows; 1 is identical, below 0.9 small text
is hard to read.

| Connection | 2.1: after 2 s / at best | 2.2: after 2 s / at best | 2 s after scrolling, 2.1 → 2.2 |
|---|---|---|---|
| Wi-Fi, 20 Mbit/s | 0.999 / 0.999 | 0.999 / 0.999 (from 0.5 s on) | 0.999 → 0.999 |
| Busy Wi-Fi, 8 Mbit/s, slow answers | 0.999 / 0.999 | 0.999 / 0.999 (from 0.5 s on) | 0.998 → 0.999 |
| Internet, 3 Mbit/s | 0.985 / 0.988 | 0.999 / 0.999 | 0.978 → 0.999 |
| Bluetooth, 240 kbit/s | 0.799 / 0.818 | 0.950 / 0.998 | 0.732 → 0.990 |

## Not checked, please look here first

- **App 2.2 on a real phone**, and screen sharing over a real Bluetooth radio. The emulator decodes in software.
- The real screen capture with the new encoder. It was tested with a PipeWire source of its own; GNOME gives the remembered
  permission only to the installed service.
- The phone's screen on the laptop was still 640 pixels over Bluetooth in 2.2. See 2.3 above.
- Load: a detailed full-screen video costs about 40 ms of encoding per picture on a 12-thread laptop, so it runs at about
  26 pictures a second. Text and normal work cost far less.

---

# Notes for the reviewer: 2.0.1 → 2.1

What was reported: both devices without Wi-Fi, Bluetooth on, a screenshot taken; it only arrived once Wi-Fi was back. The
switch to Bluetooth should be automatic, and the app looked broken.

## The cause

`laptop/bridges.py` registered its Bluetooth profile without a `Channel`. BlueZ then announces the service but never opens
a socket for it, so the phone finds ClipShot and can't connect. The tests didn't notice because their pretend BlueZ was
more forgiving than the real one. Now `Channel` is 0 (any free one), the pretend BlueZ in `tests/desk.py` insists on it, and
`test_bluetooth_really_listens` checks it with the computer's own adapter. With the old bug put back, both tests fail.

## What changed

| Area | Change | Where |
|---|---|---|
| Choosing a route | Wi-Fi gets a 1.5 s head start, then relay and Bluetooth together; goes back to a faster one by itself | `Chooser`, `Routes` |
| Trying again | 1, 2, 4, 8, 15 s, later every minute, then every 5; at once when a network or Bluetooth comes on | `Retry`, `SyncService` |
| Telling the user | one state, one reason and one button instead of a line of status text | `State`, `Advice`, `MainActivity` |
| Screen sharing | a dead connection shows "Reconnecting…" after 2.5 s and is replaced, a slow one is kept | `Routes.doubt`, `screen.py` |
| Text and pictures | what couldn't be sent waits; text for 10 minutes at most | `SyncService.sendOutgoing` |
| Pairing | from the laptop's window, not only the terminal; works over Bluetooth too | `inbox.py`, `Pairing`, `Codes` |

Bugs found on the way and fixed. The first four showed up in tests and were repeated afterwards; the last two were found by
reading the code and now have a test:

- Pairing with another laptop kept using what was known about the old one.
- A file whose name had been received and deleted before could be stored twice (stale entry in Android's list of files).
- Another app sharing a file without permission to read it crashed ClipShot, including the connection in the background.
- Closing the phone's window on the laptop could be missed by the phone, which then opened it again.
- After a reconnect, the laptop went on capturing its screen for the old connection.
- If registering with BlueZ failed once, Bluetooth stayed dead until the next login.

## How it was checked

- `tests/run.sh`: unit tests plus the phone's real networking code against the real laptop service, over three routes.
- An Android 14 emulator with the finished app: updating from 2.0.1, pairing, every state of the connection card, dark
  mode, large text, screenshots, text, files and both kinds of screen sharing while routes were cut and restored.
- A real Samsung Galaxy A05 over real Bluetooth, network route closed: connected by itself in 3 s, two screenshots
  arrived, a 400 KB file went the other way at 31 KB/s.

## Not checked, please look here first

- **App 2.1 on a real phone.** The Bluetooth run above was the phone app 2.0.1 with the fixed laptop side. After it, the way
  received data is confirmed was changed on both sides (`Mux`, `MUX_CONFIRM`); that has only run without a radio.
- Screen sharing over real Bluetooth, and the relay on Cloudflare.
- `install.sh uninstall`, and any desktop other than GNOME 50 on Wayland.
- How phone makers' battery savers treat the background service over days.

## Known and left as it is

- Android asks before Bluetooth is switched on; no app can avoid that.
- Files that are waiting on the phone are forgotten when it restarts: Android withdraws the permission to read them.
- `android/signing.jks` has its password in `build.sh`. Before publishing, it should come from outside the project; the
  file itself is ignored by git and must stay the same, or phones refuse updates.
