"""Reads the text in pictures from the phone, so that they can be found by what they say and their text be copied.

Everything happens on this laptop, with Tesseract. Without it (package tesseract-ocr) only this feature is missing.

  words.py PICTURE LANGUAGE...     what the picture says, as JSON; a process of its own, see pictures.py"""
import json
import os
import queue
import re
import shutil
import sqlite3
import subprocess
import sys
import threading

PICTURES = (".png", ".jpg", ".jpeg", ".webp")
LONGEST = 3200  # what a picture is scaled to; Tesseract wants letters to be about 30 pixels high
BLOCK = 16
SECONDS = 90  # for one picture


def plain_words(text):
    return " ".join(text.split()).casefold()


def flattened(path):
    """The picture as a PGM with dark text on white, whatever the colours were.

    Tesseract looks for dark on light or light on dark in the picture as a whole, and so misses white text in a coloured
    box. Here each pixel becomes its difference from the background around it: the median of the blocks nearby."""
    import gi
    gi.require_version("GdkPixbuf", "2.0")
    from gi.repository import GdkPixbuf
    image = GdkPixbuf.Pixbuf.new_from_file(str(path)).apply_embedded_orientation()
    if image.get_has_alpha():
        image = image.composite_color_simple(image.get_width(), image.get_height(), GdkPixbuf.InterpType.NEAREST,
                                             255, 64, 0xFFFFFF, 0xFFFFFF)
    scale = min(2, LONGEST / max(image.get_width(), image.get_height()))
    across, down = (max(1, round(n * scale / BLOCK)) for n in (image.get_width(), image.get_height()))
    width, height = across * BLOCK, down * BLOCK
    grey = image.scale_simple(width, height, GdkPixbuf.InterpType.BILINEAR)
    grey.saturate_and_pixelate(grey, 0, False)
    small = grey.scale_simple(across, down, GdkPixbuf.InterpType.BILINEAR)

    def rows(pixbuf):
        data, stride, step = pixbuf.read_pixel_bytes().get_data(), pixbuf.get_rowstride(), pixbuf.get_n_channels()
        wide = pixbuf.get_width() * step
        return [data[y * stride:y * stride + wide:step] for y in range(pixbuf.get_height())]

    around, blocks = 3, rows(small)
    tables = [bytes(255 - min(255, 3 * abs(value - back)) for value in range(256)) for back in range(256)]
    out, lines = [b"P5 %d %d 255\n" % (width, height)], rows(grey)
    for by in range(down):
        near = blocks[max(0, by - around):by + around + 1]
        use = []
        for bx in range(across):
            values = sorted(b"".join(row[max(0, bx - around):bx + around + 1] for row in near))
            use.append(tables[values[len(values) // 2]])
        for line in lines[by * BLOCK:(by + 1) * BLOCK]:
            out += [line[bx * BLOCK:(bx + 1) * BLOCK].translate(use[bx]) for bx in range(across)]
    return b"".join(out)


def languages():
    """Those installed. More than a few would make it slow."""
    try:
        said = subprocess.run(["tesseract", "--list-langs"], capture_output=True, text=True, timeout=10).stdout
    except (OSError, subprocess.SubprocessError):
        return []
    names = [n for n in said.splitlines()[1:] if n and n not in ("osd", "equ") and "/" not in n]
    return sorted(names, key=lambda n: n != "eng")[:4]


def tesseract(source, data, langs):
    done = subprocess.run(["nice", "-n", "19", "tesseract", source, "stdout", "-l", "+".join(langs)],
                          input=data, capture_output=True, timeout=SECONDS, env=dict(os.environ, OMP_THREAD_LIMIT="1"))
    if done.returncode:
        raise OSError(done.stderr.decode(errors="replace").strip()[:200] or "tesseract failed")
    lines = [" ".join(line.split()) for line in done.stdout.decode(errors="replace").splitlines()]
    # Icons come out as single odd characters. A line needs two letters or digits next to each other.
    return "\n".join(line for line in lines if any(a.isalnum() and b.isalnum() for a, b in zip(line, line[1:])))


def read(path, langs):
    """The text in a picture, line by line, and what else to find it by."""
    done = subprocess.run([sys.executable, __file__, str(path), *langs], capture_output=True, timeout=3 * SECONDS)
    if done.returncode:
        raise OSError(done.stderr.decode(errors="replace").strip()[-200:] or "could not be read")
    return tuple(json.loads(done.stdout))


def read_here(path, langs):
    """The plain picture shows some words better, so both are read."""
    text = cornerless(tesseract("stdin", flattened(path), langs))
    try:
        return text, tesseract(str(path), None, langs)
    except (OSError, subprocess.SubprocessError):
        return text, ""


def cornerless(text):
    """Without the round corners of boxes, which are read as brackets: "( Hello )" is "Hello"."""
    lines = []
    for line in text.splitlines():
        line = re.sub(r"^\(\s+(.*?)\s+\)$", r"\1", line.strip())
        if ")" not in line:
            line = re.sub(r"^\(\s+", "", line)
        if "(" not in line:
            line = re.sub(r"\s+\)$", "", line)
        lines.append(line)
    return "\n".join(lines)


def caption(text):
    """The line that tells best what a screenshot is about: the first one with real words, below the phone's status bar.
    "" when nothing is clear enough, because a misread caption is worse than none."""
    for line in (tidy(line) for line in text.splitlines()[:12]):
        words = [w for w in line.split() if len(w) > 2 and w.strip(",.:;!?()'’").isalpha()]
        plain = sum(c.isalnum() or c in " ,.:;!?'’-" for c in line)
        mostly_words = sum(map(len, words)) > 0.6 * len(line.replace(" ", ""))
        if len(words) > 1 and len(line) < 90 and plain > 0.93 * len(line) and mostly_words:
            return line
    return ""


def tidy(line):
    """Without the lone signs at its ends, which are often the corners of a box: "( Hello |" is "Hello"."""
    signs = r"""[()\[\]{}|\\/'"`~_.,:;=<>«»‘’“”©®*•·—–-]{1,2}"""
    return re.sub(rf"^(?:{signs}\s+)+|(?:\s+{signs})+$", "", line.strip())


class Words:
    """What the pictures say. Kept next to ClipShot's settings, readable only by you, like the pictures' own folder."""

    def __init__(self, folder, changed=lambda: None):
        self.changed = changed
        self.lock = threading.Lock()
        self.waiting = queue.LifoQueue()  # the newest first
        self.langs = []
        self.state = "ready" if shutil.which("tesseract") else "missing"
        file = folder / "texts.db"
        if not file.exists():
            os.close(os.open(file, os.O_CREAT | os.O_WRONLY, 0o600))
        self.db = sqlite3.connect(file, check_same_thread=False)
        self._run("CREATE TABLE IF NOT EXISTS texts (path TEXT PRIMARY KEY, stamp TEXT, text TEXT, more TEXT)")

    def _run(self, order, *values):
        with self.lock, self.db:
            return self.db.execute(order, values).fetchall()

    def start(self, paths=()):
        """Reads what hasn't been read yet, and then whatever is added."""
        for (path,) in self._run("SELECT path FROM texts"):
            if not os.path.exists(path):
                self._run("DELETE FROM texts WHERE path=?", path)
        for path in reversed(list(paths)):
            self.add(path)
        if self.state == "ready":
            threading.Thread(target=self._work, daemon=True).start()

    def add(self, path):
        if str(path).lower().endswith(PICTURES):
            self.waiting.put(str(path))

    @staticmethod
    def stamp(path):
        stat = os.stat(path)
        return f"{stat.st_mtime_ns}:{stat.st_size}"

    def _work(self):
        self.langs = languages()
        while self.langs:
            path = self.waiting.get()
            try:
                stamp = self.stamp(path)
                if self._run("SELECT 1 FROM texts WHERE path=? AND stamp=?", path, stamp):
                    continue
                text, more = read(path, self.langs)
            except (OSError, subprocess.SubprocessError, ValueError) as e:
                print("could not read the text in a picture:", e, flush=True)
                # Not again at every start. A changed picture has another stamp.
                text = more = ""
                try:
                    stamp = self.stamp(path)
                except OSError:
                    continue  # deleted meanwhile
            self._run("INSERT OR REPLACE INTO texts VALUES (?, ?, ?, ?)", path, stamp, text, more)
            self.changed()
        self.state = "missing"  # Tesseract without a single language

    def text(self, path):
        """None: not read yet."""
        found = self._run("SELECT text FROM texts WHERE path=?", str(path))
        return found[0][0] if found else None

    def captions(self):
        """path -> caption, for those that have one."""
        found = {}
        for path, text in self._run("SELECT path, substr(text, 1, 1500) FROM texts"):
            if line := caption(text or ""):
                found[path] = line
        return found

    def find(self, wanted, items):
        """Those of the items whose name or text has all the words, with the line that fits best as "line"."""
        words = plain_words(wanted).split()
        if not words:
            return []
        known = {path: (text, more) for path, text, more in self._run("SELECT path, text, more FROM texts")}
        found = []
        for item in items:
            text, more = (item["text"], "") if item["kind"] == "text" else known.get(item["path"], ("", ""))
            everything = plain_words("\n".join((item["name"], text, more)))
            if all(w in everything for w in words):
                lines = [line for line in (text + "\n" + more).splitlines() if any(w in line.casefold() for w in words)]
                best = max(lines, key=lambda line: sum(w in line.casefold() for w in words), default="")
                found.append(dict(item, line=tidy(best)[:200]))
        return found


if __name__ == "__main__":
    try:
        print(json.dumps(read_here(sys.argv[1], sys.argv[2:])))
    except Exception as e:  # noqa: BLE001 - whatever it was, the service only wants to know in one line
        sys.exit(str(e))
