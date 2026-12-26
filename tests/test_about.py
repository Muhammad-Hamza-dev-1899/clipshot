"""Quick checks of what the laptop knows: about the phone, about its own folders, and what pictures say."""
import os
import shutil
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "laptop"))
import folders  # noqa: E402
import words  # noqa: E402
from folders import Folders  # noqa: E402
from phone import RING_LASTS, RING_SECONDS, Phone, Ring, at_least, duration  # noqa: E402
from words import Words, caption, cornerless, flattened, plain_words, tidy  # noqa: E402


class About(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)

    # -------- the phone

    def told(self, phone, level, **more):
        lines = {"battery": level, "plugged": "", "charging": 0, "full": 0, **more}
        message = phone.update("\n".join(f"{k}={v}" for k, v in lines.items()))
        return message and message[0]

    def test_low_battery_is_said_once(self):
        p = Phone()
        said = [self.told(p, level) for level in (30, 21, 20, 19, 15, 11, 10, 9, 5, 1)]
        self.assertEqual([bool(s) for s in said], [False, False, True, False, False, False, True, False, False, False])
        self.assertIn("20%", said[2])
        self.assertIsNone(self.told(p, 6, plugged="usb", charging=1))
        self.assertIsNone(self.told(p, 5))  # a loose cable must not repeat it every time
        self.assertIsNone(self.told(p, 24, plugged="usb", charging=1))
        self.assertIsNone(self.told(p, 20))  # hardly charged since
        self.assertIsNone(self.told(p, 40, plugged="usb", charging=1))
        self.assertTrue(self.told(p, 20))  # but now it is news again
        self.assertIsNone(self.told(Phone(), 50))
        self.assertTrue(self.told(Phone(), 3))

    def test_a_level_that_swings_does_not_repeat(self):
        p = Phone()
        self.assertEqual([bool(self.told(p, level)) for level in (20, 21, 20, 22, 20)], [True, False, False, False, False])

    def test_full_is_said_once(self):
        p = Phone()
        on = dict(plugged="ac", charging=1)
        self.assertIsNone(self.told(p, 99, **on))
        self.assertIn("fully", self.told(p, 100, **on))
        self.assertIsNone(self.told(p, 100, plugged="ac", full=1))
        self.assertIsNone(self.told(p, 100))
        self.assertIsNone(self.told(p, 100, plugged="ac", full=1))  # unplugged for a moment
        self.assertIsNone(self.told(p, 80))
        self.assertIn("fully", self.told(p, 100, plugged="ac", full=1))

    def test_icons(self):
        p = Phone()
        icons = {}
        for name, level, more in (("used", 57, {}), ("charging", 57, dict(plugged="usb", charging=1)),
                                  ("held", 80, dict(plugged="ac")), ("full", 100, dict(plugged="ac", full=1)),
                                  ("empty", 3, {}), ("top", 100, {})):
            self.told(p, level, **more)
            icons[name] = p.icon()
            self.assertTrue(list(Path("/usr/share/icons/Adwaita").rglob(p.icon() + ".svg")), p.icon())
        self.assertEqual(len(set(icons.values())), 6)
        self.assertIn("charging", icons["charging"])
        self.assertNotIn("charging", icons["used"])

    def test_view(self):
        p = Phone()
        self.assertIsNone(p.view())
        for bad in ("", "battery=", "battery=-5", "battery=x", "battery=\u0665", "plugged=usb"):
            with self.assertRaises(ValueError):
                p.update(bad)
        p.update("battery=250\nplugged=nuclear\nwarm=44\nsaver=1\nfree=1500000000\ntotal=64000000000\nsound=vibrate\nx\nleft=9999999999999999999")
        view = p.view()
        self.assertEqual((view["battery"], view["plugged"]), (100, False))
        lines = dict(view["lines"])
        self.assertEqual(lines["Storage"], "1.5 GB free of 64 GB")
        self.assertEqual((lines["Sound"], lines["Temperature"], lines["Power saving"]), ("Vibrates only", "44 °C, hot", "on"))
        self.told(p, 80, plugged="ac")
        self.assertIn("plugged in, but not charging", dict(p.view()["lines"])["Battery"])

    def test_versions_and_durations(self):
        self.assertTrue(at_least("2.5", "2.5") and at_least("2.10", "2.5") and at_least("3.0", "2.5") and at_least("2.5.1", "2.5"))
        self.assertFalse(at_least("2.4", "2.5") or at_least("", "2.5") or at_least("2.4.9", "2.5"))
        self.assertEqual([duration(m) for m in (5, 60, 125)], ["5 min", "1 h", "2 h 5 min"])

    def test_what_newer_apps_say(self):
        p = Phone()
        self.told(p, 50)
        self.assertEqual((p.view()["model"], p.view()["findable"]), ("", True))
        self.told(p, 50, model="Pixel\t8" + "x" * 99, findable=0)
        self.assertEqual((p.view()["model"], p.view()["findable"]), ("Pixel8" + "x" * 34, False))
        self.assertFalse(p.info["paused"])
        self.told(p, 50, paused=1)
        self.assertTrue(p.info["paused"])

    # -------- ringing

    def ring(self):
        self.now = 0.0
        return Ring(lambda: self.now)

    def test_ringing_can_be_stopped_at_any_moment(self):
        r = self.ring()
        self.assertEqual(r.view(), {})
        r.start()
        self.assertEqual((r.state, r.view()["button"]), ("asked", "Cancel"))
        self.assertFalse(r.stop())  # the phone never got to know: nothing to tell it
        self.assertEqual(r.view(), {})

        r.start()
        r.heard()  # it has the wish, but hasn't answered
        self.assertTrue(r.stop())
        r.answered(True)  # this answer was on its way already
        self.assertEqual(r.state, "stopping")
        r.reported(True)  # and so was this
        self.assertEqual(r.state, "stopping")
        r.quiet()
        self.assertEqual(r.state, "")

        r.start()
        r.heard()
        r.answered(True)
        self.assertEqual((r.state, r.view()["button"]), ("ringing", "Stop ringing"))
        self.assertTrue(r.stop())
        r.start()  # changed their mind before the phone has heard about stopping, and then again
        self.assertTrue(r.stop())
        r.quiet()
        self.assertEqual(r.view(), {})

    def test_ringing_ended_on_the_phone(self):
        r = self.ring()
        r.start()
        r.answered(True)
        r.reported(False)  # found
        self.assertEqual(r.view(), {})
        r.start()
        r.reported(False)  # a report from before it began to ring
        self.assertEqual(r.state, "asked")
        r.answered(False)  # turned off on the phone
        self.assertEqual(r.state, "")
        r.reported(True)  # the laptop's service was restarted while it rings
        self.assertEqual(r.state, "ringing")
        self.assertTrue(self.ring().stop())  # doesn't know anything: the phone is told all the same

    def test_ringing_says_when_the_phone_is_out_of_reach(self):
        r = self.ring()
        r.start()
        self.now = 7
        self.assertIn("Can't reach", r.view()["title"])
        self.assertEqual(r.view()["button"], "Cancel")
        self.now = RING_SECONDS + 1
        self.assertEqual(r.view(), {})
        r.start()
        r.answered(True)
        r.stop()
        self.assertEqual(r.view()["button"], "")
        self.now += 7
        self.assertEqual(r.view()["button"], "Try again")
        self.now += RING_LASTS
        self.assertEqual(r.view(), {})  # it has stopped by itself
        r.start()
        self.assertFalse(r.stop())  # and that is over: a new wish starts afresh

    # -------- folders

    def test_folders(self):
        inside, config = self.dir / "in", self.dir / "config"
        (inside / "a" / ".hidden").mkdir(parents=True)
        config.mkdir()
        for name in ("b.txt", "C.txt", "a/deep.txt", "a/.hidden/x.txt", ".x"):
            (inside / name).write_text(name)
        (self.dir / "outside.txt").write_text("no")
        os.symlink(self.dir / "outside.txt", inside / "out.txt")
        os.symlink(inside / "a" / "deep.txt", inside / "near.txt")
        os.symlink(inside / "a" / ".hidden", inside / "peek")
        os.symlink("loop", inside / "loop")
        os.mkfifo(inside / "pipe")
        os.utime(inside / "b.txt", (1, 1))
        f = Folders(config)
        self.assertEqual(f.look(), [])
        with self.assertRaises(ValueError):
            f.set(str(self.dir / "nothing"), True)
        with self.assertRaises(ValueError):
            f.set(str(inside / "a" / ".hidden"), True)
        f.set(str(inside) + "/", True)
        f = Folders(config)  # after a restart
        (root,) = f.look()
        self.assertEqual([e["name"] for e in f.look(root["at"])], ["a", "b.txt", "C.txt", "near.txt"])
        self.assertEqual(f.look(root["at"], newest=True)[-1]["name"], "b.txt")
        self.assertIsNone(f.look(root["at"] + "/b.txt"))
        self.assertIsNotNone(f.locate(root["at"] + "/a/deep.txt"))
        for bad in ("", "x", "/", root["at"] + "/", root["at"] + "/..", root["at"] + "/a/../../outside.txt", root["at"] + "/out.txt",
                    root["at"] + "/peek/x.txt", root["at"] + "/loop", root["at"] + "/a/.hidden", root["at"] + "/a\0", str(inside)):
            self.assertIsNone(f.locate(bad), bad)
        self.assertEqual([e["name"] for e in f.find("DEEP txt")], ["deep.txt"])
        self.assertEqual({e["name"] for e in f.find("txt")}, {"b.txt", "C.txt", "near.txt", "deep.txt"})
        self.assertEqual(f.find("  "), [])
        shutil.rmtree(inside)
        self.assertEqual((f.look(), f.look(root["at"]), f.find("txt")), ([], None, []))
        f.set(str(inside), False)  # gone, but can still be taken off the list
        self.assertEqual(f.paths, [])

    def test_searching_takes_an_end(self):
        for n in range(30):
            (self.dir / f"d{n}").mkdir()
            (self.dir / f"d{n}" / "f.txt").write_text("")
        f = Folders(self.dir)
        f.set(str(self.dir), True)
        self.assertEqual(len(f.find("f.txt")), 30)
        with mock.patch.object(folders, "FIND_SECONDS", -1):
            self.assertLess(len(f.find("f.txt")), 30)
        with mock.patch.object(folders, "MOST_FOUND", 7), mock.patch.object(folders, "MOST", 9):
            self.assertEqual((len(f.find("f.txt")), len(f.look(f.look()[0]["at"]))), (7, 9))

    # -------- text in pictures

    def picture(self, name, boxes, size=26):
        """A screen of a phone: (background, letters, text) from top to bottom, on dark grey."""
        import cairo
        surface = cairo.ImageSurface(cairo.FORMAT_RGB24, 720, 1200)
        c = cairo.Context(surface)

        def colour(value):
            c.set_source_rgb(*(int(value[i:i + 2], 16) / 255 for i in (1, 3, 5)))
        colour("#171717")
        c.paint()
        c.select_font_face("sans-serif")
        c.set_font_size(size)
        for n, (back, letters, text) in enumerate(boxes):
            colour(back)
            c.rectangle(30, 40 + n * 130, 660, 100)
            c.fill()
            colour(letters)
            c.move_to(56, 100 + n * 130)
            c.show_text(text)
        path = self.dir / name
        surface.write_to_png(str(path))
        return path

    def test_corners_of_boxes(self):
        for read, copied in (("( Password for you )", "Password for you"), ("( Hello", "Hello"), ("Hello )", "Hello"),
                             ("call(a, b)", "call(a, b)"), ("(see page 4)", "(see page 4)"), ("if (x) {", "if (x) {"),
                             ("- first\n* second", "- first\n* second"), ("", "")):
            self.assertEqual(cornerless(read), copied)

    def test_tidy(self):
        for read, shown in (("( Password for the network", "Password for the network"), ("| © Hello there |", "Hello there"),
                            ("(see page 4)", "(see page 4)"), ("$ 45 - 3", "$ 45 - 3"), ("5 % off", "5 % off"), ("|", "|"), ("", "")):
            self.assertEqual(tidy(read), shown)

    def test_captions(self):
        for text, line in (("12:45\n4G 87%\nYour order has been shipped\nTrack it", "Your order has been shipped"),
                           ("", ""), ("|| -- 1\n@ =", "")):
            self.assertEqual(caption(text), line)

    def test_flattened(self):
        data = flattened(self.picture("a.png", [("#bb5500", "#ffffff", "Hello"), ("#2456c7", "#ffffff", "there")]))
        head, size, body = data.split(b"\n", 2)[0], data.split(b" ")[1:3], data.split(b"\n", 1)[1]
        self.assertTrue(head.startswith(b"P5"))
        self.assertEqual(int(size[0]) * int(size[1]), len(body))
        self.assertGreater(sum(b > 200 for b in body[::101]) / len(body[::101]), 0.9)  # nearly all of it is background now

    @unittest.skipUnless(shutil.which("tesseract"), "Tesseract is not installed")
    def test_reads_whatever_the_colours(self):
        path = self.picture("a.png", [
            ("#bb5500", "#ffffff", "Submit the assignment by 5 January"), ("#171717", "#ffffff", "Total amount 4500 rupees"),
            ("#2456c7", "#ffffff", "The library closes at nine"), ("#ffffff", "#777777", "Please bring your card"),
            ("#dcf8c6", "#111111", "Meeting in room twelve")])
        w = Words(self.dir)
        w.start([path])
        end = time.monotonic() + 30
        while w.text(path) is None and time.monotonic() < end:
            time.sleep(0.05)
        text = plain_words(w.text(path))
        for line in ("submit the assignment", "january", "4500 rupees", "library closes", "bring your card", "room twelve"):
            self.assertIn(line, text)
        items = [{"id": "1", "kind": "shot", "name": "x", "path": str(path), "text": None},
                 {"id": "2", "kind": "text", "name": "t", "path": "", "text": "The LIBRARY is open"},
                 {"id": "3", "kind": "file", "name": "library.pdf", "path": "/gone", "text": None}]
        self.assertEqual([i["id"] for i in w.find("library", items)], ["1", "2", "3"])
        self.assertEqual([i["id"] for i in w.find("Library  NINE", items)], ["1"])
        self.assertIn("closes at nine", w.find("nine", items)[0]["line"])
        self.assertEqual(w.find("elephant", items) + w.find("  ", items), [])
        self.assertEqual((self.dir / "texts.db").stat().st_mode & 0o777, 0o600)

    def test_pictures_are_read_once_and_forgotten_when_gone(self):
        calls = []

        def read(path, _langs):
            calls.append(Path(path).name)
            if "bad" in path:
                raise OSError("not a picture")
            return "words", ""

        def settle(w):
            end = time.monotonic() + 5
            while (not w.waiting.empty() or len(calls) < settle.want) and time.monotonic() < end:
                time.sleep(0.02)
            time.sleep(0.1)
        with mock.patch.object(words, "read", read), mock.patch.object(words, "languages", lambda: ["eng"]), \
                mock.patch.object(words.shutil, "which", lambda _n: "/x"), mock.patch("builtins.print"):
            for name in ("a.png", "bad.png", "c.pdf"):
                (self.dir / name).write_text(name)
            paths = [self.dir / n for n in ("a.png", "bad.png", "c.pdf", "gone.png")]
            settle.want = 2
            w = Words(self.dir)
            w.start(paths)
            settle(w)
            self.assertEqual(sorted(calls), ["a.png", "bad.png"])
            self.assertEqual((w.text(paths[0]), w.text(paths[1]), w.text(paths[3])), ("words", "", None))
            again = Words(self.dir)
            again.start(paths)
            settle(again)
            self.assertEqual(len(calls), 2)  # not even the one that failed
            (self.dir / "a.png").write_text("another picture")
            settle.want = 3
            again.add(paths[0])
            settle(again)
            self.assertEqual(len(calls), 3)
            (self.dir / "a.png").unlink()
            last = Words(self.dir)
            last.start()
            self.assertIsNone(last.text(paths[0]))


if __name__ == "__main__":
    unittest.main()
