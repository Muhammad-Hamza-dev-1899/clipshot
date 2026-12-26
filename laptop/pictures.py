"""Decoding pictures, in a process of its own that ends right after. Done in the service, which runs all day, each big
picture would leave memory behind that Python doesn't give back.

  pictures.py png | look     picture on stdin; the same as a PNG, or a fingerprint of its pixels, on stdout"""
import hashlib
import subprocess
import sys

SECONDS = 30


def _run(what, data):
    try:
        done = subprocess.run([sys.executable, __file__, what], input=data, capture_output=True, timeout=SECONDS)
    except subprocess.TimeoutExpired as e:
        raise ValueError("this picture takes too long to open") from e
    if done.returncode:
        raise ValueError(done.stderr.decode(errors="replace").strip()[-200:] or "not a picture")
    return done.stdout


def to_png(data):
    """Apps want PNG on the clipboard. Raises ValueError for what isn't a picture."""
    png = _run("png", data)
    return png or data  # empty: it is one already


def pixels(data):
    """The same for two files that look the same, however they are packed."""
    return _run("look", data)


def main(what):
    import gi
    gi.require_version("GdkPixbuf", "2.0")
    from gi.repository import GdkPixbuf, GLib
    data = sys.stdin.buffer.read()
    loader = GdkPixbuf.PixbufLoader()
    try:
        try:
            loader.write(data)
        finally:
            loader.close()
        image = loader.get_pixbuf()
        if what == "look":
            shape = f"{image.get_width()}x{image.get_height()}x{image.get_n_channels()}:"
            out = hashlib.sha256(shape.encode() + image.read_pixel_bytes().get_data()).digest()
        elif data.startswith(b"\x89PNG"):
            out = b""
        else:
            # Level 1: speed matters more than size here.
            ok, out = image.save_to_bufferv("png", ["compression"], ["1"])
            if not ok:
                sys.exit("could not convert the picture")
    except GLib.Error as e:
        sys.exit(e.message)
    sys.stdout.buffer.write(out)


if __name__ == "__main__":
    main(sys.argv[1])
