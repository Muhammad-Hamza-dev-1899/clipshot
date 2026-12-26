# ClipShot

Your Android phone and your Linux laptop as if they were one device: copy on one, paste on the other. Screenshots,
files and screens go across too, with or without internet. Everything is encrypted between your two devices.

| | Phone → laptop | Laptop → phone |
|---|---|---|
| **Screenshots** | by themselves, and ready to paste with Ctrl+V | by themselves, and ready to paste |
| **Copied text** | with one tap, or [by itself](#install) where the phone allows it | by itself |
| **Files** | share menu, or *Send files* in the app | right-click, drag and drop, paste, or `clipshot send` |
| **Screen** | live in a window, follows when you turn the phone | live, pinch to zoom |

**Super+Shift+V** on the laptop opens the window: your phone on the left, with everything you can do with it, and on the right
what it has sent, newest first. Click to select, double-click to open, drag into any app. What you delete there can be
brought back with *Undo*.

**Whatever you start, you can stop, on either side:** ringing, both kinds of screen sharing, and what is on its way. Both the
window and the app have a list *On the way* with how far each thing is. What you send while the other device is out of reach
waits there and arrives later, also when the phone was restarted in between; ✕ gives up on it. (Only a file that is just
coming in from the phone has to be stopped on the phone.)

It also does this:

- **[Find a screenshot by the words in it](#text-in-screenshots)**, and copy its text with one click.
- **[Fetch a file from the laptop](#the-laptops-files-on-the-phone)** with the phone, wherever you are.
- **[See the phone's battery, and ring it](#the-phones-battery-and-finding-the-phone)** when you can't find it.

## How the devices find each other

ClipShot tries these in order and changes over by itself, even in the middle of a file or a screen share: to the next one
when a connection dies, and back to a faster one when there is one again.

| Your situation | What it uses | What you need to do |
|---|---|---|
| Same Wi-Fi | Wi-Fi | nothing |
| No internet anywhere | the laptop's or the phone's hotspot | turn on either hotspot and join it |
| One device has internet, the other doesn't | the same: the hotspot link is enough | turn on either hotspot and join it |
| No Wi-Fi or hotspot at all | [Bluetooth](#without-any-network) (slow: text and screenshots yes, big files and video hardly) | nothing, once it is set up |
| Different networks, both online | a [relay](#over-the-internet) or Tailscale | set up one of them once |
| Far apart, one of them offline | nothing can work; everything waits in line | nothing |

### Without any network

Set up Bluetooth once, and from then on it takes over by itself whenever there is no other way:

1. Pair phone and laptop in the **Bluetooth settings** of either one, like a headset.
2. In the app, tap *Set up* next to *Bluetooth* under *Finish setting up*, if it is listed there.

After that, Bluetooth only has to be **on** on both. You don't connect anything by hand, and it doesn't matter if the
settings say "not connected". Android doesn't let an app switch Bluetooth on without asking you, so if it is off while
something is waiting, the app shows a button for it. The laptop's window does the same.

It carries about 30 KB a second: text at once, a screenshot usually in under 10 seconds, a photo of 3 MB in under two minutes.
Screens can be read over Bluetooth, in both directions, but follow a few seconds behind; for video you need Wi-Fi.

## The laptop's screen on the phone

It is always sent at full size, so that small text can be read; double-tap or pinch to zoom in. On a slow connection the
picture changes less often instead of getting blurry. After a big change it may be a little coarse at first and gets sharp
by itself while the screen stands still.

The phone's screen on the laptop works the same way: tap *Show this phone on the laptop*. Either screen is stopped with the
same button that started it, on the phone or in the laptop's window. *Pause* on either device ends both.

## Pausing

*Pause* on either device stops everything between them until you resume: screenshots, texts, files and screens. The other one
says where it is paused. What you send meanwhile waits, and so do screenshots that couldn't be sent before. Two things are
different on purpose:

- When the **phone** is paused, screenshots you take during that time stay on it for good. (*Send older screenshots* in ⚙ still
  gets them.) It can't be rung either.
- When the **laptop** is paused, the phone can still be rung.

Copied text never waits for a pause to end, so that it doesn't replace something newer.

## Text in screenshots

In the window, just start typing (or press Ctrl+F). It looks for the words inside of screenshots, in file names and in texts.
Select a picture and choose *Copy text* to get everything it says; *Show* then lets you copy only a part of it. What a
screenshot says is also its title in the window.

The laptop does the reading itself, with Tesseract (`sudo apt install tesseract-ocr`, then log in again). Nothing is sent
anywhere. For other languages than English install theirs too, such as `tesseract-ocr-urd`; up to four are used. Small or
unusual writing is sometimes misread.

## The laptop's files on the phone

1. On the laptop, open the window, then ☰ and *Folders the phone may open…*, and turn on the ones you want. None is on
   by itself.
2. On the phone, open the app and tap *Laptop's files*. Look through the folders or search by name, and tap a file.

It works from another network too, as long as the laptop is switched on and awake. The file is then in `Download/ClipShot` and
on the phone's clipboard. If the connection breaks, tapping it again goes on where it stopped. The phone can't change
or delete anything on the laptop.

## The phone's battery, and finding the phone

The phone's battery is in the top bar of the laptop, with a bolt while it charges, and the phone in the window is as full as
its battery. *About this phone* there also has how long charging will take, the temperature, free storage and whether it is on
silent. You get a message at 20%, at 10%, and when it is full, so that you can unplug it.

*Ring my phone* is in the window, in the quick settings and in `clipshot ring`. The phone then rings as loud as it can for up
to two minutes, also when it is on silent. It stops when you

- choose *Stop ringing* on the laptop: in the window, in the quick settings, in the message that stays on the screen
  meanwhile, or with `clipshot ring stop`,
- unlock the phone, open the app, or tap *Found it*.

The laptop always says what is really going on: *Ringing your phone…* until the phone has answered, then *Your phone is
ringing*. If it can't be reached, it rings when it can be within ten minutes, unless you cancel. *Let the laptop ring this
phone* in the app's settings turns all this off.

## Install

**Laptop** (GNOME on Wayland; made and tested on Ubuntu 26.04 with GNOME 50):

```bash
git clone https://github.com/Muhammad-Hamza-dev-1899/clipshot.git
cd clipshot
laptop/install.sh
```

Log out and in once after the first installation, and after an update when the installer says so. If a package is missing,
the installer names it.

**Phone** (Android 8 or later): copy `ClipShot.apk` to the phone and open it. With both on the same Wi-Fi or hotspot, or
paired over Bluetooth, open ClipShot on the laptop (Super+Shift+V), choose *Pair a phone* and type the code in the app.
Then go through *Finish setting up* there; it only lists what is still missing.

To send copied text, tap *Send copied text* in the app, the notification button or the quick settings button, or select text
anywhere and choose *ClipShot to laptop* (on some phones behind ⋮).

**Copied text that sends itself** is in a second app file, `ClipShot-auto-copy.apk`. Android hides the clipboard from
background apps, so this needs an accessibility service, and Google Play Protect blocks most apps with one that come from
outside the Play Store ("App not installed" or "App blocked"). If your phone accepts the file, it installs over the normal
app and keeps everything. Then open the app and, under *Finish setting up*, turn on sending copied text by itself; Android
first asks you to open App info → ⋮ → *Allow restricted settings*. It relies on the small preview that Android 13 and later
show after copying.

⚙ in the app has what you change once and then leave alone: whether new screenshots are sent by themselves, whether the laptop
may ring the phone, sending older screenshots, and pairing with another laptop.

## Over the internet

Phones on mobile data can't be reached from outside, so something in between has to pass the data on. The relay in
[`relay/`](relay) does only that. It sees which devices talk, when and how much, but not what: the encryption is
between your phone and your laptop. It has no accounts and stores nothing. One relay serves any number of people.

On Cloudflare (the free plan is enough for personal use):

```bash
cd relay && npx wrangler deploy
```

On your own server, behind something that provides https:

```bash
cd relay && docker build -t clipshot-relay . && docker run -d -p 8080:8080 clipshot-relay
```

Then tell the laptop. The phone learns the address the next time both are on the same network:

```bash
clipshot relay wss://clipshot-relay.YOUR-NAME.workers.dev
```

To keep strangers off your relay, set the variable `RELAY_KEY` on it and add `/?key=THE-KEY` to the address.

If you use **Tailscale** on both devices, you don't need a relay; ClipShot finds the laptop through it.

## Commands

```
clipshot                  open the window (same as Super+Shift+V)
clipshot send FILE...     send files or folders to the phone
clipshot shots [DAYS]     fetch the phone's screenshots of the last days
clipshot phone-screen     ask the phone to show its screen here
clipshot laptop-screen    ask the phone to watch this laptop's screen
clipshot ring [stop]      let the phone ring, to find it
clipshot relay URL|off    connect over the internet
clipshot pair | status | reset      status also tells the phone's battery and which version of the app it has
```

Screenshots are stored in `Pictures/Phone Screenshots`, files in `Downloads/From Phone`, and on the phone in
`Download/ClipShot`. Text you copy is never written to disk. What was read in screenshots is kept in
`~/.config/clipshot/texts.db`, readable only by you, and forgotten when the picture is deleted.

Files you send to the phone are also on its clipboard: long-press in another app and choose *Paste*. Files sent together are
pasted together. Each app decides what it accepts, and many only take pictures. For the others, tap *Share* in ClipShot's
message about the file, or attach it from `Download/ClipShot`.

## Security

- All traffic is TLS, on every route. The phone accepts only the certificate of the laptop it was paired with, and
  proves itself with a secret key it got while pairing. The pairing code works once, for 10 minutes and 5 tries, and is
  tied to the laptop's certificate, so nobody can slip in between.
- Screens are never shared silently: Android asks on the phone each time, and the desktop asks on the laptop (there you
  can choose to have it remembered).
- The phone sees only the folders you turned on for it, without hidden files and without links that lead out of them. Whoever
  has your unlocked phone can open them too, so choose them with that in mind.
- Text that password managers mark as secret is never sent.
- The app shows the last five things from the laptop, to copy or open them again. Copied texts among them are only in memory,
  copied pictures in the app's private storage, and both are gone after an hour.
- When the laptop is back in the phone's network, it says so with a small packet that only it can make and that works once.
  Others can't use that to keep your phone awake.
- `clipshot reset` locks out every paired phone.

## Limits

- Only Android and GNOME so far. The phone app, relay and most of the laptop service don't depend on GNOME; the
  clipboard part ([`laptop/extension`](laptop/extension)) does. KDE, Windows, macOS and iOS would each need their own.
- Bluetooth has been tried with one phone and one laptop (Samsung Galaxy A05, Ubuntu 26.04). Not yet tried outside of
  tests: screen sharing over Bluetooth and the relay on Cloudflare. If one of them fails for you, please report it.
- Screenshots and files that are waiting survive a restart of the phone. For that the app keeps a copy of the files until they
  are through, as long as that leaves 500 MB free. Text that is waiting doesn't survive it.
- Text that couldn't be sent within 10 minutes is dropped, so that it doesn't replace something newer on the laptop.
- Screen sharing has no sound, and you can't control the other device.
- To save battery, the phone fetches things from the laptop only while its screen is on. What it sends goes out anytime. With
  the screen off it only listens for being rung, and sleeps while it does. See [Battery and memory](#battery-and-memory).

## Battery and memory

The app keeps running, but does as little as possible. It waits for news instead of asking for it again and again:

- **Screen off, laptop in reach:** one request waits at the laptop for nine minutes (five over the internet), and the phone
  sleeps. Its answer wakes the phone, as a chat message would. The battery level is told when that request is renewed, not
  with every percent.
- **Screen off, laptop away:** the phone looks after 15 and 30 minutes, after an hour, and then every two hours. It needn't
  look more often, because the laptop knocks when it is back.
- **Screen on, laptop away:** it looks often at first, then less and less, at most every five minutes. On mobile data alone it
  doesn't try the addresses that only exist in your Wi-Fi.
- **The app's screens** draw themselves when something has changed, and are idle otherwise.

On the laptop, nothing asks the phone for news on a timer either; the phone reports them. Pictures are converted and read in
helpers that end afterwards, so the memory they need is given back, and screen sharing is only loaded when it is used.

## For developers

```bash
android/build.sh
```

```bash
tests/run.sh
```

`build.sh` expects a JDK 17 in `.tools/jdk` and an Android SDK (platform and build-tools 34) in `.tools/sdk`. It creates
`android/signing.jks` on first use. **Keep a private backup of that file:** phones only accept updates signed with it.

`run.sh` takes about 20 seconds and 2 GB of memory, and uses folders of its own. Run it once at a time, all of it or one part
(`tests/run.sh relay`). It runs the phone's real networking code against the real
laptop service over all three routes, with a laptop that suddenly vanishes, comes back and knocks, or forgets the phone, and
through opening and closing Bluetooth.
Bluetooth is played by `tests/desk.py`, which is as strict as the real one about what a service has to ask for. Next to
that are unit tests for everything that decides something: which route, when to try again, what to tell the user, video
quality, resuming uploads, pairing codes, which files the phone may open, when to warn about the battery, whether the phone
rings, what is on its way, reading text, the window with the phone's screen.

| Part | What it does |
|---|---|
| `laptop/clipshot.py` | service and commands: pairing, clipboard, HTTPS interface |
| `laptop/share.py` | arrivals, resumable uploads, things waiting for the phone |
| `laptop/bridges.py` | Bluetooth and relay |
| `laptop/phone.py`, `folders.py`, `words.py` | the phone's battery and ringing, the folders it may open, reading text in pictures |
| `laptop/pictures.py` | converting and comparing pictures, in a process of its own |
| `laptop/screen.py`, `inbox.py` | screen sharing, the window |
| `android/src/…/Link.java`, `Tunnel.java`, `Pace.java` | the phone's networking, plain Java |
| `android/src/…/Knock.java`, `Moves.java` | hearing that the laptop is back, what is on its way; plain Java |
| `android/src/…/Chooser.java`, `Retry.java`, `Advice.java`, `State.java` | which route, when to try again, what to say; plain Java |
| `android/src/…/Waiting.java`, `Health.java`, `Ringer.java` | what waits, battery, ringing |
| `android/src/…/Page.java`, `LinkFigure.java` and the `…Activity.java` | the app's screens: what they are made of, the drawing at the top |
| `android/src/…/Routes.java`, `SyncService.java` | the routes themselves, everything in the background |
| `relay/core.mjs` | the relay's rules, used by both `worker.mjs` and `server.mjs` |

## License

Licensed under the [MIT License](LICENSE).
