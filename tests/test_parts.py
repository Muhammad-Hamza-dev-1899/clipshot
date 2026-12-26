"""Quick checks of the parts that decide things: names, uploads, the to-do list, the video pace and Bluetooth."""
import io
import json
import os
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import zlib
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "laptop"))
import bridges  # noqa: E402
import clipshot  # noqa: E402
from gi.repository import Gio, GLib  # noqa: E402
import screen  # noqa: E402
from screen import Encoder, Pace, longest_side  # noqa: E402
from share import RINGS, Arrivals, Todo, Uploads, place, plain, safe_name  # noqa: E402


class Parts(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)

    def test_reading_while_writing(self):
        """Without taking turns, reading nearly always claims somewhere in here that the other side has hung up."""
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-days", "2",
                        "-subj", "/CN=test", "-keyout", self.dir / "k.pem", "-out", self.dir / "c.pem"], check=True, capture_output=True)
        here, there = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER), ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        here.load_cert_chain(self.dir / "c.pem", self.dir / "k.pem")
        here.sslsocket_class = clipshot.Connection
        there.check_hostname, there.verify_mode = False, ssl.CERT_NONE
        a, b = socket.socketpair()
        messages, size = 6000, 900
        answers = []

        def phone():
            with there.wrap_socket(b) as conn, conn.makefile("rb") as incoming:
                for _ in range(messages):
                    if len(incoming.read(size)) < size:
                        return
                    conn.sendall(b"12345")

        def listen(read):
            while len(answers) < messages and (data := read(5)):
                answers.append(data)
        watcher = threading.Thread(target=phone, daemon=True)
        watcher.start()
        with here.wrap_socket(a, server_side=True) as conn:
            conn.both_ways()
            conn.settimeout(0.05)
            with self.assertRaises(TimeoutError):
                conn.recv(1)
            conn.settimeout(20)
            listener = threading.Thread(target=listen, args=(conn.makefile("rb").read,), daemon=True)
            listener.start()
            for _ in range(messages):
                conn.sendall(b"x" * size)
            listener.join(20)
            self.assertEqual((len(answers), set(answers)), (messages, {b"12345"}))
        watcher.join(5)

    def test_new_screenshots_without_a_file_watcher(self):
        with tempfile.TemporaryDirectory() as folder, mock.patch.object(clipshot, "LAPTOP_SHOTS", Path(folder)), \
                mock.patch.object(clipshot.GLib, "timeout_add_seconds") as timer, mock.patch("builtins.print"), \
                mock.patch.object(clipshot.Gio.File, "new_for_path") as new, \
                mock.patch.object(clipshot, "to_png", side_effect=lambda data: data):
            new.return_value.monitor_directory.side_effect = GLib.Error("none left")
            box = mock.Mock()
            watcher = clipshot.ScreenshotWatcher(box)
            self.assertEqual(timer.call_args.args, (2, watcher.look))
            (Path(folder) / "old.png").write_bytes(b"old")
            os.utime(Path(folder) / "old.png", (1, 1))
            (Path(folder) / ".hidden.png").write_bytes(b"hidden")
            self.assertTrue(watcher.look())
            box.put_image.assert_not_called()
            (Path(folder) / "new.png").write_bytes(b"new")
            self.assertTrue(watcher.look() and watcher.look())
            box.put_image.assert_called_once_with(b"new")

    def test_names(self):
        for given, wanted in (("../../etc/passwd", "passwd"), ("..\\x\\a.txt", "a.txt"), (".bashrc", "bashrc"),
                              ("", "file"), ("..", "file"), ("a\0b\n.txt", "ab.txt"), ("/", "file")):
            self.assertEqual(safe_name(given), wanted)
        self.assertLess(len(safe_name("ü" * 500 + ".jpeg").encode()), 200)
        self.assertTrue(safe_name("ü" * 500 + ".jpeg").endswith(".jpeg"))

    def test_place_never_overwrites(self):
        paths = []
        for text in "abc":
            source = self.dir / "source"
            source.write_text(text)
            paths.append(place(source, self.dir / "out", "x.txt"))
        self.assertEqual([p.name for p in paths], ["x.txt", "x (2).txt", "x (3).txt"])
        self.assertEqual([p.read_text() for p in paths], list("abc"))

    def test_upload_offsets(self):
        up = Uploads(self.dir / "in")
        self.assertIsNone(up.receive("i", 0, 10, 4, io.BytesIO(b"0123").read))
        with self.assertRaises(Uploads.Conflict) as e:
            up.receive("i", 0, 10, 10, io.BytesIO(b"x" * 10).read)
        self.assertEqual(e.exception.offset, 4)
        self.assertEqual(up.receive("i", 4, 10, 6, io.BytesIO(b"456789").read).read_bytes(), b"0123456789")

    def test_fetching_again(self):
        a = Arrivals(self.dir, lambda _item: None)
        path = self.dir / "a.png"
        path.write_bytes(b"1")
        a.add("s1", "shot", "a.png", path)
        self.assertTrue(a.has("s1"))
        a.hide({"s1"})
        self.assertEqual(a.recent(), [])
        self.assertTrue(a.has("s1"))  # still there, so it only comes back into the list
        self.assertEqual(len(a.recent()), 1)
        path.unlink()
        self.assertFalse(a.has("s1"))  # deleted, so it may be sent again
        path.write_bytes(b"1")
        a.add("s1", "shot", "a.png", path)
        self.assertEqual(len(a.recent()), 1)

    def test_error_text(self):
        class Error:
            message = "GDBus.Error:org.clipshot.Service.Error: no such file: /a.Error: b"
        self.assertEqual(plain(Error), "no such file: /a.Error: b")
        Error.message = "Timeout was reached"
        self.assertEqual(plain(Error), "Timeout was reached")

    def test_arrivals(self):
        seen = []
        a = Arrivals(self.dir, seen.append)
        f = self.dir / "f"
        f.write_text("x")
        a.add("1", "file", "f", f)
        a.add("2", "text", "secret", text="secret")
        self.assertNotIn("secret", (self.dir / "arrivals.json").read_text())
        self.assertEqual(len(a.recent()), 2)
        again = Arrivals(self.dir, seen.append)
        self.assertTrue(again.has("1"))
        again.hide({"1"})
        self.assertEqual(again.recent(), [])
        self.assertTrue(again.has("1"))

    def test_taking_things_off_the_list(self):
        a = Arrivals(self.dir, lambda _item: None)
        paths = {}
        for name in "ab":
            paths[name] = self.dir / name
            paths[name].write_text(name)
            a.add(name, "file", name, paths[name])
        a.add("t", "text", "hello", text="hello")
        a.hide({"a", "t"})
        self.assertEqual([i["id"] for i in a.recent()], ["b"])
        a.hide({"a", "t"}, False)  # undone
        self.assertEqual(len(a.recent()), 3)
        a.hide({"a", "t"})
        self.assertEqual(a.drop({"a", "b", "t"}), [str(paths["a"])])  # b isn't hidden: never touched
        self.assertIsNone(a.find("t"))
        self.assertEqual([i["id"] for i in a.recent()], ["b"])
        self.assertEqual([i["id"] for i in Arrivals(self.dir, lambda _item: None).recent()], ["b"])
        self.assertTrue(paths["a"].exists())  # whether the file goes too is decided elsewhere

    def test_nothing_copied_is_kept_for_long(self):
        box = clipshot.Outbox(mock.Mock(sharing=True, text=True))
        with mock.patch("builtins.print"):
            box.put_text("secret")
        box.expire()
        self.assertIn("text", box.items)
        with mock.patch.object(clipshot.time, "time", return_value=time.time() + clipshot.FRESH_SECONDS + 1):
            box.expire()
        self.assertEqual(box.items, {})

    def test_forgetting_a_phone_ends_its_requests(self):
        box = clipshot.Outbox(mock.Mock(sharing=True, text=True))
        got = []
        waiting = threading.Thread(target=lambda: got.append(box.wait_newer(0, 30, ("text",))), daemon=True)
        waiting.start()
        while not box.polls:
            time.sleep(0.01)
        box.forget_phone()
        waiting.join(2)
        self.assertEqual(got, [None])

    def test_a_pause_holds_things_back(self):
        settings = mock.Mock(sharing=False, text=True)
        box = clipshot.Outbox(settings)
        box.todo = todo = Todo(self.dir, box.cond)
        file = todo.add("file", path="/x", name="x", size=1)
        self.assertIsNone(box.wait_newer(0, 0.05, ("text",), 0))  # no news as long as it is paused
        self.assertEqual(todo.hand_out(RINGS), [])
        ring = todo.add("ring", days=0)
        self.assertEqual(box.wait_newer(0, 0.05, (), 0)[1], "todo")  # but the phone can always be found
        self.assertEqual(todo.hand_out(RINGS), [ring])
        todo.done(ring["id"])
        got = []
        waiting = threading.Thread(target=lambda: got.append(box.wait_newer(0, 30, (), 0)), daemon=True)
        waiting.start()
        while not box.polls:
            time.sleep(0.01)
        settings.sharing = True
        box.ask_again()
        waiting.join(2)
        self.assertEqual(got, [None])  # that answer says that it is over
        self.assertEqual(box.wait_newer(0, 1, (), 0)[1], "todo")
        self.assertEqual(todo.hand_out(), [file])

    def test_pictures(self):
        import cairo
        import pictures
        surface = cairo.ImageSurface(cairo.FORMAT_RGB24, 40, 30)
        c = cairo.Context(surface)
        c.set_source_rgb(0.8, 0.2, 0.1)
        c.paint()
        packed = io.BytesIO()
        surface.write_to_png(packed)
        png = packed.getvalue()
        self.assertEqual(pictures.to_png(png), png)
        again = png[:33] + b"\0\0\0\4tEXta\0bc" + struct.pack(">I", zlib.crc32(b"tEXta\0bc")) + png[33:]
        self.assertEqual(pictures.pixels(png), pictures.pixels(again))  # another file, the same picture
        c.rectangle(0, 0, 1, 1)
        c.set_source_rgb(0, 0, 0)
        c.fill()
        other = io.BytesIO()
        surface.write_to_png(other)
        self.assertNotEqual(pictures.pixels(png), pictures.pixels(other.getvalue()))
        for bad in (b"", b"not a picture", png[:60]):
            with self.assertRaises(ValueError):
                pictures.to_png(bad)

    def test_todo_survives_restart(self):
        cond = threading.Condition()
        f = self.dir / "f"
        f.write_text("x")
        todo = Todo(self.dir, cond)
        item = todo.add_file(f)
        todo.add("cast")
        again = Todo(self.dir, cond)
        self.assertEqual([i["kind"] for i in again.pending()], ["file"])  # a screen request is only for now
        again.done(item["id"])
        self.assertEqual(Todo(self.dir, cond).pending(), [])

    def test_todo_knows_what_the_phone_has_seen(self):
        todo = Todo(self.dir, threading.Condition())
        todo.add("ring")
        self.assertFalse(todo.drop("ring"))
        todo.add("ring")
        self.assertEqual([i["kind"] for i in todo.hand_out()], ["ring"])
        self.assertTrue(todo.drop("ring"))
        self.assertFalse(todo.drop("ring"))
        todo.add("hush")
        self.assertEqual([i["kind"] for i in todo.clear()], ["hush"])
        self.assertEqual(todo.pending(), [])

    def test_pace_leaves_room(self):
        p = Pace(1000, 100, 8000, burst=1, ahead=0.3)
        self.assertTrue(p.free(0))
        p.sent(1, 10_000, 1.0)  # 80 of the 300 kilobits that may be under way
        self.assertTrue(p.free(1.1))
        p.sent(2, 50_000, 1.1)
        self.assertFalse(p.free(1.2))  # 480: the next picture waits, and will show the screen as it is then
        p.confirmed(1, 1.2)
        self.assertFalse(p.free(1.3))
        p.confirmed(2, 1.5)
        self.assertTrue(p.free(1.6))
        p.sent(3, 100, 2.0)
        self.assertTrue(p.free(2.5))
        self.assertFalse(p.free(3.0))  # even something tiny gets no answer: the connection hangs
        p.confirmed(3, 3.1)
        self.assertTrue(p.free(3.2))
        p.confirmed(3, 3.3)  # twice, or never sent: nothing happens
        p.confirmed(99, 3.4)

    def test_pace_learns(self):
        p = Pace(1000, 700, 2000, burst=1, ahead=0.3)
        p.sent(1, 1000, 1.0)
        p.confirmed(1, 1.4)
        self.assertEqual(p.kbps, 1000)  # a small picture that took long: that's the way there and back
        p.sent(2, 100_000, 2.0)
        p.confirmed(2, 3.0)
        self.assertEqual(p.kbps, 1000)  # 800 a second: near enough
        p.sent(3, 100_000, 4.0)
        p.confirmed(3, 8.0)
        self.assertEqual(p.kbps, 700)  # 200 a second: less, but step by step
        for n in range(4, 9):
            p.sent(n, 100_000, n * 10)
            p.confirmed(n, n * 10 + 0.1)
        self.assertEqual(p.kbps, 2000)  # fast again
        p = Pace(1000, 100, 8000, burst=1, ahead=2)
        p.sent(1, 100_000, 1.0)
        p.sent(2, 100_000, 1.0)
        p.confirmed(1, 1.8)
        p.confirmed(2, 2.6)  # had to wait for the first, which is not the connection's fault
        self.assertEqual(p.kbps, 1000)

    def encoder(self, source, *settings):
        e = Encoder("videotestsrc is-live=true " + source, *settings)
        self.addCleanup(e.close)
        self.assertTrue(e.news(5))
        return e

    def test_still_screen_gets_sharp_then_rests(self):
        for missing in (), ("x264enc",):  # also with the other encoder
            find = screen.Gst.ElementFactory.find
            with mock.patch.object(screen.Gst.ElementFactory, "find", lambda n: None if n in missing else find(n)):
                e = self.encoder("pattern=checkers-8 ! video/x-raw,width=1920,height=1080,framerate=30/1", 1920, 250, 45, 1000, "medium")
            key, data, size = e.next()
            self.assertTrue(key)
            self.assertEqual(size, "1920x1080")  # over Bluetooth as well
            again = 0
            while e.news(0.2):
                key, data, _ = e.next()
                self.assertFalse(key)
                again += 1
                self.assertLess(again, 61)
            self.assertGreaterEqual(again, 3)
            self.assertLess(len(data), 1500)
            self.assertFalse(e.news(0.2))
            e.key()  # someone needs a complete picture, though nothing has changed
            self.assertTrue(e.news(0))
            self.assertTrue(e.next()[0])

    def test_changed_screen_is_sent(self):
        e = self.encoder("pattern=ball ! video/x-raw,width=800,height=450,framerate=30/1", 1920, 8000, 34, 300)
        changes, end = 0, time.monotonic() + 1
        while time.monotonic() < end:
            if e.news(0.3):
                changes += e.repeats == 0
                e.next()
        self.assertGreater(changes, 15)

    def test_end_of_capture(self):
        e = self.encoder("num-buffers=1 ! video/x-raw,width=320,height=240,framerate=30/1", 1920, 8000, 34, 300)
        with self.assertRaises(ConnectionError):
            for _ in range(200):
                if e.news(0.05):
                    e.next()

    def test_slow_watcher_sees_the_newest(self):
        """One that takes half a second for each picture gets few of them, and nothing piles up."""
        here, there = socket.socketpair()
        self.addCleanup(here.close)
        source = "videotestsrc is-live=true pattern=ball ! video/x-raw,width=1280,height=720,framerate=30/1"
        with mock.patch.dict("os.environ", CLIPSHOT_TEST_SCREEN=source), mock.patch.object(screen, "log"):
            serve = threading.Thread(target=lambda: (screen.send_laptop(
                there.recv, there.sendall, None, 1920, 250, lambda: None), there.close()), daemon=True)
            serve.start()
            pictures, unanswered, most, end = 0, [], 0, time.monotonic() + 4
            here.settimeout(0.1)
            buffer = b""
            while time.monotonic() < end:
                try:
                    buffer += here.recv(1 << 20)
                except TimeoutError:
                    pass
                while len(buffer) >= 9 and len(buffer) >= 9 + screen.FRAME.unpack(buffer[:9])[2]:
                    kind, number, size = screen.FRAME.unpack(buffer[:9])
                    buffer = buffer[9 + size:]
                    if kind in (screen.KEY, screen.DELTA):
                        pictures += 1
                        self.assertEqual(kind == screen.KEY, pictures == 1)  # none is lost, so one complete one is enough
                        unanswered.append((time.monotonic() + 0.5, number))
                        most = max(most, len(unanswered))
                while unanswered and unanswered[0][0] < time.monotonic():
                    here.sendall(screen.ANSWER.pack(screen.ACK, unanswered.pop(0)[1]))
            here.sendall(screen.ANSWER.pack(screen.STOP, 0))
            serve.join(3)
        self.assertFalse(serve.is_alive())
        self.assertGreater(pictures, 5)
        self.assertLess(most, 12)

    def test_stopped_on_the_laptop(self):
        """The phone is told, and the same viewer doesn't get back in by simply trying again. A new one may ask."""
        source = "videotestsrc is-live=true ! video/x-raw,width=320,height=240,framerate=30/1"

        def look(name):
            here, there = socket.socketpair()
            self.addCleanup(here.close)
            here.settimeout(5)
            refused = []

            def run():
                try:
                    screen.send_laptop(there.recv, there.sendall, None, 1920, 2000, lambda: None, name)
                except PermissionError as e:
                    refused.append(e)
                there.close()
            serve = threading.Thread(target=run, daemon=True)
            serve.start()
            return here, serve, refused
        with mock.patch.dict("os.environ", CLIPSHOT_TEST_SCREEN=source), mock.patch.object(screen, "log"), \
                mock.patch.dict(screen.ended, clear=True):
            phone, serve, _ = look("a")
            self.assertEqual(screen.read_frame(phone.recv)[0], screen.ALIVE)
            self.assertTrue(screen.being_watched())
            screen.stop_watching()
            while screen.read_frame(phone.recv)[0] != screen.END:
                pass
            phone.close()
            serve.join(4)
            self.assertFalse(serve.is_alive() or screen.being_watched())
            _, serve, refused = look("a")
            serve.join(4)
            self.assertEqual(len(refused), 1)
            phone, serve, refused = look("b")
            self.assertEqual(screen.read_frame(phone.recv)[0], screen.ALIVE)
            phone.sendall(screen.ANSWER.pack(screen.STOP, 0))
            serve.join(4)
            self.assertEqual((refused, serve.is_alive()), ([], False))
            self.assertEqual(list(screen.ended), ["a"])

    def test_sizes(self):
        self.assertEqual(longest_side(1920, 1080, 1280), (1280, 720))
        self.assertEqual(longest_side(1079, 2401, 4000), (1078, 2400))

    # -------- the window with the phone's screen

    class Window:
        """Stands in for the viewer's process."""
        def __init__(self, *_args, **_kw):
            self.stdin, self.gone = self, threading.Event()
            self.closed = False
            Parts.windows.append(self)

        def write(self, _data):
            if self.gone.is_set():
                raise BrokenPipeError("window closed")

        def close(self):
            self.closed = True
            self.gone.set()

        def poll(self):
            return 0 if self.gone.is_set() else None

        def wait(self, timeout=None):
            if not self.gone.wait(timeout):
                raise screen.subprocess.TimeoutExpired("window", timeout)

        def terminate(self):
            self.gone.set()

    def phone(self):
        """A phone that shows its screen: (its socket, the kinds of answers it got, the thread serving it)."""
        here, there = socket.socketpair()
        self.addCleanup(here.close)
        self.addCleanup(there.close)
        serve = threading.Thread(target=lambda: (screen.show_phone(there.recv, there.sendall), there.close()), daemon=True)
        serve.start()
        here.sendall(screen.FRAME.pack(screen.KEY, 1, 3) + b"abc")
        here.settimeout(2)
        return here, serve

    def answers(self, phone):
        """Goes on sending pictures, as a phone does, until told to stop."""
        got = []
        try:
            while len(data := phone.recv(screen.ANSWER.size)) == screen.ANSWER.size:
                got.append(screen.ANSWER.unpack(data)[0])
                if got[-1] == screen.STOP:
                    phone.sendall(screen.FRAME.pack(screen.END, 0, 0))
                    break
                time.sleep(0.02)
                phone.sendall(screen.FRAME.pack(screen.KEY, 2, 200_000) + bytes(200_000))
        except OSError:
            pass
        return got

    def windows_ready(self, patience):
        Parts.windows, real = [], screen.subprocess.Popen
        old = screen.Viewer.PATIENCE
        screen.subprocess.Popen, screen.Viewer.PATIENCE, screen.Viewer.current = self.Window, patience, None

        def restore():
            screen.subprocess.Popen, screen.Viewer.PATIENCE, screen.Viewer.current = real, old, None
        self.addCleanup(restore)

    def test_phone_changes_networks(self):
        self.windows_ready(0.5)
        phone, _ = self.phone()
        time.sleep(0.1)
        phone.close()
        time.sleep(0.2)
        again, serve = self.phone()  # within the window's patience
        time.sleep(0.6)
        self.assertEqual(len(Parts.windows), 1)
        self.assertIsNone(Parts.windows[0].poll())
        again.close()
        serve.join(5)  # nobody comes back: the window goes, after a while
        self.assertTrue(Parts.windows[0].closed)

    def test_window_closed_while_the_phone_is_away(self):
        self.windows_ready(1)
        phone, _ = self.phone()
        time.sleep(0.1)
        phone.close()
        time.sleep(0.1)
        Parts.windows[0].gone.set()
        time.sleep(0.1)
        self.assertEqual(self.answers(self.phone()[0]), [screen.STOP])
        self.assertEqual(len(Parts.windows), 1)
        self.phone()  # asked for once more, so it's wanted
        time.sleep(0.1)
        self.assertEqual(len(Parts.windows), 2)

    def test_window_closed_then_shared_again(self):
        self.windows_ready(1)
        phone, _ = self.phone()
        time.sleep(0.1)
        Parts.windows[0].gone.set()
        self.assertEqual(self.answers(phone)[-1:], [screen.STOP])
        phone.close()
        time.sleep(0.1)
        self.phone()  # at once, and this isn't mistaken for the one that was closed
        time.sleep(0.1)
        self.assertEqual(len(Parts.windows), 2)

    def test_two_phones_do_not_fight(self):
        self.windows_ready(1)
        first, _ = self.phone()
        time.sleep(0.1)
        self.phone()
        self.assertEqual(self.answers(first)[-1:], [screen.STOP])
        self.assertEqual(len(Parts.windows), 1)

    # -------- pairing codes

    def test_pairing_code(self):
        old = clipshot.CONFIG, clipshot.Pairing.file
        clipshot.CONFIG, clipshot.Pairing.file = self.dir, self.dir / "pair.json"
        self.addCleanup(lambda: (setattr(clipshot, "CONFIG", old[0]), setattr(clipshot.Pairing, "file", old[1])))
        clipshot.ensure_identity()
        p = clipshot.Pairing
        self.assertEqual(p.state(), "")
        code = p.start()
        self.assertEqual(p.state(), "open")
        good = clipshot.proof(clipshot.pair_secret(code, clipshot.fingerprint()), "phone")
        for _ in range(clipshot.PAIR_TRIES - 1):
            self.assertIsNone(p.check("0" * 64))
        self.assertEqual(p.state(), "open")
        self.assertIsNotNone(p.check(good))
        self.assertEqual(p.state(), "used")
        self.assertIsNone(p.check(good))  # works once
        code = p.start()
        for _ in range(clipshot.PAIR_TRIES):
            p.check("0" * 64)
        good = clipshot.proof(clipshot.pair_secret(code, clipshot.fingerprint()), "phone")
        self.assertEqual(p.state(), "guessed")  # not to be mistaken for "used"
        self.assertIsNone(p.check(good))  # guessed at too often
        code = p.start()
        good = clipshot.proof(clipshot.pair_secret(code, clipshot.fingerprint()), "phone")
        p.cancel()
        self.assertEqual(p.state(), "")
        self.assertIsNone(p.check(good))  # the window with the code was closed
        p.start()
        state = json.loads(p.file.read_text())
        p.file.write_text(json.dumps(dict(state, expires=time.time() - 1)))
        self.assertEqual(p.state(), "old")
        self.assertIsNone(p.check(good))

    # -------- Bluetooth

    def test_bluetooth_state(self):
        class Fake(bridges.Bluetooth):
            def __init__(self, adapters, registered=True):
                self.bus, self.registered, self.adapters = self, registered, adapters
            def call_sync(self, *_):
                if self.adapters is None:
                    raise GLib.Error("no bluez")
                return GLib.Variant("(a{oa{sa{sv}}})", ({f"/{n}": {"org.bluez.Adapter1": {
                    "Address": GLib.Variant("s", a), "Powered": GLib.Variant("b", on)}} for n, (a, on) in
                    enumerate(self.adapters)},))
        self.assertEqual(Fake(None).state(), "none")
        self.assertEqual(Fake([]).state(), "none")
        self.assertEqual(Fake([("A", False)]).state(), "off")
        self.assertEqual(Fake([("A", True)]).state(), "ready")
        self.assertEqual(Fake([("A", True)], registered=False).state(), "none")
        self.assertEqual(Fake([("A", False), ("B", True)]).adapter()["Address"], "B")  # the one that is on

    def test_bluetooth_tries_again(self):
        """Whatever the reason was. Otherwise Bluetooth would be dead until the next login."""
        asked, later = [], []

        class Bus:
            problems = ["UUID already registered", "UUID already registered", None]

            def call(self, *args):
                asked.append(args[3])

            def call_finish(self, _result):
                if problem := self.problems.pop(0):
                    raise GLib.Error(problem)

        b = bridges.Bluetooth.__new__(bridges.Bluetooth)
        b.bus, b.running, b.registered, b.problem = Bus(), False, False, None
        with mock.patch.object(bridges.GLib, "timeout_add_seconds", lambda _s, again: later.append(again)), \
                mock.patch.object(bridges, "log") as log:
            b.found()
            b.answered(b.bus, None)
            later.pop()()
            b.answered(b.bus, None)
            self.assertEqual(log.call_count, 1)  # the same problem isn't repeated in the log
            later.pop()()
            b.answered(b.bus, None)
            self.assertTrue(b.registered)
            self.assertEqual(later, [])
            self.assertEqual(asked, ["RegisterProfile"] + ["UnregisterProfile", "RegisterProfile"] * 2)
            b.lost()  # the Bluetooth service is gone: nothing to ask until it is back
            b.again()
            self.assertEqual(len(asked), 5)

    def test_bluetooth_really_listens(self):
        """With this computer's own adapter: registering must open a socket, not only announce the service."""
        try:
            bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
            before = sockets = len(Path("/proc/net/rfcomm").read_text().splitlines())
            manager = ("org.bluez", "/org/bluez", "org.bluez.ProfileManager1")
            bus.call_sync(*manager, "RegisterProfile", GLib.Variant("(osa{sv})", (
                "/org/clipshot/Test", "7c1b5d1e-5a0c-4c55-9b7a-c11b5407ffff", bridges.Bluetooth.OPTIONS)), None, 0, 5000, None)
        except (OSError, GLib.Error):
            self.skipTest("no Bluetooth here")
        try:
            for _ in range(20):
                sockets = len(Path("/proc/net/rfcomm").read_text().splitlines())
                if sockets > before:
                    break
                time.sleep(0.1)
        finally:
            bus.call_sync(*manager, "UnregisterProfile", GLib.Variant("(o)", ("/org/clipshot/Test",)), None, 0, 5000, None)
        self.assertGreater(sockets, before)

    def test_mux_with_an_older_phone(self):
        """Version 2.0 confirms every message and waits after 48 KiB. Nothing may get stuck, in either direction."""
        service = socket.create_server(("127.0.0.1", 0))
        echo = b"x" * 300_000

        def serve():
            conn = service.accept()[0]
            got = b""
            while len(got) < len(echo):
                got += conn.recv(65536)
            conn.sendall(got)
        threading.Thread(target=serve, daemon=True).start()
        phone, laptop = socket.socketpair()
        phone.settimeout(10)
        threading.Thread(target=bridges.Mux(laptop, service.getsockname()[1]).run, daemon=True).start()
        head = struct.Struct(">HBH")

        def read(size):
            data = b""
            while len(data) < size:
                data += phone.recv(size - len(data))
            return data
        phone.sendall(head.pack(7, 1, 0))
        sent, flying, back = 0, 0, 0
        while back < len(echo):
            while sent < len(echo) and flying < 48 * 1024:
                part = echo[sent:sent + 4096]
                phone.sendall(head.pack(7, 2, len(part)) + part)
                sent, flying = sent + len(part), flying + len(part)
            number, kind, size = head.unpack(read(5))
            data = read(size)
            self.assertEqual(number, 7)
            if kind == 3:
                flying -= int.from_bytes(data, "big")
            elif kind == 2:
                back += len(data)
                phone.sendall(head.pack(7, 3, 4) + len(data).to_bytes(4, "big"))
        phone.close()

    def test_mux_without_a_service(self):
        """When the service doesn't answer, the phone is told, and the link stays."""
        free = socket.create_server(("127.0.0.1", 0))
        port = free.getsockname()[1]
        free.close()
        phone, laptop = socket.socketpair()
        phone.settimeout(5)
        threading.Thread(target=bridges.Mux(laptop, port).run, daemon=True).start()
        for number in (1, 2):
            phone.sendall(struct.pack(">HBH", number, 1, 0))
            self.assertEqual(phone.recv(5), struct.pack(">HBH", number, 4, 0))
        phone.close()


unittest.main()
