"""The folders on this laptop that the phone may look into and fetch files from. None until you choose some."""
import hashlib
import os
import stat
import threading
import time
from pathlib import Path

from share import read_json, write_json

MOST = 1000  # entries of one folder
MOST_FOUND = 200
FIND_SECONDS = 4
NOT_INSIDE = {"node_modules", "__pycache__", "venv"}  # thousands of files that nobody looks for by name


class Folders:
    def __init__(self, config):
        self.file = config / "folders.json"
        self.lock = threading.Lock()
        self.paths = [p for p in read_json(self.file, []) if isinstance(p, str)]

    def set(self, path, on):
        path = os.path.abspath(path)
        if on and not os.path.isdir(path):
            raise ValueError("no such folder: " + path)
        if on and os.path.basename(path).startswith("."):
            raise ValueError("Hidden folders can't be shown on the phone")
        with self.lock:
            self.paths = [p for p in self.paths if p != path] + ([path] if on else [])
            write_json(self.file, self.paths)

    @staticmethod
    def key(path):
        """What the phone calls a chosen folder: it doesn't get to know where on the laptop that is."""
        return hashlib.sha256(path.encode(errors="surrogateescape")).hexdigest()[:12]

    def locate(self, at):
        """The file or folder the phone means. None if it is gone, hidden, or outside of the chosen folders."""
        key, *parts = at.split("/")
        root = next((p for p in list(self.paths) if self.key(p) == key), None)
        if not root or any(not p or p.startswith(".") or "\0" in p for p in parts):
            return None
        try:
            base = Path(root).resolve(strict=True)
            path = base.joinpath(*parts).resolve(strict=True)
        except (OSError, RuntimeError):
            return None
        # A link may lead anywhere, so what counts is where it ends.
        if path != base and (base not in path.parents or any(p.startswith(".") for p in path.relative_to(base).parts)):
            return None
        return path

    def _entry(self, path, at="", where=""):
        """None for what the phone can't use: hidden, unreadable, or neither a file nor a folder."""
        name = os.path.basename(path)
        try:
            name.encode()
            info = os.stat(path)
        except (OSError, UnicodeEncodeError):
            return None
        folder = stat.S_ISDIR(info.st_mode)
        if name.startswith(".") or not (folder or stat.S_ISREG(info.st_mode)) or not os.access(path, os.R_OK):
            return None
        return {"kind": "folder" if folder else "file", "size": 0 if folder else info.st_size,
                "time": int(info.st_mtime), "name": name, "at": at, "where": where}

    def look(self, at="", newest=False):
        """What is in a folder, folders first; without an address the chosen folders. None: there is no such folder."""
        if not at:
            found = [self._entry(p, at=self.key(p)) for p in list(self.paths)]
            return [e for e in found if e]
        folder = self.locate(at)
        if not folder or not folder.is_dir():
            return None
        try:
            # Links that lead out of the folder are left out, so that nothing is shown that can't be opened.
            names = [n for n in os.listdir(folder)
                     if not n.startswith(".") and (not (folder / n).is_symlink() or self.locate(f"{at}/{n}"))]
        except OSError:
            return None
        found = [e for e in (self._entry(folder / n) for n in names) if e]
        found.sort(key=lambda e: -e["time"] if newest else e["name"].casefold())
        found.sort(key=lambda e: e["kind"] != "folder")
        return found[:MOST]

    def find(self, wanted):
        """Files and folders whose name has all these words, the newest first."""
        words, found, end = wanted.casefold().split(), [], time.monotonic() + FIND_SECONDS
        for root in list(self.paths) if words else []:
            for folder, inside, files in os.walk(root):
                inside[:] = [d for d in inside if not d.startswith(".") and d not in NOT_INSIDE]
                for name in inside + files:
                    if name.startswith(".") or not all(w in name.casefold() for w in words):
                        continue
                    path = os.path.join(folder, name)
                    at = "/".join([self.key(root), *Path(path).relative_to(root).parts])
                    entry = self.locate(at) and self._entry(path, at, os.path.relpath(folder, os.path.dirname(root)))
                    if entry:
                        found.append(entry)
                if time.monotonic() > end:
                    break
        return sorted(found, key=lambda e: -e["time"])[:MOST_FOUND]
