"""What travels between the devices besides the clipboard: arrivals from the phone, and things queued for it."""
import hashlib
import json
import os
import shutil
import threading
import time
from pathlib import Path

from phone import RING_SECONDS

CHUNK = 256 * 1024
KEEP_ITEMS = 2000
KEEP_TEXTS = 50
ASK_SECONDS = 120  # "show me your screen" makes no sense any more after this
RINGS = ("ring", "hush")
PART_DAYS = 7
KEEP_FREE = 200 * 1024 * 1024


def write_json(path, data):
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(data, f)
    os.replace(tmp, path)


def read_json(path, fallback):
    try:
        data = json.loads(path.read_text())
        return data if isinstance(data, type(fallback)) else fallback
    except (OSError, ValueError):
        return fallback


def safe_name(name):
    """A file name from the phone, made harmless: no folders, no hidden files, no control characters."""
    name = name.replace("\\", "/").rsplit("/", 1)[-1]
    name = "".join(c for c in name if c.isprintable()).strip().lstrip(".")
    stem, dot, ext = name.rpartition(".")
    if not dot or len(ext) > 12:
        stem, ext = name, ""
    while len(stem.encode()) > 180:
        stem = stem[:-1]
    return (stem or "file") + ("." + ext if ext else "")


def plain(error):
    """A D-Bus error's message without the technical part in front."""
    return error.message.split(".Error: ", 1)[-1]


def place(source, folder, name):
    """Moves a finished file into folder without ever overwriting another one."""
    folder.mkdir(parents=True, exist_ok=True)
    stem, suffix = os.path.splitext(name)
    for n in range(1, 10_000):
        path = folder / (name if n == 1 else f"{stem} ({n}){suffix}")
        try:
            os.close(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o644))  # claims the name
        except FileExistsError:
            continue
        try:
            shutil.move(source, path)
        except OSError:
            path.unlink(missing_ok=True)
            raise
        return path
    raise OSError("too many files with that name")


class Arrivals:
    """Everything the phone sent, newest first. Text is kept in memory only."""

    def __init__(self, folder, changed):
        self.file = folder / "arrivals.json"
        self.changed = changed
        self.lock = threading.Lock()
        self.items = read_json(self.file, [])

    def has(self, item_id):
        """Asked before the phone sends something. When its file has been deleted, it may come again; when only the
        list was cleared, it appears in the list again."""
        with self.lock:
            item = next((i for i in self.items if i["id"] == item_id), None)
            if not item or item["kind"] != "text" and not os.path.exists(item["path"]):
                return False
            back = item.pop("hidden", None)
            if back:
                self._save()
        if back:
            self.changed(None)
        return True

    def add(self, item_id, kind, name, path=None, text=None, when=None):
        item = {"id": item_id, "kind": kind, "name": name, "path": str(path or ""), "text": text,
                "time": when or time.time(), "arrived": time.time(),
                "size": path.stat().st_size if path else len(text)}
        with self.lock:
            self.items = [item] + [i for i in self.items if i["id"] != item_id]
            texts = [i for i in self.items if i["kind"] == "text"][KEEP_TEXTS:]
            self.items = [i for i in self.items if i not in texts][:KEEP_ITEMS]
            self._save()
        self.changed(item)
        return item

    def _save(self):
        write_json(self.file, [i for i in self.items if i["kind"] != "text"])

    def find(self, item_id):
        with self.lock:
            return next((i for i in self.items if i["id"] == item_id), None)

    def recent(self, limit=1000):
        with self.lock:
            items = [i for i in self.items if not i.get("hidden")]
        items = [i for i in items if i["kind"] == "text" or os.path.exists(i["path"])]
        return sorted(items, key=lambda i: i["time"], reverse=True)[:limit]

    def hide(self, ids, hidden=True):
        """Takes entries off the list, or puts them back. Nothing is deleted by this."""
        with self.lock:
            for i in self.items:
                if i["id"] in ids:
                    i.pop("hidden", None)
                    if hidden:
                        i["hidden"] = True
            self._save()
        self.changed(None)

    def drop(self, ids):
        """Makes hiding final. Texts are forgotten; the others stay as hidden entries, so that a screenshot that is still in
        its folder isn't stored a second time. Returns the files."""
        with self.lock:
            files = [i["path"] for i in self.items if i["id"] in ids and i.get("hidden") and i["path"]]
            self.items = [i for i in self.items if i["kind"] != "text" or i["id"] not in ids or not i.get("hidden")]
        return files


class Uploads:
    """Files on their way in. An interrupted one continues where it stopped."""

    class Conflict(Exception):
        def __init__(self, offset):
            super().__init__("wrong offset")
            self.offset = offset

    def __init__(self, folder):
        self.folder = folder
        self.lock = threading.Lock()
        self.owners = {}
        folder.mkdir(parents=True, exist_ok=True)
        for old in folder.iterdir():
            if time.time() - old.stat().st_mtime > PART_DAYS * 86400:
                old.unlink(missing_ok=True)

    def part(self, item_id):
        return self.folder / (hashlib.sha256(item_id.encode()).hexdigest()[:40] + ".part")

    def offset(self, item_id):
        try:
            return self.part(item_id).stat().st_size
        except OSError:
            return 0

    def room(self, size):
        """Whether that much more fits on the disk, and leaves something for everything else."""
        return size <= shutil.disk_usage(self.folder).free - KEEP_FREE

    def receive(self, item_id, offset, total, size, read):
        """Appends size bytes from read(). Returns the finished file's path, or None if there is more to come."""
        part, me = self.part(item_id), object()
        with self.lock:
            have = self.offset(item_id)
            if have > total:
                part.unlink()
                have = 0
            if offset != have or offset + size > total:
                raise self.Conflict(have)
            if not self.room(total - have):
                raise OSError("disk full")
            self.owners[item_id] = me  # a new connection takes over from one that hangs
        with open(part, "ab") as f:
            left = size
            while left:
                data = read(min(CHUNK, left))
                if not data:
                    raise ConnectionError("upload interrupted")
                with self.lock:
                    if self.owners.get(item_id) is not me:
                        raise ConnectionError("upload continued elsewhere")
                    f.write(data)
                    f.flush()
                left -= len(data)
        with self.lock:
            self.owners.pop(item_id, None)
        return part if offset + size == total else None


class Todo:
    """Things the phone still has to do: fetch files, send older screenshots, share its screen, ring."""

    def __init__(self, folder, cond):
        self.file = folder / "todo.json"
        self.cond = cond  # shared with the outbox, so one waiting request notices both
        self.items = read_json(self.file, [])
        self.seq = max([i["seq"] for i in self.items], default=0)

    def add(self, kind, **more):
        with self.cond:
            if kind != "file":
                self.items = [i for i in self.items if i["kind"] != kind]
            self.seq = max(self.seq + 1, int(time.time() * 1000))
            item = {"kind": kind, "seq": self.seq, "id": str(self.seq), "time": time.time(), **more}
            self.items.append(item)
            self._save()
            self.cond.notify_all()
            return item

    def _save(self):
        write_json(self.file, [i for i in self.items if i["kind"] in ("file", "shots")])

    def add_file(self, path):
        path = Path(path)
        return self.add("file", path=str(path), name=path.name, size=path.stat().st_size)

    def hand_out(self, kinds=None):
        """What the phone gets to see when it asks, or only these kinds of it. From then on it may have begun with it."""
        with self.cond:
            items = [i for i in self.pending() if not kinds or i["kind"] in kinds]
            for i in items:
                i["seen"] = True
            return items

    def pending(self):
        with self.cond:
            return [i for i in self.items if i["kind"] in ("file", "shots")
                    or time.time() - i["time"] < (RING_SECONDS if i["kind"] in RINGS else ASK_SECONDS)]

    def newer(self, seq, kinds=None):
        """Whether there is something after seq. kinds: only look at these."""
        return any(i["seq"] > seq and (not kinds or i["kind"] in kinds) for i in self.pending())

    def drop(self, kind):
        """Returns whether the phone has seen one of them, and so may have begun with it."""
        with self.cond:
            gone = [i for i in self.items if i["kind"] == kind]
            self.items = [i for i in self.items if i["kind"] != kind]
            return any(i.get("seen") for i in gone)

    def clear(self):
        """For another phone: what was meant for the one before is none of its business."""
        with self.cond:
            gone, self.items = self.items, []
            self._save()
            return gone

    def done(self, item_id):
        with self.cond:
            found = next((i for i in self.items if i["id"] == item_id), None)
            if found:
                self.items.remove(found)
                self._save()
            return found

    def find(self, item_id):
        with self.cond:
            return next((i for i in self.items if i["id"] == item_id), None)
