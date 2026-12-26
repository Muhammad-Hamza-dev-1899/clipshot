"""Other ways for the phone to reach this laptop when the two don't share a network.

Both only carry bytes to the normal service on 127.0.0.1. Encryption and identity stay end to end between
phone and laptop, so neither the relay server nor anything on the Bluetooth side can read or change them.
"""
import hashlib
import queue
import secrets
import socket
import struct
import threading
import time
from urllib.parse import urlsplit, urlunsplit

from gi.repository import Gio, GLib

from share import read_json, write_json

BT_UUID = "7c1b5d1e-5a0c-4c55-9b7a-c11b5407c0de"
WINDOW = 1024 * 1024  # bytes on their way through the relay before we wait for the other side
CHUNK = 64 * 1024
MUX_WINDOW = 64 * 1024
# How much to take before confirming it. Well below the other side's window (48 KiB in version 2.0), or it would
# wait for confirmations that never come.
MUX_CONFIRM = 12 * 1024


def log(*args):
    print(*args, flush=True)


def local(port):
    sock = socket.create_connection(("127.0.0.1", port), 5)
    sock.settimeout(None)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    return sock


def shut(sock):
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass


# ---------------------------------------------------------------- Bluetooth

class Bluetooth:
    """Offers a serial-port style service to phones that are paired with this laptop in Bluetooth settings."""
    XML = """<node><interface name="org.bluez.Profile1">
      <method name="Release"/>
      <method name="NewConnection"><arg type="o" direction="in"/><arg type="h" direction="in"/>
        <arg type="a{sv}" direction="in"/></method>
      <method name="RequestDisconnection"><arg type="o" direction="in"/></method>
    </interface></node>"""
    PATH = "/org/clipshot/Bluetooth"
    known = None  # the adapter's properties, asked for again when something has changed
    watching = False

    def __init__(self, port):
        self.port = port
        self.bus = None
        self.running = False  # the system's Bluetooth service
        self.registered = False
        self.problem = None
        try:
            self.bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
        except GLib.Error as e:
            log("bluetooth unavailable:", e.message)
            return
        info = Gio.DBusNodeInfo.new_for_xml(self.XML).interfaces[0]
        self.bus.register_object(self.PATH, info, self.call, None, None)
        for interface, signal in (("org.freedesktop.DBus.Properties", "PropertiesChanged"),
                                  ("org.freedesktop.DBus.ObjectManager", "InterfacesAdded"),
                                  ("org.freedesktop.DBus.ObjectManager", "InterfacesRemoved")):
            self.bus.signal_subscribe("org.bluez", interface, signal, None, None, Gio.DBusSignalFlags.NONE, self.changed)
        self.watching = True
        # Registers now, and again whenever the Bluetooth service restarts.
        Gio.bus_watch_name_on_connection(self.bus, "org.bluez", Gio.BusNameWatcherFlags.NONE,
                                         lambda *_: self.found(), lambda *_: self.lost())

    def changed(self, _bus, _sender, _path, _interface, signal, args):
        if signal != "PropertiesChanged" or args.unpack()[0] == "org.bluez.Adapter1":
            self.known = None

    def found(self):
        self.running, self.known = True, None
        self.register()

    def lost(self):
        self.running = self.registered = False
        self.known = None

    # Channel 0 = any free one. Without it BlueZ announces the service but never opens a socket for it, so the
    # phone finds ClipShot and then can't connect.
    OPTIONS = {"Name": GLib.Variant("s", "ClipShot"), "Role": GLib.Variant("s", "server"),
               "Channel": GLib.Variant("q", 0),
               "RequireAuthentication": GLib.Variant("b", True),
               "RequireAuthorization": GLib.Variant("b", False)}

    def register(self):
        self.bus.call("org.bluez", "/org/bluez", "org.bluez.ProfileManager1", "RegisterProfile",
                      GLib.Variant("(osa{sv})", (self.PATH, BT_UUID, self.OPTIONS)), None,
                      Gio.DBusCallFlags.NONE, 10000, None, self.answered)
        return False

    def answered(self, bus, result):
        try:
            bus.call_finish(result)
            self.registered, self.problem = True, None
            log("bluetooth ready")
        except GLib.Error as e:
            if e.message != self.problem:  # said once, not every 30 seconds
                self.problem = e.message
                log("bluetooth unavailable:", e.message)
            GLib.timeout_add_seconds(30, self.again)

    def again(self):
        if self.running and not self.registered:
            # An attempt that got no answer in time may still have worked, and would be in the way of this one.
            self.bus.call("org.bluez", "/org/bluez", "org.bluez.ProfileManager1", "UnregisterProfile",
                          GLib.Variant("(o)", (self.PATH,)), None, Gio.DBusCallFlags.NONE, 10000, None, None)
            self.register()
        return False

    def adapter(self):
        """The Bluetooth adapter's properties; a switched-on one if there are several, {} if there is none."""
        if not self.bus:
            return {}
        if self.known is not None:
            return self.known
        try:
            objects = self.bus.call_sync("org.bluez", "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects",
                                         None, None, Gio.DBusCallFlags.NO_AUTO_START, 2000, None).unpack()[0]
        except GLib.Error:
            return {}
        found = [o["org.bluez.Adapter1"] for o in objects.values() if "org.bluez.Adapter1" in o]
        best = max(found, key=lambda a: bool(a.get("Powered")), default={})
        if self.watching:
            self.known = best
        return best

    def state(self):
        """"ready", "off" (switched off by the user) or "none"."""
        adapter = self.adapter()
        if not adapter:
            return "none"
        return "off" if not adapter.get("Powered") else "ready" if self.registered else "none"

    def call(self, _bus, _sender, _path, _iface, method, args, invocation):
        if method == "NewConnection":
            fds = invocation.get_message().get_unix_fd_list()
            fd = fds.get(args.get_child_value(1).get_handle())
            threading.Thread(target=self.serve, args=(fd,), daemon=True).start()
        invocation.return_value(None)

    def serve(self, fd):
        phone = socket.socket(fileno=fd)
        phone.setblocking(True)
        log("phone connected over bluetooth")
        Mux(phone, self.port).run()


class Mux:
    """Several connections over one, because Bluetooth allows only a single serial link between two devices.

    Message: connection (2 bytes), type (1 byte), length (2 bytes), data. The data of TAKEN is the number of bytes
    taken (4 bytes); at most MUX_WINDOW bytes per connection are under way, so a big file can't hold up the rest.
    """
    OPEN, DATA, TAKEN, CLOSE = 1, 2, 3, 4
    HEAD = struct.Struct(">HBH")

    def __init__(self, link, port):
        self.link, self.port = link, port
        # Only one thread writes. If the reading thread had to wait for the link to take its confirmations,
        # and the phone's did too, both would wait forever.
        self.outgoing = queue.SimpleQueue()
        self.cond = threading.Condition()
        self.streams = {}  # number -> [local socket, bytes under way, bytes not yet confirmed]

    def send(self, number, kind, data=b""):
        self.outgoing.put(self.HEAD.pack(number, kind, len(data)) + data)

    def write(self):
        try:
            while message := self.outgoing.get():
                self.link.sendall(message)
        except OSError:
            shut(self.link)

    def exact(self, size):
        data = b""
        while len(data) < size:
            more = self.link.recv(size - len(data))
            if not more:
                raise ConnectionError("link closed")
            data += more
        return data

    def run(self):
        threading.Thread(target=self.write, daemon=True).start()
        try:
            while True:
                number, kind, size = self.HEAD.unpack(self.exact(self.HEAD.size))
                data = self.exact(size) if size else b""
                stream = self.streams.get(number)
                if kind == self.OPEN and not stream:
                    try:
                        if len(self.streams) >= 24:
                            raise OSError("too many connections")
                        stream = [local(self.port), 0, 0]
                    except OSError:
                        self.send(number, self.CLOSE)
                        continue
                    with self.cond:
                        self.streams[number] = stream
                    threading.Thread(target=self.outward, args=(number, stream), daemon=True).start()
                elif not stream:
                    continue  # late data for a connection that has just been closed here
                elif kind == self.DATA:
                    try:
                        stream[0].sendall(data)
                    except OSError:
                        continue
                    # Not for every message: each answer takes time away from the data itself.
                    stream[2] += len(data)
                    if stream[2] >= MUX_CONFIRM:
                        self.send(number, self.TAKEN, stream[2].to_bytes(4, "big"))
                        stream[2] = 0
                elif kind == self.TAKEN:
                    with self.cond:
                        stream[1] -= int.from_bytes(data, "big")
                        self.cond.notify_all()
                elif kind == self.CLOSE:
                    self.drop(number)
        except OSError:
            pass
        finally:
            for number in list(self.streams):
                self.drop(number)
            self.outgoing.put(b"")
            shut(self.link)
            self.link.close()

    def drop(self, number):
        with self.cond:
            stream = self.streams.pop(number, None)
            self.cond.notify_all()
        if stream:
            shut(stream[0])

    def outward(self, number, stream):
        sock = stream[0]
        try:
            while data := sock.recv(8192):
                with self.cond:
                    self.cond.wait_for(lambda: self.streams.get(number) is not stream or stream[1] < MUX_WINDOW)
                    if self.streams.get(number) is not stream:
                        break
                    stream[1] += len(data)
                self.send(number, self.DATA, data)
        except OSError:
            pass
        if self.streams.get(number) is stream:
            self.drop(number)
            self.send(number, self.CLOSE)
        sock.close()


# ---------------------------------------------------------------- relay

class Relay(threading.Thread):
    """Keeps one idle connection to a relay server, which says when the phone wants to talk."""

    def __init__(self, folder, port):
        super().__init__(daemon=True)
        self.file, self.port = folder / "relay.json", port
        self.state = "off"

    # The room name is the hash of a secret only this laptop has, so nobody else can take its place.
    @staticmethod
    def save(folder, url):
        old = read_json(folder / "relay.json", {})
        write_json(folder / "relay.json", {"url": url, "token": old.get("token") or secrets.token_hex(32)})

    def config(self):
        c = read_json(self.file, {})
        return c if c.get("url") and c.get("token") else None

    @staticmethod
    def room(config):
        return hashlib.sha256(config["token"].encode()).hexdigest()[:40]

    @staticmethod
    def address(url, path):
        u = urlsplit(url)
        return urlunsplit((u.scheme, u.netloc, u.path.rstrip("/") + path, u.query, ""))

    def connect(self, config, path):
        from websockets.sync.client import connect
        return connect(self.address(config["url"], path), max_size=4 * CHUNK, compression=None, open_timeout=15,
                       additional_headers={"Authorization": "Bearer " + config["token"]},
                       ping_interval=30, ping_timeout=20)

    def run(self):
        wait = 2
        while True:
            config = self.config()
            if not config:
                self.state = "off"
                time.sleep(2)
                continue
            self.state = "connecting"
            try:
                with self.connect(config, "/v1/listen/" + self.room(config)) as ws:
                    self.state, wait = "connected", 2
                    log("relay connected")
                    while self.config() == config:
                        try:
                            message = ws.recv(timeout=3)
                        except TimeoutError:
                            continue
                        if isinstance(message, str) and message.startswith("dial "):
                            threading.Thread(target=self.accept, args=(config, message[5:]), daemon=True).start()
            except ImportError:
                self.state = "needs the python3-websockets package"
                time.sleep(60)
            except Exception as e:  # noqa: BLE001 - whatever went wrong, try again later
                self.state = "not reachable: " + (str(e) or type(e).__name__)[:120]
                time.sleep(wait)
                wait = min(wait * 2, 60)

    def accept(self, config, conn):
        if not conn.isalnum():
            return
        try:
            with self.connect(config, f"/v1/accept/{self.room(config)}/{conn}") as ws:
                tunnel(ws, local(self.port))
        except Exception as e:  # noqa: BLE001
            log("relay connection ended:", type(e).__name__)


def tunnel(ws, sock):
    """Carries a TCP connection over a WebSocket: binary = data, "ack N" = the other side has taken N bytes."""
    cond = threading.Condition()
    flying = 0
    closed = False

    def outward():
        nonlocal flying
        try:
            while data := sock.recv(CHUNK):
                with cond:
                    cond.wait_for(lambda: closed or flying < WINDOW)
                    if closed:
                        return
                    flying += len(data)
                ws.send(data)
        except Exception:  # noqa: BLE001
            pass
        finally:
            try:
                ws.close()
            except Exception:  # noqa: BLE001
                pass

    sender = threading.Thread(target=outward, daemon=True)
    sender.start()
    taken = 0
    try:
        for message in ws:
            if isinstance(message, bytes):
                sock.sendall(message)
                taken += len(message)
                if taken >= WINDOW // 8:
                    ws.send(f"ack {taken}")
                    taken = 0
            elif message.startswith("ack "):
                with cond:
                    flying -= int(message[4:])
                    cond.notify_all()
    finally:
        with cond:
            closed = True
            cond.notify_all()
        shut(sock)
        sender.join(5)
        sock.close()
