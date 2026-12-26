"""What the phone says about itself: battery, storage, sound, and when that is worth a message. And whether it rings."""
import threading
import time

LOW, VERY_LOW = 20, 10
RING_SECONDS = 600  # someone looking for the phone looks longer than it takes to answer
RING_LASTS = 120  # after that the phone stops by itself (LONGEST_MS in Ringer.java)
ANSWER_SECONDS = 6  # a phone that can be reached has answered by then
CHARGERS = {"usb": "from a computer or a slow charger", "ac": "from a charger", "wireless": "wirelessly"}
SOUNDS = {"ring": "Sound on", "vibrate": "Vibrates only", "silent": "Silent"}


def at_least(version, wanted):
    """Whether an app version like "2.4" is at least the wanted one."""
    def numbers(v):
        return [int(n) if n.isdigit() else 0 for n in v.split(".")]
    return numbers(version) >= numbers(wanted)


def duration(minutes):
    if minutes < 60:
        return f"{minutes} min"
    return f"{minutes // 60} h" + (f" {minutes % 60} min" if minutes % 60 else "")


class Phone:
    def __init__(self):
        self.info = {}
        self.when = 0
        self.warned = 100  # the level of the last warning
        self.told_full = False

    def update(self, text):
        """Takes a report, one "name=value" a line. Returns what is worth a message: (title, text) or None."""
        said = dict(line.split("=", 1) for line in text.splitlines() if "=" in line)

        def number(name, low, high):
            value = said.get(name, "")
            return min(high, max(low, int(value))) if value.isascii() and value.isdigit() and len(value) < 16 else None
        level = number("battery", 0, 100)
        if level is None:
            raise ValueError("no battery level")
        self.info = {
            "battery": level, "plugged": said.get("plugged") if said.get("plugged") in CHARGERS else "",
            "charging": said.get("charging") == "1", "full": said.get("full") == "1", "left": number("left", 0, 6000),
            "warm": number("warm", 0, 100), "saver": said.get("saver") == "1",
            "free": number("free", 0, 10 ** 15), "total": number("total", 0, 10 ** 15),
            "sound": said.get("sound") if said.get("sound") in SOUNDS else "", "ringing": said.get("ringing") == "1",
            "model": "".join(c for c in said.get("model", "") if c.isprintable()).strip()[:40],
            "findable": said.get("findable") != "0",  # apps before 3.0 don't say
            "paused": said.get("paused") == "1"}
        self.when = time.time()
        return self._message()

    def _message(self):
        i = self.info
        if i["battery"] > LOW + 5:  # not just plugged in: a loose cable would repeat the warning every time
            self.warned = 100
        if i["plugged"]:
            full = i["full"] or i["battery"] == 100
            if full and not self.told_full:
                self.told_full = True
                return "Your phone is fully charged", "You can unplug it."
            # Unplugged for a moment at 100 %: not a second time.
            return None
        if i["battery"] < 95:
            self.told_full = False
        limit = VERY_LOW if i["battery"] <= VERY_LOW else LOW
        if i["battery"] <= limit < self.warned:
            self.warned = limit
            return f"Your phone's battery is at {i['battery']}%", "It isn't charging."
        return None

    def icon(self):
        i = self.info
        if i["full"] and i["plugged"]:
            return "battery-level-100-charged-symbolic"
        kind = "-charging" if i["charging"] else "-plugged-in" if i["plugged"] else ""
        return f"battery-level-{i['battery'] // 10 * 10}{kind}-symbolic"

    def view(self):
        """For the window and the top bar; None as long as the phone hasn't said anything."""
        if not self.info:
            return None
        i, lines = self.info, []
        if i["full"] and i["plugged"]:
            power = "fully charged"
        elif i["charging"]:
            power = "charging" + (f", full in about {duration(i['left'])}" if i["left"] else "")
        else:
            power = "plugged in, but not charging" if i["plugged"] else "not charging"
        lines.append(("Battery", f"{i['battery']}%, {power}"))
        if i["charging"] and not i["full"]:
            lines.append(("Charging", CHARGERS[i["plugged"]] if i["plugged"] else "yes"))
        if i["warm"] is not None:
            lines.append(("Temperature", f"{i['warm']} °C" + (", hot" if i["warm"] >= 43 else "")))
        if i["saver"]:
            lines.append(("Power saving", "on"))
        if i["total"]:
            lines.append(("Storage", f"{(i['free'] or 0) / 1e9:.1f} GB free of {i['total'] / 1e9:.0f} GB"))
        if i["sound"]:
            lines.append(("Sound", SOUNDS[i["sound"]]))
        return {"battery": i["battery"], "charging": i["charging"], "plugged": bool(i["plugged"]), "icon": self.icon(),
                "power": power, "ringing": i["ringing"], "lines": lines, "when": self.when, "model": i["model"],
                "findable": i["findable"]}


class Ring:
    """Whether the phone is being rung. What was asked for here is known at once; the phone's own word comes later, or
    never when it can't be reached. So there is always something to stop, and it always says what is really the case."""
    OFF, ASKED, RINGING, STOPPING = "", "asked", "ringing", "stopping"

    def __init__(self, clock=time.monotonic):
        self.clock = clock
        self.lock = threading.RLock()  # the phone's answers and this laptop's buttons come from different threads
        self.kind, self.since, self.until = self.OFF, 0, 0
        self.loud = False  # the phone has got to know that it should ring, and hasn't been heard to be quiet since

    def _be(self, kind, seconds=0):
        self.kind, self.since = kind, self.clock()
        self.until = self.since + seconds

    @property
    def state(self):
        with self.lock:
            if self.kind and self.clock() > self.until:
                if self.kind != self.ASKED:
                    self.loud = False
                self._be(self.OFF)
            return self.kind

    def start(self):
        with self.lock:
            if self.state != self.RINGING:  # else it only goes on for longer
                self._be(self.ASKED, RING_SECONDS)

    def heard(self):
        """The phone has fetched the wish that it should ring. From here on only the phone itself can end it."""
        with self.lock:
            self.loud = True

    def stop(self):
        """Returns whether the phone has to be told. Not when it never got to know that it should ring."""
        with self.lock:
            tell = self.loud or self.state != self.ASKED
            self._be(self.STOPPING if tell else self.OFF, RING_LASTS)
            return tell

    def answered(self, ok):
        """The phone's answer to being rung. When it was told to stop meanwhile, that answer is still to come."""
        with self.lock:
            self.loud = ok
            if self.state in (self.ASKED, self.RINGING):
                self._be(self.RINGING if ok else self.OFF, RING_LASTS)

    def quiet(self):
        """The phone has stopped because this laptop asked it to."""
        with self.lock:
            if self.state == self.STOPPING:
                self.loud = False
                self._be(self.OFF)

    def reported(self, ringing):
        """The phone says so by itself, for example because someone has found it."""
        with self.lock:
            if ringing:
                self.loud = True
                if self.state in (self.OFF, self.ASKED):
                    self._be(self.RINGING, RING_LASTS)
            elif self.state in (self.RINGING, self.STOPPING):
                self.loud = False
                self._be(self.OFF)

    def view(self):
        """For the window, the top bar and the message: {} when there is nothing to stop."""
        state = self.state
        if not state:
            return {}
        late = self.clock() - self.since > ANSWER_SECONDS
        title, detail, button = {
            self.ASKED: ("Ringing your phone…", "", "Cancel") if not late else
                        ("Can't reach your phone yet", "It rings as soon as it can be reached.", "Cancel"),
            self.RINGING: ("Your phone is ringing", "It stops when you stop it here or unlock the phone.", "Stop ringing"),
            self.STOPPING: ("Stopping…", "", "") if not late else
                           ("Can't reach your phone to stop it", "It stops by itself within two minutes.", "Try again"),
        }[state]
        return {"state": state, "title": title, "detail": detail, "button": button}
