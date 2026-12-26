# Notes for the reviewer: 2.5 → 3.0

What was asked for: a better design on the laptop and the phone, more features, less battery and memory without switching the
app off, and no more mistakes in the logic. The example: a phone that was rung from the laptop kept ringing until someone
opened it, because the laptop offered no way to stop it.

This describes what was wrong, what is different now, what was measured, and what nobody has checked yet. Notes about earlier
versions are in [REVIEW-older.md](REVIEW-older.md).

## The ringing

2.5 could already tell the phone to be quiet, but hardly anyone could find that: there was a button inside the battery's
popover, and a command. The menu went on offering *Ring my phone*, which rang it again; the message on the laptop said to
stop it *on the phone*; and a ring that waited for a phone out of reach couldn't be taken back at all. Behind all of that,
the laptop didn't know whether the phone was ringing. It only found out with the phone's next report about its battery.

Now there is one place that knows, `Ring` in `phone.py`: asked → ringing → stopping → off. Everything that shows ringing reads
it, and whatever offers *Ring* turns into *Stop ringing* or *Cancel ringing*:

- the window, the top bar (a button that is only there meanwhile), the quick settings, the message on the screen, which stays
  until it is over, and `clipshot ring stop`;
- on the phone: opening the app, *Found it* in the app or its message, and unlocking.

If the phone doesn't answer within 6 seconds, the laptop says so instead of claiming that it rings. A ring nobody has picked up
yet is simply taken back. If the phone was switched off in the middle of it, the laptop stops believing it after two minutes.

## The other mistakes

All of these were in 2.5. The rule behind most of the fixes: **what can be started can be stopped, in the same place and from
both sides.**

| What was wrong | Now | Where |
|---|---|---|
| Files waiting for the phone, or halfway there, couldn't be cancelled | ✕ in both lists *On the way*. Sending stops in the middle, and nothing half finished stays behind | `App.cancel`, `Handler.send_file`; `SyncService.cancel`, `Moves` |
| On the phone, only everything that waited could be given up at once, and sending older screenshots couldn't be stopped | each thing has its own ✕ | `Moves`, `SyncService.cancel` |
| The laptop's window started screens, but couldn't stop them. When the laptop's screen was stopped with GNOME's own button, the phone connected again and got it back, because GNOME remembers the permission | both are stopped where they are started. A stopped viewer is told so and refused, until someone opens a new one | `screen.py` `Watch`, `ended`; `WatchActivity` |
| *Pause* said that nothing is shared, but left shared screens running, on both sides | pausing ends both, and none can be started until it is over. The laptop's folders can't be opened meanwhile either | `App.switch`, `SyncService`, `CastActivity.refused`, `FilesActivity.ask` |
| While the laptop was paused, the phone was refused, and **gave up what it had for it**: files that had waited for hours, and new screenshots. For older ones it even said "All 40 screenshots are on the laptop", though none was | they wait, the app says *Paused on the laptop*, and all goes on by itself afterwards. Only what arrived is counted | `Link.NotNow`, `SyncService.deliver`, `sendOlderScreenshots` |
| A paused laptop said that nothing is shared, but went on sending files to the phone | they wait there too, also when they were halfway. Ringing still works | `Outbox._next`, `Todo.hand_out`, `Handler.paused` |
| The same with a full disk on the laptop: refused, and given up. With a big file, the laptop only hung up in the middle, and the phone tried again and again | the laptop says it before anything is sent; the file waits, the app shows why, and tries again every 5 minutes | `Uploads.room`, `Link.NotNow` |
| A file too big for the phone's free space came in until the phone was full, failed without a word, and started again with every connection | refused at once, and both sides say so | `Inbox.needRoom` |
| Screenshots that still waited when a pause on the phone began were dropped with those taken during it | they go out afterwards; only those from the pause itself never do | `SyncService.sendNewScreenshots`, `Store.pausedAfter` |
| A picture shared to the app during a pause was dropped, a file waited | both wait | `SyncService.sendOutgoing` |
| The laptop called a paused phone "away", and offered to ring it | the window and the quick settings say that it is paused there, and why it can't be rung | `App.phone_paused`, `App.no_ring` |
| With ringing switched off on the phone, the laptop offered it anyway, and it failed | the phone tells, and the laptop shows it | `findable` in `Health` and `phone.py` |
| The pairing code stayed valid for 10 minutes after its dialog was closed | closing the dialog cancels it | `Pairing.cancel` |
| After five wrong codes, or a cancelled one, the laptop said "Phone paired" | it says what became of the code | `Pairing.state` |
| A forgotten phone wasn't told, and what waited for it went to the next one | its waiting request ends and the next is refused, and with that it stops ringing; the list is emptied | `App.forget`, `Outbox.forget_phone`, `Todo.clear` |
| Three warnings about a low battery within 15 minutes, because of a loose cable | the next one only after it was above 25% | `Phone._message` |
| Clicking an older message on the laptop did nothing | each message keeps its own buttons | `Notices` |
| *Clear* was final, and single things couldn't be deleted | *Delete* and *Clear*, both with *Undo*; files go to the trash | `Arrivals.hide`, `drop`, `Window.take_away` |
| "Now tap the message on your phone", also when the phone was away | says what is really going to happen | `Window.screen` |
| The last thing copied stayed in the service's memory without end | gone after 10 minutes, when it could no longer be used anyway | `Outbox.expire` |
| When the laptop went out of reach during a file, the phone was kept awake for up to two minutes, for nothing | let go in every case | `SyncService.doTodo`, `sendFiles` |
| The page with the laptop's screen kept the phone's screen on, also when it only said "Connection lost" | only while there is a picture to come | `WatchActivity.end` |
| Pairing with another laptop left the screen shown on the one before | ends | `MainActivity` |

## Battery and memory

Nothing is switched off after a while. What went is work that nobody needed:

| 2.5 | 3.0 | Where |
|---|---|---|
| Laptop away: the phone looks for it every 10 to 30 minutes, all night | after 15, 30 and 60 minutes, then every 2 hours, because the laptop **knocks** when it is back | `Knock`, `Doorbell`, `receiveLoop` |
| Each time the screen goes on, a whole series of searches | one, if the laptop has been away for long | `Retry.nudge` |
| Screen on, not connected over Wi-Fi: looks for something faster every 20 s | 20 s, then less and less, up to 5 minutes | `improve` |
| Screen off: asks again every 5 minutes, and stays awake for 6 s to do it | every 9 minutes and 2 s on Wi-Fi; over the internet as before | `napSeconds` |
| Tells the battery level at every percent, also with the screen off | with the screen off only what matters (plugged in, 20%, 10%, full); the rest when it is awake anyway | `Health`, `sendHealth` |
| Any change in the gallery starts the search for the laptop again | only a new screenshot | `photos` |
| The app's screens ask twice a second whether there is news | they are told | `SyncService.watch` |
| On mobile data, tries the laptop's Wi-Fi addresses | doesn't | `Routes` |
| The laptop's window asks every 3 s, and decodes up to 300 pictures of 1 MB | is told; 60 at first, at most 180 small ones in memory | `inbox.py` |
| Pictures are decoded inside the service, and Python keeps the memory | in a helper that ends | `pictures.py`, `words.py` |

While the laptop is paused, the phone is told so with the answer it waits for anyway (`X-Paused`), and told again when that is
over. It doesn't try in between.

A **knock** is one UDP packet, signed with the phone's key and numbered with the time. The phone doesn't answer it; it only
makes it look for the laptop, over TLS, as always. It can't be made without the key, and each works once. After a restart of
the app, an old recording would work once more, and cost one search. An older app just doesn't listen.

### Measured

2.5 and 3.0 one after the other, on the same simulated phone (Android 14) and the same laptop. It has no real radio, so this
shows how often and how long the app is at work, not how many percent of the battery that is. 3.0 was measured shortly before its last
small fixes.

| | 2.5 | 3.0 |
|---|---|---|
| Screen off for 11 minutes, laptop in reach: phone kept awake | 12.0 s, in 2 times | 2.5 s, once |
| … processor time of the app, as Linux / Android counts it | 90 / 98 ms | 40 / 108 ms |
| Screen on, app in the background, 45 s: processor time | 113 ms | 157 ms |
| Laptop away, screen on, 40 s: processor time, packets | 213 ms, 6 | 249 ms, 6 |
| Memory of the app | 27 to 30 MB | 28 to 36 MB |
| Laptop service after 20 screenshots, each read for its text: memory | 100 MB, at most 121 | 44 MB, at most 44 |
| … processor time for that, helpers included | 31 s | 36 s |
| From *Stop ringing* on the laptop to silence, screen on / off | 638 / 155 to 217 ms | 49 to 245 / 53 to 115 ms |

So 3.0 lets the phone sleep more with the screen off, looks for a laptop that is away for long less often, and needs less
memory on the laptop. It is **not** better than 2.5 in processor time on the phone, in the first minute with the screen on,
or in the app's own memory. And starting a helper for each picture costs a little more processor time than it did inside the
service; nearly all of it is Tesseract. The 2.5 service in daily use on this laptop held 136 MB after 15 hours, most of it
swapped out.

## Design

Both sides now show the same thing first: the phone, and whether the two are connected.

- **Laptop.** The left side is the phone, drawn as full as its battery is; when it rings, it can be seen ringing. Under it is
  what can be done with it, and what is on its way. The right side is what it has sent, with search always there, and kinds
  to choose from. A screenshot is titled with its first clear line of text instead of "Screenshot". It works from 360 pixels
  wide.
- **Phone.** At the top, laptop and phone with the line between them: it shows connected, searching and out of reach. Below,
  four big buttons for what is done every day; what is set once has moved to ⚙. *On the way* is only there when something is.
- Colours have a contrast of at least 5.4:1 for text, in light and dark. Text can be enlarged: at 1.6 times, the big buttons
  go below each other. Everything without words has a name for screen readers.

## New

Cancelling, stopping and undoing as above; a list *On the way* with the progress on both sides; the last five things from the
laptop in the app; pause, resume and *Forget the phone* in the laptop's window; dropping or pasting files into it; a menu on
the right mouse button; a page with settings in the app; a new icon on both.

## Mistakes in 3.0 itself, found and fixed while reviewing it

Listed because the same places deserve a second look.

- The app crashed right after pairing: `showMoves` used a button that didn't exist yet. The pairing was lost with it, because
  it was saved a moment later. Both fixed (`MainActivity`, `Store.savePairing`).
- After cancelling, "Receiving …: 20%" stayed on the screen.
- The window said why a phone couldn't be rung; the quick settings still offered it, and nothing happened. Both ask
  `App.no_ring` now.
- The first fix for a full disk only worked for small files, because the laptop answered in the middle of sending. It showed
  when the check was made like the real case.
- `Outbox.expire` let go of its lock before it deleted. Something copied in just that moment could have gone with the old.
- `install.sh uninstall` left the new file `phone.addresses` behind.
- The fix for a paused laptop would have gone round in circles with a 2.5 laptop, which doesn't tell when its pause is over.
  The phone now only relies on that when the laptop says so (`Link.tellsPause`).
- The first draft of this document said that pausing on the phone ends shared screens. It didn't; only the laptop's side did
  that. Now both do.
- The simulated phone's video decoder got stuck once. That was the simulation's fault, but a real one can fail too, so the
  page now tries the one in software when the phone's own fails before the first picture.

## Checked

**Automatic** (`tests/run.sh`, all passed): 355 checks of the phone's code, most of them of its networking against the real
service on all three routes, the others of its rules (`ChooserTest`, `MovesTest`, `WaitingTest` …); 51 tests of the laptop's
in `test_parts.py` and `test_about.py`. New are ringing and stopping it, a full disk, cancelling in the middle of a file from
both sides, stopping a screen, the knock, forgetting a phone, and pausing in the middle of a file. The networking code of the
**2.5 app** with its own tests passes against the 3.0 laptop (257 checks).

**On the simulated phone**, with a service of its own: pairing; text, files and screenshots both ways; ringing and all the
ways to stop it, with the screen on and off, and the alarm volume put back; cancelling on either side, with no file left
behind; pausing on either side with something waiting, halfway, or a screen shared; no room for a file on either side;
forgetting the phone while it rings; screenshots taken while the laptop was gone; a sleeping phone that the laptop knocks at
(back in 1.2 s, then rung); both screens, also across a restart of the service; dark, and with large text; and the 3.0 app
with a **2.5 laptop**.

**In an invisible GNOME 50 desktop:** the window in light, dark and narrow, with either side paused, the phone away, no phone
at all, and a used-up pairing code; pasting, deleting and *Undo*; the button in the top bar and the quick settings, the
message that stays, the extension switched off and on; `install.sh` and `install.sh uninstall` in an empty home folder.

## Not checked, please look here first

- **A real phone.** Everything above was seen on a simulated one. What Samsung does to a sleeping app, how much battery a
  real radio needs for a day, and whether a real Wi-Fi passes a knock on to a sleeping phone, can only be seen there. If it
  doesn't, this is where 3.0 is worse than 2.5: a sleeping phone that lost the laptop finds it when its screen goes on or
  when it has something to send, but else only at its next look, which can be 2 hours away instead of 30 minutes. Until then
  it can't be rung.
- **The laptop waking up from real sleep.** `Doorbell` notices it by comparing two clocks. In the tests, the service was
  started again instead.
- Networks that keep devices apart, as on a campus: no knock gets through there. Tailscale carries them only to the address
  that the phone had there last.
- The 9 minutes over routers that forget a silent connection sooner. The alarm a minute after it is the way out.
- Bluetooth over a real radio with 3.0. The tests only play the adapter.
- A file that is coming in from the phone can only be stopped on the phone, not on the laptop.
- 2.5 on one side and 3.0 on the other work together, but the new things need 3.0 on both.