"""Screen sharing: H.264 frames over the same encrypted connection as everything else.

Frame, both directions of sharing:   type (1 byte), number (4 bytes), length (4 bytes), data
Answers from whoever is watching:    type (1 byte), number (4 bytes)

The watcher confirms every frame. That tells the sender how far behind the picture is, so it can lower the
quality or skip ahead. Without this a slow connection would show an ever older picture.
"""
import os
import re
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

import gi

gi.require_version("Gst", "1.0")
gi.require_version("GstVideo", "1.0")
from gi.repository import Gio, GLib, Gst, GstVideo  # noqa: E402

ALIVE, DELTA, KEY, SIZE, END = 0, 1, 2, 3, 4  # SIZE: "1280x720", before the first frame and when it changes
ACK, WANT_KEY, STOP = 1, 2, 3
FRAME = struct.Struct(">BII")
ANSWER = struct.Struct(">BI")
MAX_FRAME = 8 * 1024 * 1024


def log(*args):
    print(*args, flush=True)


def read_exact(read, size):
    data = b""
    while len(data) < size:
        more = read(size - len(data))
        if not more:
            raise ConnectionError("stream ended")
        data += more
    return data


def read_frame(read):
    kind, number, size = FRAME.unpack(read_exact(read, FRAME.size))
    if size > MAX_FRAME:
        raise ConnectionError("bad frame")
    return kind, number, read_exact(read, size) if size else b""


# ---------------------------------------------------------------- phone's screen on this laptop

class Viewer:
    """The window with the phone's screen. When the connection drops it stays open for a moment, so that a phone
    that has just changed networks continues in the same window."""
    PATIENCE = 15  # finding another way, for example Bluetooth, takes a phone a few seconds
    lock = threading.Lock()
    current = None

    def __init__(self):
        self.process = subprocess.Popen([sys.executable, str(Path(__file__).resolve()), "view"],
                                        stdin=subprocess.PIPE, bufsize=0)
        self.answer = None  # how to reach the phone that is showing its screen now
        self.interrupted = False
        self.ended = None  # when the window was closed
        threading.Thread(target=self.closed, daemon=True).start()

    @classmethod
    def take(cls, answer):
        """The window for a new connection; None if it was closed while the phone was looking for another way."""
        with cls.lock:
            old = cls.current
            if old and old.process.poll() is not None:
                cls.current = None
                if old.interrupted and time.monotonic() - (old.ended or time.monotonic()) < cls.PATIENCE:
                    return None
            if not cls.current:
                cls.current = cls()
            viewer = cls.current
            viewer.answer = answer  # an earlier phone is told in show_phone
            viewer.interrupted = False
            return viewer

    @staticmethod
    def stop(answer):
        try:
            answer(STOP)
        except (OSError, ValueError):
            pass  # that connection is gone

    def closed(self):
        """The window was closed: tell the phone to stop."""
        self.process.wait()
        self.ended = time.monotonic()
        if self.answer:
            self.stop(self.answer)

    def leave(self, answer, wait):
        """The connection ended. Closes the window unless another connection has taken over by then."""
        with self.lock:
            self.interrupted = wait and self.answer is answer and self.process.poll() is None
        time.sleep(self.PATIENCE if wait else 0)
        with self.lock:
            if self.answer is not answer or self.process.poll() is not None:
                return
            Viewer.current = None
        try:
            self.process.stdin.close()
        except OSError:
            pass
        try:
            self.process.wait(3)
        except subprocess.TimeoutExpired:
            self.process.terminate()


def goodbye(read, answer):
    """Tells the phone to stop and listens until it does. Closing a connection while something is still arriving
    could throw away what was said last, and the phone would come back."""
    Viewer.stop(answer)
    end = time.monotonic() + 5
    try:
        while time.monotonic() < end and read_frame(read)[0] != END:
            pass
    except (OSError, ValueError):
        pass


def show_phone(read, write):
    """Passes the phone's frames to the window. Returns when either side stops."""
    lock = threading.Lock()

    def answer(kind, number=0):
        with lock:
            write(ANSWER.pack(kind, number))

    viewer = Viewer.take(answer)
    if not viewer:
        return goodbye(read, answer)
    finished, kind, count, total, largest = False, None, 0, 0, 0
    try:
        while viewer.answer is answer:
            kind, number, data = read_frame(read)
            if kind == END:
                finished = True
                break
            if kind == ALIVE:
                continue
            try:
                viewer.process.stdin.write(FRAME.pack(kind, number, len(data)) + data)
            except (OSError, ValueError):  # the window was closed
                finished = True
                break
            answer(ACK, number)
            count, total, largest = count + 1, total + len(data), max(largest, len(data))
        if kind != END:  # that, or another phone has taken over
            goodbye(read, answer)
    except (OSError, ValueError) as e:
        log("phone screen interrupted:", repr(e))
    log(f"phone's screen: {count} pictures, {total // 1000} kB, the largest {largest // 1000} kB")
    viewer.leave(answer, wait=not finished)


# ---------------------------------------------------------------- this laptop's screen on the phone

class Portal:
    """Asks through the desktop's own "share your screen" dialog, which works on GNOME, KDE and others."""
    NAME, PATH = "org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop"
    CAST = "org.freedesktop.portal.ScreenCast"

    def __init__(self, token_file, stopped=lambda: None):
        """stopped() is called when someone ends the sharing on the desktop itself."""
        self.token_file = token_file
        self.stopped, self.watch = stopped, None
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.session = None
        self.count = 0

    def ask(self, method, signature, *args, options=None, timeout=90):
        self.count += 1
        token = f"clipshot{os.getpid()}_{id(self)}_{self.count}"
        sender = self.bus.get_unique_name()[1:].replace(".", "_")
        path = f"/org/freedesktop/portal/desktop/request/{sender}/{token}"
        answered, answer = threading.Event(), []

        def response(*signal):
            answer.append(signal[5].unpack())
            answered.set()

        watch = self.bus.signal_subscribe(self.NAME, "org.freedesktop.portal.Request", "Response", path, None,
                                          Gio.DBusSignalFlags.NONE, response)
        try:
            options = dict(options or {}, handle_token=GLib.Variant("s", token))
            self.bus.call_sync(self.NAME, self.PATH, self.CAST, method,
                               GLib.Variant(signature, (*args, options)), None, 0, 15000, None)
            if not answered.wait(timeout):
                raise PermissionError("nobody answered on the laptop")
        finally:
            self.bus.signal_unsubscribe(watch)
        code, results = answer[0]
        if code:
            raise PermissionError("declined on the laptop")
        return results

    def start(self):
        """Returns (file descriptor, PipeWire node)."""
        made = self.ask("CreateSession", "(a{sv})",
                        options={"session_handle_token": GLib.Variant("s", f"clipshot{os.getpid()}_{id(self)}")})
        self.session = made["session_handle"]
        self.watch = self.bus.signal_subscribe(self.NAME, "org.freedesktop.portal.Session", "Closed", self.session, None,
                                               Gio.DBusSignalFlags.NONE, lambda *_: self.stopped())
        options = {"types": GLib.Variant("u", 1 | 2), "cursor_mode": GLib.Variant("u", 2),
                   "persist_mode": GLib.Variant("u", 2)}  # the dialog itself offers to remember the choice
        try:
            options["restore_token"] = GLib.Variant("s", self.token_file.read_text().strip())
        except OSError:
            pass
        self.ask("SelectSources", "(oa{sv})", self.session, options=options)
        started = self.ask("Start", "(osa{sv})", self.session, "")
        if started.get("restore_token"):
            self.token_file.write_text(started["restore_token"])
            self.token_file.chmod(0o600)
        else:
            self.token_file.unlink(missing_ok=True)
        node = started["streams"][0][0]
        reply, fds = self.bus.call_with_unix_fd_list_sync(
            self.NAME, self.PATH, self.CAST, "OpenPipeWireRemote",
            GLib.Variant("(oa{sv})", (self.session, {})), None, 0, 15000, None, None)
        return fds.get(reply.unpack()[0]), node

    def close(self):
        if self.watch:
            self.bus.signal_unsubscribe(self.watch)
        if self.session:
            self.bus.call(self.NAME, self.session, "org.freedesktop.portal.Session", "Close", None, None,
                          0, 5000, None, None)


class Encoder:
    """Compresses the newest picture of the screen, one at a time, whenever there is room for it on the connection.
    Pictures are left out before they are compressed, so each one builds on what the watcher already has: a screen that
    stands still is sent again, a little sharper each time, until nothing is left to improve."""
    REPEATS = 3, 60  # at least, because some phones show a picture only when another one follows; at most

    def __init__(self, source, longest, kbps, coarsest, burst, preset="veryfast"):
        """coarsest: how much detail a picture may lose at most (H.264's QP). burst: size of a picture in ms of data."""
        Gst.init(None)
        if Gst.ElementFactory.find("x264enc"):
            name = "x264enc"
            # me, merange: finds text that has only moved, which makes scrolling several times smaller.
            settings = (f"tune=zerolatency speed-preset={preset} me=umh option-string=merange=64 "
                        f"pass=qual quantizer=20 qp-max={coarsest} "
                        f"key-int-max={1 << 30} bitrate={kbps} vbv-buf-capacity={burst}")
        else:
            name = "openh264enc"
            # It doesn't keep to a size for a picture. Over Bluetooth it must not start too fine, or that takes 6 seconds.
            settings = (f"usage-type=screen complexity=low rate-control=bitrate qp-min={40 if coarsest > 40 else 18} "
                        f"qp-max={coarsest} gop-size=100000 bitrate={kbps * 1000}")
        self.in_kilobits = name == "x264enc"
        self.capture = Gst.parse_launch(
            f"{source} ! queue leaky=downstream max-size-buffers=2 ! videoconvert ! "
            "videoscale name=scale method=lanczos ! capsfilter name=size ! "
            "appsink name=pictures sync=false max-buffers=1 drop=true")
        self.pipeline = Gst.parse_launch(
            f"appsrc name=in format=time ! {name} name=enc {settings} ! "
            "video/x-h264,profile=high,stream-format=byte-stream,alignment=au ! appsink name=out sync=false")
        self.longest, self.burst = longest, burst
        self.size = self.capture.get_by_name("size")
        self.capture.get_by_name("scale").get_static_pad("sink").add_probe(
            Gst.PadProbeType.EVENT_DOWNSTREAM, self.shape)
        self.pictures = self.capture.get_by_name("pictures")
        self.into, self.encoder, self.out = map(self.pipeline.get_by_name, ("in", "enc", "out"))
        self.caps, self.data = None, None  # the newest picture
        self.repeats = None  # how often it was sent again; None when that is of no more use
        self.wanted = False  # a complete picture, although the screen may not have changed
        self.began = time.monotonic_ns()
        self.pipeline.set_state(Gst.State.PLAYING)
        self.capture.set_state(Gst.State.PLAYING)

    def shape(self, _pad, info):
        """Sets the size to send as soon as the size of the screen is known, or changes."""
        event = info.get_event()
        if event.type == Gst.EventType.CAPS:
            screen = event.parse_caps().get_structure(0)
            width, height = longest_side(screen.get_value("width"), screen.get_value("height"), self.longest)
            self.size.set_property("caps", Gst.Caps.from_string(
                f"video/x-raw,format=I420,width={width},height={height}"))
        return Gst.PadProbeReturn.OK

    def bitrate(self, kbps):
        self.encoder.set_property("bitrate", int(kbps if self.in_kilobits else kbps * 1000))

    def key(self):
        event = GstVideo.video_event_new_upstream_force_key_unit(Gst.CLOCK_TIME_NONE, True, 0)
        self.out.get_static_pad("sink").push_event(event)
        self.wanted = True

    def news(self, wait):
        """True when there is something to send: a changed screen, or the same one sharper."""
        sample = self.pictures.emit("try-pull-sample", 0 if self.repeats is not None else int(wait * Gst.SECOND))
        if sample:
            buffer = sample.get_buffer()
            data = buffer.extract_dup(0, buffer.get_size())
            if data != self.data:
                # Pictures go out when there is room for one, so each may be as big as "burst" allows. For the encoder
                # that means: as if there was that much time between them.
                caps = re.sub(r", (max-)?framerate=[^,;]+", "", sample.get_caps().to_string())
                self.caps = Gst.Caps.from_string(f"{caps}, framerate=(fraction)1000/{self.burst}")
                self.data, self.repeats = data, 0
                return True
        elif self.capture.get_bus().pop_filtered(Gst.MessageType.ERROR | Gst.MessageType.EOS):
            raise ConnectionError("capture ended")
        if self.wanted and self.data:
            self.wanted, self.repeats = False, 0
        return self.repeats is not None

    def next(self):
        """The newest picture as (is_key, bytes, "WIDTHxHEIGHT")."""
        buffer = Gst.Buffer.new_wrapped(self.data)
        buffer.pts = time.monotonic_ns() - self.began
        self.into.emit("push-sample", Gst.Sample.new(buffer, self.caps, None, None))
        sample = self.out.emit("try-pull-sample", 5 * Gst.SECOND)
        if sample is None:
            raise ConnectionError("the encoder doesn't answer")
        buffer = sample.get_buffer()
        key = not buffer.has_flags(Gst.BufferFlags.DELTA_UNIT)
        shape = sample.get_caps().get_structure(0)
        data = buffer.extract_dup(0, buffer.get_size())
        self.repeats += 1
        least, most = self.REPEATS
        if self.repeats > most or self.repeats > least and len(data) < 1500:
            self.repeats = None  # as sharp as it gets
        return key, data, f"{shape.get_value('width')}x{shape.get_value('height')}"

    def close(self):
        self.capture.set_state(Gst.State.NULL)
        self.pipeline.set_state(Gst.State.NULL)


class Pace:
    """Decides when the next picture may go out, and how much data a second to aim for, from how quickly the watcher
    confirms them. A slow connection gets fewer pictures, each of the screen as it is at that moment."""
    STUCK = 0.9  # seconds without an answer, after which nothing more is sent

    def __init__(self, start, lowest, highest, burst, ahead):
        """burst: seconds of data in a big picture. ahead: seconds of data that may be under way."""
        self.kbps, self.lowest, self.highest, self.burst, self.ahead = start, lowest, highest, burst, ahead
        self.flying = {}  # number -> (time sent, kilobits)
        self.answered = 0.0  # when the last answer came
        self.moved = threading.Condition()

    def sent(self, number, size, now=None):
        with self.moved:
            self.flying[number] = now or time.monotonic(), size * 8 / 1000

    def confirmed(self, number, now=None):
        now = now or time.monotonic()
        with self.moved:
            for n in [n for n in self.flying if n <= number]:
                sent, kilobits = self.flying.pop(n)
                if n == number:
                    self.learn(kilobits, now - max(sent, self.answered))
            self.answered = now
            self.moved.notify_all()

    def learn(self, kilobits, seconds):
        """The connection has just carried this much. That it was little says something only about a big picture."""
        measured = kilobits / max(seconds, 0.001)
        if measured > self.kbps:
            self.kbps = min(self.highest, measured, self.kbps * 1.5)
        elif measured < self.kbps * 0.8 and kilobits > self.kbps * self.burst / 2:
            self.kbps = max(self.lowest, measured, self.kbps * 0.7)

    def free(self, now):
        if not self.flying:
            return True
        oldest = min(sent for sent, _ in self.flying.values())
        return now - oldest < self.STUCK and sum(k for _, k in self.flying.values()) < self.kbps * self.ahead

    def room(self, wait):
        """Waits until there is room for a picture; False if there is still none after that time."""
        with self.moved:
            return self.moved.wait_for(lambda: self.free(time.monotonic()), wait)


def longest_side(width, height, longest):
    scale = min(1, longest / max(width, height))
    return int(width * scale) // 2 * 2, int(height * scale) // 2 * 2


class Watch:
    """One phone that looks at this laptop's screen."""
    def __init__(self, hang_up):
        self.hang_up = hang_up
        self.stopped = threading.Event()  # on this laptop, on purpose


watching = {}  # the phone's name for its viewer -> its Watch
ended = {}  # the names of those that were stopped on this laptop -> when. They must not simply come back
watching_lock = threading.Lock()


def being_watched():
    with watching_lock:
        return bool(watching)


def stop_watching():
    """Someone at this laptop doesn't want its screen to be seen any longer."""
    with watching_lock:
        for watch in watching.values():
            watch.stopped.set()


def showing_phone():
    viewer = Viewer.current
    return bool(viewer and viewer.process.poll() is None)


def stop_showing():
    """The same as closing the window with the phone's screen."""
    viewer = Viewer.current
    if viewer and viewer.process.poll() is None:
        viewer.process.terminate()


def send_laptop(read, write, token_file, longest, kbps, ready, name="", hang_up=lambda: None):
    """Captures this laptop's screen until the phone stops watching. ready() is called once allowed.
    A viewer that connects again, on another route, ends its old connection, which may not have noticed yet. But after
    the sharing was stopped on this laptop it is refused: the desktop remembers the permission and wouldn't ask again."""
    watch = Watch(hang_up)
    key = name or watch  # apps before 2.1 have no name for it
    with watching_lock:
        for old in [n for n, when in ended.items() if time.monotonic() - when > 3600]:
            del ended[old]
        if name in ended:
            raise PermissionError("stopped on the laptop")
        old = watching.get(key)
        watching[key] = watch
    if old:
        old.hang_up()
    try:
        capture_laptop(read, write, token_file, longest, kbps, ready, watch)
    finally:
        with watching_lock:
            if watching.get(key) is watch:
                del watching[key]
            if watch.stopped.is_set() and name:
                ended[name] = time.monotonic()


def capture_laptop(read, write, token_file, longest, kbps, ready, watch):
    test = os.environ.get("CLIPSHOT_TEST_SCREEN")
    slow = kbps < 500  # over Bluetooth
    rate = 10 if slow else 30
    portal = None
    if test:
        source = test
    else:
        portal = Portal(token_file, watch.stopped.set)
        try:
            fd, node = portal.start()
        except Exception:
            portal.close()
            raise
        source = (f"pipewiresrc fd={fd} path={node} do-timestamp=true keepalive-time=500 ! "
                  f"videorate drop-only=true max-rate={rate} skip-to-first=true")
    encoder = listener = None
    try:
        ready()
        burst = 1 if slow else 0.3
        pace = Pace(kbps, 60, 1500, burst, 0.3) if slow else Pace(kbps, 300, 20000, burst, 0.25)
        encoder = Encoder(source, longest, kbps, 45 if slow else 34, int(burst * 1000), "medium" if slow else "veryfast")
        gone = threading.Event()

        def listen():
            try:
                while True:
                    kind, number = ANSWER.unpack(read_exact(read, ANSWER.size))
                    if kind == ACK:
                        pace.confirmed(number)
                    elif kind == WANT_KEY:
                        encoder.key()
                    elif kind == STOP:
                        break
            except (OSError, ValueError) as e:
                log("phone stopped watching:", repr(e))
            gone.set()

        listener = threading.Thread(target=listen, daemon=True)
        listener.start()
        number, told, spoke, began, aim = 0, None, 0.0, 0.0, kbps
        while not gone.is_set():
            if watch.stopped.is_set():
                log("screen sharing stopped on this laptop")
                write(FRAME.pack(END, 0, 0))
                gone.wait(2)  # the phone hangs up; doing it first could throw away what was said last
                break
            if time.monotonic() - spoke > 0.9:  # also while nothing can be sent: silence means the connection is dead
                spoke = time.monotonic()
                write(FRAME.pack(ALIVE, 0, 0))
            if not pace.room(0.3):
                continue
            time.sleep(max(0, began + 1 / rate - time.monotonic()))
            try:
                if not encoder.news(0.3):
                    continue
            except ConnectionError as e:  # the desktop has ended it, for example with the button in its top bar
                log("the desktop stopped sharing:", e)
                watch.stopped.set()
                continue
            began = time.monotonic()
            if pace.kbps != aim:
                aim = pace.kbps
                encoder.bitrate(aim)
            is_key, data, size = encoder.next()
            if size != told:
                told = size
                write(FRAME.pack(SIZE, 0, len(size)) + size.encode())
            number += 1
            pace.sent(number, len(data))
            write(FRAME.pack(KEY if is_key else DELTA, number, len(data)) + data)
            spoke = time.monotonic()
    except (OSError, ValueError) as e:
        log("laptop screen sharing ended:", repr(e))
    finally:
        if encoder:
            encoder.close()
        if listener and listener.is_alive():  # or it could go on reading from the next connection with the same number
            watch.hang_up()
            listener.join(2)
        if portal:
            portal.close()


# ---------------------------------------------------------------- viewer window (its own process)

def view():
    gi.require_version("Gtk", "4.0")
    gi.require_version("Adw", "1")
    from gi.repository import Adw, Gdk, Gtk
    Gst.init(None)
    app = Adw.Application(application_id="org.clipshot.Viewer", flags=Gio.ApplicationFlags.NON_UNIQUE)

    def activate(app):
        # max-threads=1: the decoder would otherwise hold several frames back
        pipeline = Gst.parse_launch(
            "appsrc name=in is-live=true format=time do-timestamp=true "
            "caps=video/x-h264,stream-format=byte-stream,alignment=au ! avdec_h264 max-threads=1 ! "
            "videoconvert ! gtk4paintablesink name=out sync=false")
        source, sink = pipeline.get_by_name("in"), pipeline.get_by_name("out")
        paintable = sink.get_property("paintable")
        picture = Gtk.Picture(paintable=paintable, content_fit=Gtk.ContentFit.CONTAIN, can_shrink=True)
        window = Adw.ApplicationWindow(application=app, title="Phone screen", default_width=420, default_height=860)
        full = Gtk.Button(icon_name="view-fullscreen-symbolic", tooltip_text="Full screen (F11)")
        bar = Adw.HeaderBar()
        bar.pack_end(full)
        page = Adw.ToolbarView(content=picture)
        page.add_top_bar(bar)
        window.set_content(page)
        shape = [None]

        def toggle(*_):
            now = not window.is_fullscreen()
            page.set_reveal_top_bars(not now)
            window.fullscreen() if now else window.unfullscreen()

        def resized(*_):
            """Follows the phone when it is turned."""
            w, h = paintable.get_intrinsic_width(), paintable.get_intrinsic_height()
            if w and h and shape[0] != (w > h):
                shape[0] = w > h
                scale = 820 / h if h >= w else 1100 / w
                if not window.is_fullscreen():
                    window.set_default_size(int(w * scale), int(h * scale) + 47)

        def pressed(_c, key, _code, _mods):
            if key == Gdk.KEY_F11 or (key == Gdk.KEY_Escape and window.is_fullscreen()):
                toggle()
                return True
            return False

        full.connect("clicked", toggle)
        paintable.connect("invalidate-size", resized)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", pressed)
        window.add_controller(keys)
        window.present()
        pipeline.set_state(Gst.State.PLAYING)

        def feed():
            try:
                while True:
                    kind, _number, data = read_frame(sys.stdin.buffer.raw.read)
                    if kind in (DELTA, KEY):
                        source.emit("push-buffer", Gst.Buffer.new_wrapped(data))
            except (OSError, ValueError):
                pass
            GLib.idle_add(app.quit)

        threading.Thread(target=feed, daemon=True).start()
        app.pipeline = pipeline

    app.connect("activate", activate)
    app.run(None)
    # The feeding thread may be stuck reading; nothing is left to save.
    os._exit(0)


if __name__ == "__main__" and sys.argv[1:] == ["view"]:
    view()
