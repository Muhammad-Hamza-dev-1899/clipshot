#!/usr/bin/python3
"""ClipShot laptop side: shares the clipboard, screenshots, files and screens between this laptop and a phone.

  clipshot                  open the window with everything the phone sent (Super+Shift+V)
  clipshot pair             show a one-time code to type into the phone app
  clipshot send FILE...     send files or folders to the phone
  clipshot shots [DAYS]     fetch the phone's screenshots of the last days (default 1)
  clipshot phone-screen     ask the phone to show its screen here
  clipshot laptop-screen    ask the phone to watch this laptop's screen
  clipshot ring [stop]      make the phone ring, even when it is silent, or stop it
  clipshot relay URL|off    connect over the internet through this relay server
  clipshot status           show whether everything is running
  clipshot reset            forget paired phones
  clipshot serve            run the background service (systemd does this)

The phone always connects to the laptop, over TLS. The phone pins this laptop's
certificate and proves itself with a secret key that it received while pairing.
"""
import getpass
import hashlib
import hmac
import json
import os
import secrets
import select
import shutil
import socket
import ssl
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, unquote, urlparse

from gi.repository import Gio, GLib

from bridges import Bluetooth, Relay
from folders import Folders
from phone import ANSWER_SECONDS, Phone, Ring, at_least
from pictures import pixels, to_png
from share import CHUNK, RINGS, Arrivals, Todo, Uploads, place, plain, read_json, safe_name
from words import Words

PORT = int(os.environ.get("CLIPSHOT_PORT", "8747"))
CONFIG = Path(os.environ.get("CLIPSHOT_CONFIG", Path.home() / ".config/clipshot"))
PICTURES = Path(
    os.environ.get("CLIPSHOT_PICTURES")
    or GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_PICTURES)
    or Path.home() / "Pictures"
)
RUNTIME = Path(os.environ.get("XDG_RUNTIME_DIR", CONFIG))
LAPTOP_SHOTS = PICTURES / "Screenshots"
PHONE_SHOTS = PICTURES / "Phone Screenshots"
PHONE_FILES = Path(
    os.environ.get("CLIPSHOT_FILES")
    or Path(GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_DOWNLOAD) or Path.home() / "Downloads")
    / "From Phone"
)
CACHE = Path(os.environ.get("CLIPSHOT_CACHE", Path.home() / ".cache/clipshot"))

MAX_IMAGE = 40 * 1024 * 1024
MAX_TEXT = 200_000  # characters; Android can't take much more on its clipboard
FRESH_SECONDS = 600  # an older screenshot must not replace what was copied since
KNOCK_PORT = int(os.environ.get("CLIPSHOT_KNOCK_PORT", PORT))  # where the phone listens; see Doorbell
POLL_SECONDS = 50
ASLEEP_SECONDS = 600  # a phone with its screen off only waits to be rung, and wakes up for every answer
PAIR_SECONDS = 600
PAIR_TRIES = 5
CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"  # no 0/O or 1/I

BUS_NAME = "org.clipshot.Clipboard"
BUS_PATH = "/org/clipshot/Clipboard"
SERVICE_NAME = "org.clipshot.Service"
SERVICE_PATH = "/org/clipshot/Service"
SERVICE_XML = f"""<node><interface name="{SERVICE_NAME}">
  <method name="TextCopied"><arg type="s" direction="in"/></method>
  <method name="ImageCopied"><arg type="ay" direction="in"/></method>
  <method name="GetState">
    <arg type="b" name="sharing" direction="out"/>
    <arg type="b" name="text" direction="out"/>
    <arg type="b" name="phone_connected" direction="out"/>
  </method>
  <method name="Set"><arg type="s" direction="in"/><arg type="b" direction="in"/></method>
  <method name="Status"><arg type="s" direction="out"/></method>
  <method name="Recent"><arg type="s" direction="out"/></method>
  <method name="Copy"><arg type="s" direction="in"/></method>
  <method name="Hide"><arg type="as" direction="in"/><arg type="b" direction="in"/></method>
  <method name="Drop"><arg type="as" direction="in"/><arg type="b" direction="in"/></method>
  <method name="Send"><arg type="as" direction="in"/></method>
  <method name="Cancel"><arg type="s" direction="in"/></method>
  <method name="StopScreen"><arg type="s" direction="in"/></method>
  <method name="CancelPair"/>
  <method name="Open"/>
  <method name="Forget"/>
  <method name="Ask"><arg type="s" direction="in"/><arg type="u" direction="in"/></method>
  <method name="Pair"><arg type="s" direction="out"/></method>
  <method name="Phone"><arg type="s" direction="out"/></method>
  <method name="Find"><arg type="s" direction="in"/><arg type="s" direction="out"/></method>
  <method name="TextIn"><arg type="s" direction="in"/><arg type="s" direction="out"/></method>
  <method name="CopyText"><arg type="s" direction="in"/></method>
  <method name="Folders"><arg type="s" direction="out"/></method>
  <method name="ShareFolder"><arg type="s" direction="in"/><arg type="b" direction="in"/></method>
  <signal name="Changed"/>
  <signal name="PhoneChanged"/>
  <signal name="Moving"/>
</interface></node>"""


def log(*args):
    print(*args, flush=True)


# ---------------------------------------------------------------- identity

def write_private(path, data):
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)
    os.replace(tmp, path)


def ensure_identity():
    CONFIG.mkdir(parents=True, exist_ok=True)
    CONFIG.chmod(0o700)
    cert, key = CONFIG / "cert.pem", CONFIG / "key.pem"
    if not (cert.exists() and key.exists()):
        old = os.umask(0o077)
        try:
            subprocess.run(
                ["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                 "-nodes", "-days", "7300", "-subj", "/CN=clipshot", "-keyout", str(key), "-out", str(cert)],
                check=True, capture_output=True)
        finally:
            os.umask(old)
    if not (CONFIG / "device.key").exists():
        write_private(CONFIG / "device.key", secrets.token_hex(32).encode())


def fingerprint():
    der = ssl.PEM_cert_to_DER_cert((CONFIG / "cert.pem").read_text())
    return hashlib.sha256(der).hexdigest()


def device_key():
    return (CONFIG / "device.key").read_text().strip()


def laptop_name():
    """The name given in Settings > About, else the host name without the user's name that Ubuntu puts in front."""
    try:
        for line in Path("/etc/machine-info").read_text().splitlines():
            if line.startswith("PRETTY_HOSTNAME="):
                name = " ".join(line.split("=", 1)[1].strip("\"' ").split())
                if name:
                    return name[:60]
    except OSError:
        pass
    host = socket.gethostname()
    return host.removeprefix(getpass.getuser() + "-") or host


def addresses():
    """This laptop's IPv4 addresses, without Docker's virtual networks."""
    found = []
    out = subprocess.run(["ip", "-j", "-4", "addr"], capture_output=True, text=True).stdout
    for iface in json.loads(out or "[]"):
        if iface["ifname"].startswith(("lo", "docker", "br-", "veth", "virbr")):
            continue
        found += [a["local"] + ("" if PORT == 8747 else f":{PORT}") for a in iface.get("addr_info", [])]
    return found


# ---------------------------------------------------------------- pairing

def pair_secret(code, fp):
    # Tied to the certificate: someone in the middle has a different one, so their proof fails.
    return hashlib.pbkdf2_hmac("sha256", code.encode(), ("clipshot-pair:" + fp).encode(), 200_000)


def proof(secret, who):
    return hmac.new(secret, who.encode(), hashlib.sha256).hexdigest()


class Pairing:
    lock = threading.Lock()
    file = CONFIG / "pair.json"

    @classmethod
    def start(cls):
        code = "".join(secrets.choice(CODE_ALPHABET) for _ in range(12))
        write_private(cls.file, json.dumps(
            {"code": code, "expires": time.time() + PAIR_SECONDS, "tries": PAIR_TRIES}).encode())
        return code

    @classmethod
    def cancel(cls):
        with cls.lock:
            cls.file.unlink(missing_ok=True)

    @classmethod
    def state(cls):
        """What has become of the code: "open" (can be used), "used", "guessed" (too many wrong ones), "old", "" (none)."""
        last = read_json(cls.file, {})
        if not last or last.get("used"):
            return "used" if last else ""
        if last.get("tries", 0) <= 0:
            return "guessed"
        return "open" if time.time() < last.get("expires", 0) else "old"

    @classmethod
    def check(cls, phone_proof):
        """Returns the laptop's own proof when the phone knows the code, else None."""
        with cls.lock:
            if cls.state() != "open":
                return None
            offer = json.loads(cls.file.read_text())
            secret = pair_secret(offer["code"], fingerprint())
            good = hmac.compare_digest(proof(secret, "phone").encode(), phone_proof.encode())
            write_private(cls.file, json.dumps({"used": True} if good else dict(offer, tries=offer["tries"] - 1)).encode())
            return proof(secret, "laptop") if good else None


# ---------------------------------------------------------------- laptop -> phone

class Settings:
    """The two switches in GNOME's quick settings: all sharing, and copied text."""
    file = CONFIG / "settings.json"

    def __init__(self):
        self.sharing = self.text = True
        try:
            saved = json.loads(self.file.read_text())
            self.sharing, self.text = bool(saved["sharing"]), bool(saved["text"])
        except (OSError, ValueError, KeyError, TypeError):
            pass

    def set(self, name, on):
        if name not in ("sharing", "text"):
            raise ValueError("unknown setting")
        setattr(self, name, on)
        write_private(self.file, json.dumps({"sharing": self.sharing, "text": self.text}).encode())


class Outbox:
    """Holds what was last copied on the laptop, in memory only, until the phone asks for it."""

    def __init__(self, settings):
        self.settings = settings
        self.cond = threading.Condition()
        self.items = {}  # kind -> (id, data)
        self.last_id = 0
        self.last_image = (None, 0)
        self.polls = self.asleep = 0  # requests that are waiting, and those of a phone with its screen off
        self.last_poll = self.last_asked = 0  # when the last request ended and when one began
        self.todo = None
        self.era = 0  # requests of an earlier one end

    def _put(self, kind, data):
        with self.cond:
            self.last_id = max(self.last_id + 1, int(time.time() * 1000))
            self.items[kind] = (self.last_id, data)
            self.cond.notify_all()

    def put_text(self, text):
        if self.settings.sharing and self.settings.text and text.strip() and len(text) <= MAX_TEXT:
            self._put("text", text.encode())
            log("laptop text ready for phone")

    def put_image(self, png):
        if not self.settings.sharing or len(png) > MAX_IMAGE:
            return
        # PrtSc both saves a file and copies the picture. The bytes differ, the pixels don't.
        look = pixels(png)
        with self.cond:
            before, when = self.last_image
            self.last_image = (look, time.time())
            if look == before and time.time() - when < 10:
                return
        self._put("image", png)
        log("laptop image ready for phone")

    def forget(self, *kinds):
        with self.cond:
            for kind in kinds:
                self.items.pop(kind, None)

    def expire(self):
        """Forgets what nobody will get any more: a picture can be 40 MB, and a text may be private."""
        with self.cond:
            self.items = {kind: item for kind, item in self.items.items() if time.time() - item[0] / 1000 < FRESH_SECONDS}

    def _newest(self, after, kinds):
        fresh = [(i, kind, data) for kind, (i, data) in self.items.items()
                 if kind in kinds and i > after and time.time() - i / 1000 < FRESH_SECONDS]
        return max(fresh, default=None)

    def _next(self, after, kinds, todo_after, only):
        found = self._newest(after, kinds)
        if not self.settings.sharing:
            only = RINGS  # everything else waits until that is over; see Handler.todo
        if not found and todo_after is not None and self.todo.newer(todo_after, only):
            return self.todo.seq, "todo", b""
        return found

    def wait_newer(self, after, seconds, kinds, todo_after=None, only=None, gone=None):
        """only: the kinds of things to do that count. gone: tells whether the phone has hung up."""
        end, asleep = time.monotonic() + seconds, bool(only)
        with self.cond:
            era = self.era
            self.polls += 1
            self.asleep += asleep
            self.last_asked = time.time()
            try:
                while True:
                    found, left = self._next(after, kinds, todo_after, only), end - time.monotonic()
                    if self.era != era:
                        return None
                    if found or left <= 0 or gone and gone():
                        return found
                    self.cond.wait(min(left, 2) if gone else left)
            finally:
                self.polls -= 1
                self.asleep -= asleep
                self.last_poll = time.time()

    def ask_again(self):
        """Ends the requests that are waiting. A phone that is still there asks again at once."""
        with self.cond:
            self.era += 1
            self.cond.notify_all()

    def forget_phone(self):
        """Its next request is refused, and so it learns that it was forgotten."""
        with self.cond:
            self.items.clear()
        self.ask_again()

    def phone_asleep(self):
        return 0 < self.polls == self.asleep

    def phone_connected(self):
        return self.polls > 0 or time.time() - self.last_poll < 3


class ScreenshotWatcher:
    def __init__(self, outbox):
        self.outbox = outbox
        self.seen = {}
        LAPTOP_SHOTS.mkdir(parents=True, exist_ok=True)
        try:
            self.monitor = Gio.File.new_for_path(str(LAPTOP_SHOTS)).monitor_directory(
                Gio.FileMonitorFlags.WATCH_MOVES, None)
            self.monitor.connect("changed", self.changed)
        except GLib.Error as e:  # Linux allows each user only so many of these, and other apps may have taken them all
            log("looking for new screenshots every 2 seconds:", e.message)
            GLib.timeout_add_seconds(2, self.look)

    def look(self):
        try:
            if time.time() - LAPTOP_SHOTS.stat().st_mtime < 60:
                pictures = [p for p in LAPTOP_SHOTS.iterdir() if self.is_shot(p)]
                if pictures:
                    self.offer(max(pictures, key=lambda p: p.stat().st_mtime))
        except OSError:
            pass  # deleted meanwhile
        return True

    @staticmethod
    def is_shot(path):
        return path.suffix.lower() in (".png", ".jpg", ".jpeg") and not path.name.startswith(".")

    def changed(self, _monitor, file, other, event):
        kinds = Gio.FileMonitorEvent
        if event == kinds.RENAMED:
            file = other
        elif event not in (kinds.CREATED, kinds.CHANGES_DONE_HINT, kinds.MOVED_IN):
            return
        path = Path(file.get_path())
        if self.is_shot(path):
            GLib.timeout_add(150, self.offer, path)

    def offer(self, path):
        try:
            stat = path.stat()
            stamp = (stat.st_mtime_ns, stat.st_size)
            if self.seen.get(path) == stamp or time.time() - stat.st_mtime > 60:
                return False
            png = to_png(path.read_bytes())
        except (OSError, ValueError):
            return False  # still being written; the "changes done" event follows
        self.seen = {path: stamp}
        self.outbox.put_image(png)
        return False


# ---------------------------------------------------------------- phone -> laptop

class Clipboard:
    """Hands content to the GNOME extension, the only thing allowed to set the clipboard."""

    def __init__(self, bus):
        self.lock = threading.Lock()
        self.pending = None  # (method, argument, time) kept while the screen is locked
        self.bus = bus
        Gio.bus_watch_name_on_connection(
            self.bus, BUS_NAME, Gio.BusNameWatcherFlags.NONE, lambda *_: self.flush(), None)

    def copy_image(self, png):
        path = RUNTIME / f"clipshot-{os.getpid()}.png"
        with self.lock:
            write_private(path, png)
            self.pending = ("SetImage", str(path), time.time())
        return self.flush()

    def copy_text(self, text):
        with self.lock:
            self.pending = ("SetText", text, time.time())
        return self.flush()

    def _settled(self, method, argument):
        self.pending = None
        if method == "SetImage":  # the desktop has its own copy now, and this folder is in memory
            Path(argument).unlink(missing_ok=True)

    def flush(self):
        with self.lock:
            if not self.pending:
                return True
            method, argument, when = self.pending
            if time.time() - when > FRESH_SECONDS:
                self._settled(method, argument)
                return False
            try:
                self.bus.call_sync(BUS_NAME, BUS_PATH, BUS_NAME, method,
                                   GLib.Variant("(s)", (argument,)), None,
                                   Gio.DBusCallFlags.NO_AUTO_START, 5000, None)
            except GLib.Error as e:
                log("clipboard not available yet:", e.message)
                return False
            self._settled(method, argument)
            log("copied from phone:", "text" if method == "SetText" else "image")
            return True


class Control:
    """What the GNOME extension talks to: reports copies made here, and the switches."""

    def __init__(self, bus, outbox, settings, app):
        self.outbox, self.settings, self.app, self.bus = outbox, settings, app, bus
        info = Gio.DBusNodeInfo.new_for_xml(SERVICE_XML).interfaces[0]
        bus.register_object(SERVICE_PATH, info, self.call, None, None)
        Gio.bus_own_name_on_connection(bus, SERVICE_NAME, Gio.BusNameOwnerFlags.NONE, None, None)

    def call(self, _bus, _sender, _path, _iface, method, args, invocation):
        try:
            answer = None
            if method == "TextCopied":
                self.outbox.put_text(args.unpack()[0])
            elif method == "ImageCopied":
                self.outbox.put_image(args.get_child_value(0).get_data_as_bytes().get_data())
            elif method == "Set":
                self.app.switch(*args.unpack())
            elif method == "GetState":
                answer = GLib.Variant("(bbb)", (self.settings.sharing, self.settings.text, self.outbox.phone_connected()))
            elif method == "Status":
                answer = GLib.Variant("(s)", (json.dumps(self.app.status()),))
            elif method == "Recent":
                answer = GLib.Variant("(s)", (json.dumps(self.app.recent()),))
            elif method == "Copy":
                self.app.copy(args.unpack()[0])
            elif method == "Hide":
                ids, hidden = args.unpack()
                self.app.arrivals.hide(set(ids), hidden)
            elif method == "Drop":
                self.app.drop(*args.unpack())
            elif method == "Send":
                self.app.send(args.unpack()[0])
            elif method == "Cancel":
                self.app.cancel(args.unpack()[0])
            elif method == "StopScreen":
                self.app.stop_screen(args.unpack()[0])
            elif method == "Open":
                open_inbox()
            elif method == "CancelPair":
                Pairing.cancel()
            elif method == "Forget":
                self.app.forget()
            elif method == "Ask":
                self.app.ask(*args.unpack())
            elif method == "Phone":
                answer = GLib.Variant("(s)", (json.dumps(self.app.for_top_bar()),))
            elif method == "Find":
                answer = GLib.Variant("(s)", (json.dumps(self.app.find(args.unpack()[0])),))
            elif method == "TextIn":
                answer = GLib.Variant("(s)", (self.app.text_in(args.unpack()[0]),))
            elif method == "CopyText":
                self.app.clipboard.copy_text(self.app.text_in(args.unpack()[0]))
            elif method == "Folders":
                answer = GLib.Variant("(s)", (json.dumps(self.app.folder_choices()),))
            elif method == "ShareFolder":
                self.app.folders.set(*args.unpack())
            elif method == "Pair":
                code = Pairing.start()
                answer = GLib.Variant("(s)", (json.dumps(
                    {"code": "-".join(code[i:i + 4] for i in (0, 4, 8)), "addresses": addresses()}),))
            self.app.soon()
            invocation.return_value(answer)
        except (GLib.Error, ValueError, OSError) as e:
            invocation.return_dbus_error(SERVICE_NAME + ".Error", str(e))


class Notices:
    """Desktop notifications. A burst of arrivals becomes one notification that counts up."""
    WHERE = ("org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications")

    def __init__(self, bus):
        self.bus = bus
        self.lock = threading.Lock()
        self.burst, self.last, self.number = [], 0, 0
        self.actions = {}  # notification -> {button: what it does}
        for signal, act in (("ActionInvoked", self.clicked), ("NotificationClosed", self.closed)):
            bus.signal_subscribe(self.WHERE[0], self.WHERE[2], signal, None, None, Gio.DBusSignalFlags.NONE, act)

    def clicked(self, _bus, _sender, _path, _iface, _signal, args):
        number, button = args.unpack()[:2]
        if act := self.actions.get(number, {}).get(button):
            act()

    def closed(self, _bus, _sender, _path, _iface, _signal, args):
        self.actions.pop(args.unpack()[0], None)

    def show(self, title, body="", image=None, buttons=(), replace=0, stay=False):
        """buttons: (label, what it does) each; the first is also what a click on the message does. Returns its number."""
        hints = {"desktop-entry": GLib.Variant("s", "org.clipshot.Inbox")}
        if image:
            hints["image-path"] = GLib.Variant("s", GLib.filename_to_uri(str(image)))
        if stay:  # on the screen until it is dealt with
            hints["urgency"] = GLib.Variant("y", 2)
        acts = {f"b{n}": act for n, (_label, act) in enumerate(buttons)}
        names = [part for n, (label, _act) in enumerate(buttons) for part in (f"b{n}", label)]
        if buttons:
            acts["default"] = buttons[0][1]
            names = ["default", buttons[0][0], *names]
        try:
            number = self.bus.call_sync(*self.WHERE, "Notify", GLib.Variant("(susssasa{sv}i)", (
                "ClipShot", replace, "org.clipshot.Inbox", title, body, names, hints, -1)), None, 0, 3000, None).unpack()[0]
        except GLib.Error:
            return 0
        self.actions[number] = acts
        return number

    def close(self, number):
        self.actions.pop(number, None)
        self.bus.call(*self.WHERE, "CloseNotification", GLib.Variant("(u)", (number,)), None, 0, 3000, None, None)

    def arrived(self, item):
        with self.lock:
            now = time.time()
            same = now - self.last < 20
            self.burst = (self.burst if same else []) + [item]
            self.last = now
            shots = sum(i["kind"] == "shot" for i in self.burst)
            files = len(self.burst) - shots
            what = [f"{n} {word}{'s' if n > 1 else ''}" for n, word in ((shots, "screenshot"), (files, "file")) if n]
            image = item["path"] if item["name"].lower().endswith((".png", ".jpg", ".jpeg", ".webp")) else None
            self.number = self.show(" and ".join(what) + " from your phone", GLib.markup_escape_text(item["name"]), image,
                                    [("Show all", open_inbox)], self.number if same else 0)


def open_inbox():
    # Its own unit: a window must not disappear when the service restarts.
    subprocess.Popen(["systemd-run", "--user", "--quiet", "--collect", sys.executable,
                      str(Path(__file__).resolve()), "inbox"])


class App:
    """Ties the parts together; what the window, the panel menu and the phone's requests work with."""

    def __init__(self, bus, settings):
        self.bus, self.settings = bus, settings
        self.outbox = Outbox(settings)
        self.todo = self.outbox.todo = Todo(CONFIG, self.outbox.cond)
        self.arrivals = Arrivals(CONFIG, self.arrived)
        self.uploads = Uploads(CACHE / "incoming")
        self.clipboard = Clipboard(bus)
        self.notices = Notices(bus)
        self.bluetooth = Bluetooth(PORT)
        self.relay = Relay(CONFIG, PORT)
        self.relay.start()
        self.route = self.version = ""  # the phone's
        self.phone = Phone()
        self.ring, self.ring_notice, self.ring_told = Ring(), 0, None
        self.moving = {}  # what is being sent or received right now: id -> {name, done, size, out}
        self.shown, self.looking = None, False
        self.folders = Folders(CONFIG)
        self.doorbell = Doorbell(self)
        self.words = Words(CONFIG, changed=lambda: self.bus.emit_signal(None, SERVICE_PATH, SERVICE_NAME, "Changed", None))
        self.words.start(i["path"] for i in self.arrivals.recent(None) if i["path"])
        GLib.timeout_add_seconds(3, self.look)

    def arrived(self, item):
        if item and item["path"]:
            self.words.add(item["path"])
        self.bus.emit_signal(None, SERVICE_PATH, SERVICE_NAME, "Changed", None)
        if item and item["kind"] != "text":
            self.notices.arrived(item)

    def status(self):
        screens = sys.modules.get("screen")  # not loaded before a screen is shared, because it takes 20 MB
        there, todo, paused = self.outbox.phone_connected(), self.todo.pending(), self.phone_paused()
        return {"sharing": self.settings.sharing, "text": self.settings.text,
                "phone": there and not paused, "paused": paused, "asleep": self.outbox.phone_asleep(),
                "seen": 0 if there else int(self.outbox.last_poll),
                "about": self.phone.view(), "reading": self.words.state, "route": self.route, "version": self.version,
                "paired": (CONFIG / "paired").exists(), "relay": self.relay.state,
                "bluetooth": self.bluetooth.state(), "pairing": Pairing.state(), "ring": self.ring.view(),
                "watched": bool(screens and screens.being_watched()), "casting": bool(screens and screens.showing_phone()),
                "asked": [i["kind"] for i in todo if i["kind"] in ("cast", "watch")],
                "waiting": [i["name"] for i in todo if i["kind"] == "file"], "moves": self.moves(todo)}

    def phone_paused(self):
        """It said so, and hasn't asked for anything since."""
        return bool(self.phone.info.get("paused")) and self.outbox.last_asked < self.phone.when

    def moves(self, todo):
        """What is on its way in either direction, and what waits for the phone. "done" is None as long as nothing moves."""
        moving = {i: dict(m) for i, m in list(self.moving.items())}
        waiting = [{"id": i["id"], "name": i["name"], "size": i["size"], "done": None, "out": True}
                   for i in todo if i["kind"] == "file" and i["id"] not in moving]
        asked = [{"id": i["id"], "name": f"Screenshots of the last {i['days']} days" if i["days"] > 1 else
                  "Screenshots of the last 24 hours", "size": 0, "done": None, "out": False} for i in todo if i["kind"] == "shots"]
        return [dict(m, id=i) for i, m in moving.items()] + waiting + asked

    def no_ring(self):
        """Why the phone can't be rung, in two words for a menu and as a whole sentence. Empty when it can."""
        if not (CONFIG / "paired").exists():
            return "no phone yet", "No phone is paired yet. Open ClipShot and choose “Pair a phone”"
        if self.phone_paused():
            return "paused there", "ClipShot is paused on the phone. Resume it there first"
        if self.version and not at_least(self.version, "2.5"):
            return "old app there", f"The app on the phone is too old for this ({self.version}). Install 2.5 or later"
        if self.phone.info and not self.phone.info["findable"]:
            return "turned off there", "Ringing is turned off on the phone. Turn it on there in ClipShot's settings"
        return "", ""

    def for_top_bar(self):
        """Without "icon" there is nothing to see, because the phone hasn't been heard of for a while."""
        view, box, ring = self.phone.view(), self.outbox, self.ring.view()
        now = {}
        if view and not self.phone_paused() and (box.phone_connected() or time.time() - max(box.last_poll, view["when"]) < 90):
            now = {k: view[k] for k in ("battery", "charging", "icon", "power")}
        # "ringing" is for extensions before 3.0, which only know that.
        return dict(now, ring=ring, ringing=bool(ring), paused=self.phone_paused(), no_ring=self.no_ring()[0])

    def look(self):
        """Tells the window and the top bar when something has changed, and forgets what is too old."""
        self.outbox.expire()
        self.doorbell.look()
        self.tell_ring()
        before, self.shown = self.shown, self.status()
        if before != self.shown:  # progress alone comes several times a second, and is only for the window
            only_moves = before and dict(before, moves=0) == dict(self.shown, moves=0)
            self.bus.emit_signal(None, SERVICE_PATH, SERVICE_NAME, "Moving" if only_moves else "PhoneChanged", None)
        return True

    def soon(self):
        """Has a look right after what is going on now, from any thread. Many calls in between become one."""
        def look():
            self.looking = False
            self.look()
            return False
        if not self.looking:
            self.looking = True
            GLib.timeout_add(30, look)

    def report(self, text):
        message = self.phone.update(text)
        self.ring.reported(self.phone.info["ringing"])
        if message:
            log(message[0])
            self.notices.show(*message)
        self.soon()

    def recent(self):
        lines = self.words.captions()
        return [dict(i, caption=lines.get(i["path"], "")) for i in self.arrivals.recent()]

    def switch(self, name, on):
        """The switches for all sharing and for copied text."""
        self.settings.set(name, on)
        if not on:
            self.outbox.forget("text", *(["image"] if name == "sharing" else []))
        if name == "sharing":
            if not on:  # paused means that nothing is seen any more either
                self.stop_screen("both")
            self.outbox.ask_again()  # the answer tells the phone, and it goes on by itself when the pause is over

    def stop_screen(self, which):
        if which not in ("watch", "cast", "both"):
            raise ValueError("unknown screen")
        for kind in ("watch", "cast"):  # not even begun
            if which in (kind, "both"):
                self.todo.drop(kind)
        if screens := sys.modules.get("screen"):
            if which != "cast":
                screens.stop_watching()
            if which != "watch":
                screens.stop_showing()

    def drop(self, ids, trash):
        """What was taken off the list is gone for good now. trash: its files as well, to where they can be got back from."""
        for path in self.arrivals.drop(set(ids)):
            if trash and os.path.exists(path):
                try:
                    Gio.File.new_for_path(path).trash(None)
                except GLib.Error as e:
                    self.notices.show("Could not move a file to the trash", GLib.markup_escape_text(e.message))

    def cancel(self, item_id):
        """Takes something off the list for the phone, a file also in the middle of it; see Handler.send_file."""
        item = self.todo.find(item_id)
        if not item or item["kind"] not in ("file", "shots"):
            raise ValueError("Too late: the phone has it already")
        self.todo.done(item_id)
        self.unpack(item)

    @staticmethod
    def unpack(item):
        """Removes the copy that was only made for sending."""
        if item["kind"] != "file":
            return
        folder = Path(item["path"]).parent
        if folder.parent == CACHE / "outgoing":
            shutil.rmtree(folder, ignore_errors=True)

    def forget(self):
        """The phone's key no longer opens anything, and what waited for it is dropped."""
        reset_pairing()
        for item in self.todo.clear():
            self.unpack(item)
        self.stop_screen("both")
        self.outbox.forget_phone()
        self.phone, self.ring = Phone(), Ring()
        self.doorbell.forget()
        self.route = self.version = ""

    def tell_ring(self):
        """Keeps one message on the screen while the phone rings, with the button that stops it."""
        view = self.ring.view()
        late = view.get("detail") if view.get("state") != Ring.RINGING else ""
        told = (view["title"], late) if view and (late or view["state"] == Ring.RINGING) else None
        if told == self.ring_told:
            return
        self.ring_told = told
        if told:
            stop = [(view["button"], lambda: self.ask("hush", 0))]
            self.ring_notice = self.notices.show(view["title"], view["detail"], buttons=stop, replace=self.ring_notice, stay=True)
        elif self.ring_notice:
            self.notices.close(self.ring_notice)
            self.ring_notice = 0

    def find(self, wanted):
        return self.words.find(wanted, self.arrivals.recent(None))[:300]

    def text_in(self, item_id):
        """The text in a picture from the phone."""
        item = self.arrivals.find(item_id)
        if not item:
            raise ValueError("that item is gone")
        text = item["text"] if item["kind"] == "text" else self.words.text(item["path"])
        if text:
            return text
        if item["kind"] != "text" and self.words.state == "missing":
            raise ValueError("To read text in pictures, install the package tesseract-ocr, then log in again")
        raise ValueError("No text found in it" if text == "" else "Still reading it. Try again in a moment")

    def folder_choices(self):
        """Every folder the phone may look into, and the usual ones to choose from."""
        usual = [GLib.get_user_special_dir(getattr(GLib.UserDirectory, "DIRECTORY_" + n))
                 for n in ("DOCUMENTS", "DOWNLOAD", "DESKTOP", "PICTURES")]
        chosen, home = list(self.folders.paths), str(Path.home())
        paths = list(dict.fromkeys([p for p in usual if p and p != home and os.path.isdir(p)] + chosen))
        return [{"path": p, "name": os.path.basename(p) or p, "on": p in chosen} for p in paths]

    def copy(self, item_id):
        item = self.arrivals.find(item_id)
        if not item:
            raise ValueError("that item is gone")
        if item["kind"] == "text":
            self.clipboard.copy_text(item["text"])
        else:
            self.clipboard.copy_image(to_png(Path(item["path"]).read_bytes()))

    def send(self, paths):
        missing = [p for p in paths if not os.path.exists(p)]
        if missing:
            raise ValueError("no such file: " + missing[0])
        threading.Thread(target=self._send, args=(paths,), daemon=True).start()

    def _send(self, paths):
        for path in map(Path, paths):
            try:
                if path.is_dir():
                    # The phone gets one file; a folder is packed first.
                    target = CACHE / "outgoing" / f"{time.time_ns()}"
                    target.mkdir(parents=True)
                    path = Path(shutil.make_archive(str(target / path.name), "zip", path))
                self.todo.add_file(path)
            except OSError as e:
                self.notices.show("Could not send " + path.name, str(e))
            if not self.outbox.phone_connected():
                self.doorbell.call()
            self.soon()
        if not self.settings.sharing:
            self.notices.show("Sharing is paused", "What you send goes to the phone when you resume.")

    def ask(self, what, days):
        if what not in ("shots", "cast", "watch", *RINGS):
            raise ValueError("unknown request")
        if what not in RINGS and not self.settings.sharing:
            raise ValueError("Sharing is paused. Resume it first")
        if what not in RINGS and self.phone_paused():
            raise ValueError("ClipShot is paused on the phone. Resume it there first")
        if what == "ring" and self.no_ring()[1]:
            raise ValueError(self.no_ring()[1])
        if what in RINGS:
            self.todo.drop("hush")
            if self.todo.drop("ring"):
                self.ring.heard()
            if what == "ring":
                self.ring.start()
            elif not self.ring.stop():
                self.soon()
                return
            GLib.timeout_add_seconds(ANSWER_SECONDS + 1, lambda: self.soon() or False)
        self.todo.add(what, days=days)
        if not self.outbox.phone_connected():
            self.doorbell.call()
        self.soon()

    def finished(self, item_id, ok):
        item = self.todo.done(item_id)
        if item and item["kind"] == "ring" and at_least(self.version, "2.5"):  # older ones say yes to everything
            self.ring.answered(ok)
            if not ok:
                self.notices.show("Your phone could not ring", "Ringing may be turned off in ClipShot on the phone.")
        elif item and item["kind"] == "hush":
            self.ring.quiet()
        elif item and item["kind"] == "file":
            self.unpack(item)
            self.notices.show("Sent to your phone" if ok else "Not saved on your phone", GLib.markup_escape_text(item["name"]))
        self.soon()

    # -------- finished uploads

    def shot(self, item_id, data, when=None, live=True):
        """A screenshot or shared picture. live: just taken, so it belongs on the clipboard."""
        png = to_png(data)
        name = time.strftime("Phone %Y-%m-%d %H-%M-%S", time.localtime(when)) + (
            ".png" if data.startswith(b"\x89PNG") else ".jpg")
        CACHE.mkdir(parents=True, exist_ok=True)
        tmp = CACHE / f"shot-{secrets.token_hex(8)}"
        tmp.write_bytes(data)
        path = place(tmp, PHONE_SHOTS, name)
        self.arrivals.add(item_id, "shot", path.name, path, when=when)
        return live and self.clipboard.copy_image(png)

    def file(self, item_id, part, name, kind, age):
        when = time.time() - max(0, age)
        if kind == "shot":
            data = part.read_bytes()
            part.unlink()
            return self.shot(item_id, data, when, live=age <= 60)
        path = place(part, PHONE_FILES, safe_name(name))
        self.arrivals.add(item_id, "file", path.name, path)
        return False


# ---------------------------------------------------------------- network

class Move:
    """Something that is going across right now, for the window. Small things are through before anyone could look."""
    def __init__(self, app, item_id, name, size, done, out):
        self.app, self.id, self.told = app, item_id, time.monotonic()
        self.about = {"name": name, "size": size, "done": done, "out": out}

    def at(self, done):
        self.about["done"] = done
        if time.monotonic() - self.told > 0.4:
            self.told = time.monotonic()
            self.app.moving[self.id] = self.about
            self.app.soon()

    def end(self):
        if self.app.moving.get(self.id) is self.about:  # else another connection has taken over
            del self.app.moving[self.id]
        self.app.soon()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "clipshot"
    sys_version = ""

    def log_message(self, *args):
        pass

    def reply(self, status, body=b"", headers=None, close=False):
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        if close:
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        self.wfile.write(body)

    def allowed(self):
        given = self.headers.get("Authorization", "")
        if hmac.compare_digest(given.encode(), ("Bearer " + device_key()).encode()):
            return True
        self.reply(401, close=True)
        return False

    def body(self, limit):
        try:
            size = int(self.headers.get("Content-Length", ""))
        except ValueError:
            size = -1
        if not 0 < size <= limit:
            self.reply(413, close=True)
            return None
        data = self.rfile.read(size)
        return data if len(data) == size else None

    def do_GET(self):
        if not self.allowed():
            return
        url = urlparse(self.path)
        app = self.server.app
        if url.path == "/ping":
            self.reply(200, b"ok")
        elif url.path == "/hello":
            config = app.relay.config()
            # "wait": this version answers a request for news (/next) after the time the phone asks for.
            lines = ["name=" + laptop_name(), "addresses=" + ",".join(addresses()), "wait=1", "rings=1",
                     "bluetooth=" + app.bluetooth.adapter().get("Address", "")]
            if config:
                lines += ["relay=" + config["url"], "room=" + app.relay.room(config)]
            (CONFIG / "paired").touch()
            self.reply(200, "\n".join(lines).encode())
        elif url.path == "/todo":
            # Tab-separated, names percent-encoded: trivial to read on the phone without a parser.
            items = app.todo.hand_out(None if app.settings.sharing else RINGS)
            if any(i["kind"] == "ring" for i in items):
                app.ring.heard()
            self.reply(200, "\n".join("\t".join(
                [i["kind"], i["id"], str(i.get("size", 0)), quote(i.get("name", "")), str(i.get("days", 0))])
                for i in items).encode(), self.paused())
        elif url.path.startswith("/file/"):
            item = app.todo.find(url.path[6:])
            if item and not app.settings.sharing:
                return self.reply(503)  # not 423: apps before 3.0 would give it up for good
            self.send_file(item["path"] if item and item["kind"] == "file" else None, item=item)
        elif url.path in ("/folder", "/get"):
            self.folder(url.path, parse_qs(url.query))
        elif url.path.startswith("/upload/"):
            item_id = unquote(url.path[8:])
            if app.arrivals.has(item_id):
                return self.reply(200, b"have")
            # Said before the phone sends anything: in the middle of it, it would only notice that the connection breaks.
            if not app.settings.sharing:
                return self.reply(423)
            have, total = app.uploads.offset(item_id), parse_qs(url.query).get("total", ["0"])[0]
            if total.isdecimal() and not app.uploads.room(int(total) - have):
                return self.reply(507)
            self.reply(200, str(have).encode())
        elif url.path == "/screen":
            self.watch(parse_qs(url.query))
        elif url.path == "/next":
            query = parse_qs(url.query)
            try:
                after = int(query.get("after", ["0"])[0])
                todo_after = int(query["todo"][0]) if "todo" in query else None
                asleep = "asleep" in query
                seconds = min(ASLEEP_SECONDS if asleep else POLL_SECONDS, max(1, int(query.get("wait", [POLL_SECONDS])[0])))
            except ValueError:
                return self.reply(400)
            outbox = app.outbox
            app.doorbell.seen(self.client_address[0])
            app.route = unquote(self.headers.get("X-Route", ""))[:40]
            app.version = unquote(self.headers.get("X-App", ""))[:20]
            app.soon()
            if after < 0:  # the phone was paused and wants to skip what it missed
                return self.reply(204, headers={"X-Last-Id": str(outbox.last_id)})
            # App versions before 1.2 don't know about text and would treat it as a picture.
            kinds = ("image", "text") if query.get("v") == ["2"] else ("image",)
            if asleep:
                found = outbox.wait_newer(after, seconds, (), todo_after, RINGS, self.hung_up)
            else:
                found = outbox.wait_newer(after, seconds, kinds, todo_after)
            if found:
                number, kind, data = found
                if kind == "todo":
                    return self.reply(200, b"", {"X-Todo": str(number), **self.paused()})
                mime = "image/png" if kind == "image" else "text/plain; charset=utf-8"
                self.reply(200, data, {"Content-Type": mime, "X-Shot-Id": str(number), **self.paused()})
            else:
                self.reply(204, headers=self.paused())
        else:
            self.reply(404)

    def paused(self):
        """Tells the phone, so that it keeps what it has for this laptop instead of being refused again and again."""
        return {"X-Paused": "0" if self.server.app.settings.sharing else "1"}

    def hung_up(self):
        """While an answer is awaited, the phone has nothing to say. So if there is something, it is the goodbye."""
        return bool(select.select([self.connection], [], [], 0)[0])

    def folder(self, what, query):
        """The phone looks into the folders chosen for it, or fetches a file from there."""
        app = self.server.app
        if not app.settings.sharing:
            return self.reply(423)
        at = query.get("at", [""])[0]
        if what == "/get":
            path = app.folders.locate(at)
            log("phone fetches a file")
            return self.send_file(path if path and path.is_file() else None, query.get("stamp", [""])[0])
        found = app.folders.find(query["find"][0]) if "find" in query else \
            app.folders.look(at, query.get("by") == ["time"])
        if found is None:
            return self.reply(410)
        self.reply(200, "\n".join("\t".join(
            [e["kind"], str(e["size"]), str(e["time"]), quote(e["name"]), quote(e["at"]), quote(e["where"])])
            for e in found).encode())

    def send_file(self, path, stamp="", item=None):
        """stamp: size and time the phone knows. If they are different now, the rest wouldn't fit what it has already.
        item: the one on the list for the phone. When it is taken off, sending stops."""
        try:
            f = open(path, "rb") if path else None
        except OSError:
            f = None
        if not f:
            return self.reply(410)
        with f:
            info = os.fstat(f.fileno())
            size = info.st_size
            start = self.headers.get("Range", "bytes=0-").removeprefix("bytes=").removesuffix("-")
            start = int(start) if start.isdigit() and int(start) <= size else 0
            if stamp and stamp != f"{size}-{int(info.st_mtime)}":
                start = 0
            self.send_response(206 if start else 200)
            self.send_header("Content-Length", str(size - start))
            self.send_header("X-Offset", str(start))
            self.end_headers()
            f.seek(start)
            app, left = self.server.app, size - start
            move = Move(app, item["id"], item["name"], size, start, out=True) if item else None
            try:
                while left:
                    data = f.read(min(CHUNK, left))
                    # It got shorter meanwhile, was cancelled, or sharing was paused.
                    if not data or item and not app.todo.find(item["id"]) or not app.settings.sharing:
                        self.close_connection = True
                        return
                    self.wfile.write(data)
                    left -= len(data)
                    if move:
                        move.at(size - left)
            finally:
                if move:
                    move.end()

    def receive_upload(self, url):
        app, item_id, query = self.server.app, unquote(url.path[8:]), parse_qs(url.query)
        try:
            size = int(self.headers["Content-Length"])
            offset, total = int(query["offset"][0]), int(query["total"][0])
            age, kind, name = float(query["age"][0]), query["kind"][0], query["name"][0]
            if min(size, offset, total) < 0 or len(item_id) > 200 or (kind == "shot" and total > MAX_IMAGE):
                raise ValueError
        except (KeyError, TypeError, ValueError):
            return self.reply(400, close=True)
        if not app.settings.sharing:
            return self.reply(423, close=True)
        if app.arrivals.has(item_id):
            return self.reply(200, b"have", close=True)
        move, got = Move(app, item_id, safe_name(name), total, offset, out=False), [offset]

        def read(most):
            if not app.settings.sharing:
                raise ConnectionError("paused")  # the phone goes on from here afterwards
            data = self.rfile.read(most)
            got[0] += len(data)
            move.at(got[0])
            return data
        try:
            part = app.uploads.receive(item_id, offset, total, size, read)
        except Uploads.Conflict as e:
            return self.reply(409, str(e.offset).encode(), close=True)
        except ConnectionError:
            raise
        except OSError as e:
            log("could not store upload:", e)
            return self.reply(507, close=True)
        finally:
            move.end()
        if not part:
            return self.reply(202)
        try:
            copied = app.file(item_id, part, name, kind, age)
        except ValueError:
            part.unlink(missing_ok=True)
            return self.reply(415)
        self.reply(200, b"copied" if copied else b"saved")

    def start_stream(self):
        self.close_connection = True
        self.connection.both_ways()
        self.wfile.write(b"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n")
        self.wfile.flush()

    def hang_up(self):
        """Ends this connection from another thread."""
        try:
            socket.socket.shutdown(self.connection, socket.SHUT_RDWR)  # the encrypted one's own can't be used from here
        except OSError:
            pass

    def watch(self, query):
        """The phone wants to see this laptop's screen."""
        import screen
        try:
            # The size is what the phone can decode. Before 2.2 it asked for less over the internet and Bluetooth, and
            # small text can't be read then. A slow connection gets fewer pictures instead.
            longest = min(2560, max(1920, int(query["size"][0])))
            kbps = min(20000, max(150, int(query["kbps"][0])))
        except (KeyError, ValueError):
            return self.reply(400)
        if not self.server.app.settings.sharing:
            return self.reply(423)
        log("phone watches this screen,", unquote(self.headers.get("X-Route", ""))[:40] or "route unknown")
        try:
            screen.send_laptop(self.rfile.read, self.wfile.write, CONFIG / "screen.token", longest, kbps,
                               self.start_stream, query.get("id", [""])[0][:40], self.hang_up)
        except (PermissionError, GLib.Error) as e:
            log("screen not shared:", e)
            self.reply(403, str(e).encode()[:200], close=True)
        self.close_connection = True

    def do_POST(self):
        url, app = urlparse(self.path), self.server.app
        if url.path.startswith("/upload/"):
            return self.receive_upload(url) if self.allowed() else None
        if url.path.startswith("/done/"):
            if self.allowed():
                app.finished(url.path[6:], url.query != "failed")
                self.reply(200)
            return
        if url.path == "/screen":
            if not self.allowed():
                return
            if not app.settings.sharing:
                return self.reply(423, close=True)
            import screen
            self.start_stream()
            self.connection.settimeout(12)  # the phone says something every 3 seconds, so silence means it's gone
            log("phone shows its screen,", unquote(self.headers.get("X-Route", ""))[:40] or "route unknown")
            screen.show_phone(self.rfile.read, self.wfile.write)
            return
        if url.path == "/phone":
            if self.allowed() and (data := self.body(2000)) is not None:
                try:
                    app.report(data.decode())
                except ValueError:
                    return self.reply(400)
                self.reply(200)
            return
        if self.path == "/pair":
            data = self.body(200)
            if data is None:
                return
            mine = Pairing.check(data.decode("ascii", "replace").strip())
            if not mine:
                return self.reply(403)
            log("phone paired")
            (CONFIG / "paired").touch()
            app.soon()
            lines = ["proof=" + mine, "key=" + device_key(), "addresses=" + ",".join(addresses())]
            return self.reply(200, "\n".join(lines).encode())
        if not self.allowed():
            return
        if self.path not in ("/shot", "/text"):
            return self.reply(404, close=True)
        data = self.body(MAX_IMAGE if self.path == "/shot" else MAX_TEXT * 4)
        if data is None:
            return
        if not app.settings.sharing:
            return self.reply(423)
        try:
            if self.path == "/text":
                text = data.decode().replace("\0", "")
                copied = app.clipboard.copy_text(text)
                app.arrivals.add(secrets.token_hex(8), "text", " ".join(text[:200].split()), text=text)
            else:
                copied = app.shot(secrets.token_hex(8), data)
        except ValueError:
            return self.reply(415)
        self.reply(200, b"copied" if copied else b"saved")


class Connection(ssl.SSLSocket):
    """For screens, one thread reads while another one writes. OpenSSL doesn't allow both at the same moment: now and then
    reading then claimed that the phone had hung up, and the screen stopped. So they take turns, but wait outside of them."""
    turn = None

    def both_ways(self):
        self.patience = self.gettimeout()
        super().settimeout(0)
        self.turn = threading.Lock()

    def settimeout(self, seconds):
        if self.turn:
            self.patience = seconds
        else:
            super().settimeout(seconds)

    def in_turn(self, act, *args):
        while True:
            with self.turn:
                try:
                    return act(*args)
                except ssl.SSLWantReadError:
                    event = select.POLLIN
                except ssl.SSLWantWriteError:
                    event = select.POLLOUT
            ready = select.poll()
            ready.register(self.fileno(), event)
            if not ready.poll(None if self.patience is None else self.patience * 1000):
                raise TimeoutError("timed out")

    def read(self, *args):
        return self.in_turn(super().read, *args) if self.turn else super().read(*args)

    def send(self, *args):
        return self.in_turn(super().send, *args) if self.turn else super().send(*args)


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 32  # a phone tries several addresses at the same moment

    def __init__(self, app):
        self.app = app
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.sslsocket_class = Connection
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.tls.load_cert_chain(CONFIG / "cert.pem", CONFIG / "key.pem")
        super().__init__(("0.0.0.0", PORT), Handler)

    def finish_request(self, request, client_address):
        # The handshake runs in the connection's own thread, so a stalled client blocks nobody.
        request.settimeout(10)
        with self.tls.wrap_socket(request, server_side=True) as conn:
            conn.settimeout(POLL_SECONDS + 30)
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.RequestHandlerClass(conn, client_address, self)

    def handle_error(self, request, client_address):
        error = sys.exc_info()[1]
        if not isinstance(error, (OSError, ssl.SSLError)):
            log("request failed:", repr(error))


def answer_discovery():
    """Lets the phone find this laptop on whatever network they share."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("0.0.0.0", PORT))
    answer = ("CLIPSHOT1 " + fingerprint()).encode()
    while True:
        try:
            data, sender = sock.recvfrom(64)
            if data == b"CLIPSHOT1?":
                sock.sendto(answer, sender)
        except OSError:
            time.sleep(0.5)


class Doorbell:
    """Tells the phone that this laptop can be reached again: after it was asleep, in another network or switched off.
    Without that, a phone in a pocket would have to look for it all the time, or find out an hour later.
    A single packet, signed with the phone's key. The app listens since 3.0; for older ones it is just noise."""
    TIMES = 5  # one every 3 seconds: the network may need a moment, or the phone

    def __init__(self, app):
        self.app, self.file = app, CONFIG / "phone.addresses"
        self.phones = [a for a in read_json(self.file, []) if isinstance(a, str)][:3]
        self.here, self.slept, self.asked = addresses(), self.sleep(), 0
        self.call()  # this laptop may just have been switched on
        self.network = Gio.NetworkMonitor.get_default()
        self.network.connect("network-changed", lambda *_: self.network_changed())
        self.checking = False

    @staticmethod
    def sleep():
        """How long this laptop has been asleep since it was switched on."""
        return time.clock_gettime(time.CLOCK_BOOTTIME) - time.clock_gettime(time.CLOCK_MONOTONIC)

    def seen(self, address):
        """Where the phone was. Not through the relay or over Bluetooth: those come from this laptop itself."""
        if address.startswith("127.") or self.phones[:1] == [address]:
            return
        self.phones = [address] + [a for a in self.phones if a != address][:2]
        write_private(self.file, json.dumps(self.phones).encode())

    def forget(self):
        self.phones = []
        self.file.unlink(missing_ok=True)

    def network_changed(self):
        # The signal also comes when nothing has changed that matters here, and several times in a row.
        def check():
            self.checking = False
            before, self.here = self.here, addresses()
            if self.here and self.here != before:
                self.back()
            return False
        if not self.checking:
            self.checking = True
            GLib.timeout_add(500, check)

    def back(self):
        """What the phone asked before may never be answered. So that request ends, and a phone that is there asks again."""
        self.call()
        self.app.outbox.ask_again()

    def call(self):
        """Knocks from the next look on, until the phone asks for something."""
        self.left, self.since = self.TIMES, time.time()

    def look(self):
        """Comes at least every 3 seconds."""
        slept = self.sleep()
        if slept > self.slept + 5:
            self.back()
        self.slept = slept
        box = self.app.outbox
        if box.last_asked > self.since or not (CONFIG / "paired").exists():
            self.left = 0
        # Someone looking for the phone goes on longer than that.
        if not self.left and (self.app.ring.state != Ring.ASKED or box.phone_connected()):
            return
        if time.monotonic() - self.asked > 2.5:
            self.left, self.asked = max(0, self.left - 1), time.monotonic()
            threading.Thread(target=self.knock, daemon=True).start()

    @staticmethod
    def packet(now=None):
        when = str(int((now or time.time()) * 1000))
        proof = hmac.new(device_key().encode(), ("knock:" + when).encode(), hashlib.sha256).hexdigest()
        return f"CLIPSHOT1! {when} {proof}".encode()

    def knock(self):
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            packet = self.packet()
            for address in [*self.phones, "255.255.255.255"]:  # it may have another address by now
                try:
                    sock.sendto(packet, (address, KNOCK_PORT))
                except OSError:
                    pass  # not in that network at the moment


# ---------------------------------------------------------------- commands

def serve():
    ensure_identity()
    settings = Settings()
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    app = App(bus, settings)
    server = Server(app)
    keep = ScreenshotWatcher(app.outbox), Control(bus, app.outbox, settings, app)  # noqa: F841 - must stay referenced
    threading.Thread(target=server.serve_forever, daemon=True).start()
    threading.Thread(target=answer_discovery, daemon=True).start()
    log(f"clipshot listening on port {PORT}")
    GLib.MainLoop().run()


def pair():
    ensure_identity()
    code = Pairing.start()
    print("\nType this code in the ClipShot app on your phone (valid for 10 minutes):\n")
    print("    " + "-".join(code[i:i + 4] for i in (0, 4, 8)) + "\n")
    print("If the phone can't find this laptop, also enter one of these addresses:")
    print("    " + "  ".join(addresses()) + "\n")
    try:
        while Pairing.state() == "open":
            time.sleep(0.5)
    except KeyboardInterrupt:
        Pairing.cancel()
    print({"used": "Phone paired.", "guessed": "Too many wrong codes. Run 'clipshot pair' again for a new one.",
           "old": "The code has expired. Run 'clipshot pair' again for a new one."}.get(Pairing.state(), "Cancelled."))


def service(method, args=None):
    """Asks the running service. None: it isn't running."""
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    try:
        return bus.call_sync(SERVICE_NAME, SERVICE_PATH, SERVICE_NAME, method, args, None,
                             Gio.DBusCallFlags.NO_AUTO_START, 5000, None).unpack()
    except GLib.Error as e:
        if Gio.DBusError.get_remote_error(e) == SERVICE_NAME + ".Error":
            sys.exit(plain(e))
        return None


def request(method, args=None):
    if service(method, args) is None:
        sys.exit("ClipShot's background service is not running. Start it: systemctl --user start clipshot")


def status():
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    extension = bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                              "NameHasOwner", GLib.Variant("(s)", (BUS_NAME,)), None, 0, 3000, None).unpack()[0]
    answer = service("Status")
    print("Background service: ", "running" if answer else "NOT running")
    print("Clipboard extension:", "running" if extension else "NOT running (log out and back in)")
    if not answer:
        return
    now = json.loads(answer[0])
    print("Sharing:            ", "PAUSED" if not now["sharing"] else "on" if now["text"] else "on, but not copied text")
    route = f" ({now['route']})" if now["route"] else ""
    print("Phone:              ", "connected" + route + (", screen off" if now["asleep"] else "") if now["phone"]
          else "paused there" if now["paused"] else "not connected (or its screen is off)")
    if now["phone"]:
        print("App on the phone:   ", now["version"] or "older than 2.2")
    if now["about"]:
        when = time.strftime("%H:%M", time.localtime(now["about"]["when"]))
        for name, value in now["about"]["lines"]:
            print(f"{'  ' + name + ':':20}", value + (f" (at {when})" if name == "Battery" else ""))
    print("Bluetooth:          ", {"ready": "ready", "off": "OFF (turn it on to work without Wi-Fi)"}.get(
        now["bluetooth"], "not available"))
    print("Internet relay:     ", now["relay"])
    if now["waiting"]:
        print("Waiting for phone:  ", ", ".join(now["waiting"]))


def inbox():
    subprocess.run([sys.executable, str(Path(__file__).resolve().parent / "inbox.py")], check=False)


def send():
    if not sys.argv[2:]:
        sys.exit("Which files? For example: clipshot send photo.jpg")
    request("Send", GLib.Variant("(as)", ([os.path.abspath(p) for p in sys.argv[2:]],)))


def shots():
    days = sys.argv[2] if sys.argv[2:] else "1"
    if not days.isdigit() or not int(days):
        sys.exit("How many days? For example: clipshot shots 7")
    request("Ask", GLib.Variant("(su)", ("shots", int(days))))
    print("The phone sends them as soon as it is connected.")


def phone_screen():
    request("Ask", GLib.Variant("(su)", ("cast", 0)))
    print("Tap the ClipShot notification on your phone.")


def laptop_screen():
    request("Ask", GLib.Variant("(su)", ("watch", 0)))
    print("Tap the ClipShot notification on your phone.")


def ring():
    stop = sys.argv[2:] == ["stop"]
    request("Ask", GLib.Variant("(su)", ("hush" if stop else "ring", 0)))
    print("Stopping it." if stop else "Ringing your phone. To stop it: clipshot ring stop")


def relay():
    url = (sys.argv[2:] or [""])[0]
    if url == "off":
        (CONFIG / "relay.json").unlink(missing_ok=True)
        print("Relay turned off.")
        return
    local = urlparse(url).hostname in ("127.0.0.1", "localhost")
    if not url.startswith("wss://") and not (local and url.startswith("ws://")):
        sys.exit("Give the relay's address, for example: clipshot relay wss://clipshot-relay.example.workers.dev")
    ensure_identity()
    Relay.save(CONFIG, url)
    for _ in range(12):
        time.sleep(1)
        answer = service("Status")
        state = json.loads(answer[0])["relay"] if answer else "saved; the background service is not running"
        if state not in ("off", "connecting"):
            break
    print("Relay:", state)
    print("Your phone learns this address the next time both are on the same network.")


def reset_pairing():
    for name in ("device.key", "pair.json", "paired"):
        (CONFIG / name).unlink(missing_ok=True)
    ensure_identity()


def reset():
    if service("Forget") is None:
        reset_pairing()
    print("Paired phones forgotten. Run 'clipshot pair' to pair again.")


if __name__ == "__main__":
    command = {"serve": serve, "pair": pair, "status": status, "reset": reset, "inbox": inbox, "send": send,
               "shots": shots, "phone-screen": phone_screen, "laptop-screen": laptop_screen, "ring": ring,
               "relay": relay}.get((sys.argv + ["inbox"])[1])
    if not command:
        sys.exit(__doc__)
    try:
        command()
    except KeyboardInterrupt:
        pass
