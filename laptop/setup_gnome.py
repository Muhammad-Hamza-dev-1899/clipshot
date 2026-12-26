"""Used by install.sh: turns the clipboard extension and the keyboard shortcut on or off.

  setup_gnome.py add COMMAND | remove
The shortcut shows up in Settings > Keyboard > Custom Shortcuts, where you can change it.
"""
import sys

from gi.repository import Gio

EXTENSION = "clipshot@local"
MEDIA = "org.gnome.settings-daemon.plugins.media-keys"
PATH = "/org/gnome/settings-daemon/plugins/media-keys/custom-keybindings/clipshot/"

add = sys.argv[1] == "add"
if not Gio.SettingsSchemaSource.get_default().lookup("org.gnome.shell", True):
    sys.exit("This needs the GNOME desktop.")

shell = Gio.Settings.new("org.gnome.shell")
others = [e for e in shell.get_strv("enabled-extensions") if e != EXTENSION]
shell.set_strv("enabled-extensions", others + ([EXTENSION] if add else []))

keys = Gio.Settings.new(MEDIA)
listed = keys.get_strv("custom-keybindings")
mine = Gio.Settings.new_with_path(MEDIA + ".custom-keybinding", PATH)
if not add:
    keys.set_strv("custom-keybindings", [p for p in listed if p != PATH])
    for name in ("name", "command", "binding"):
        mine.reset(name)
elif PATH not in listed:  # an update keeps the keys you may have chosen yourself
    mine.set_string("name", "ClipShot: from your phone")
    mine.set_string("command", sys.argv[2])
    mine.set_string("binding", "<Super><Shift>v")
    keys.set_strv("custom-keybindings", listed + [PATH])
Gio.Settings.sync()
