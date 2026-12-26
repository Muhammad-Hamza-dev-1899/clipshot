"""Stands in for the desktop during tests: a clipboard that writes to a file, and BlueZ, the Bluetooth service.

The pretend BlueZ does what the real one does with a profile: it opens a door only when a channel is asked for, and
hands over a connected socket. The door is a TCP port here. usage: desk.py CLIPBOARD_FILE DOOR_PORT"""
import socket
import sys
import threading
from pathlib import Path

from gi.repository import Gio, GLib

out, port = Path(sys.argv[1]), int(sys.argv[2])

CLIPBOARD = """<node><interface name="org.clipshot.Clipboard">
<method name="SetImage"><arg type="s" direction="in"/></method><method name="SetText"><arg type="s" direction="in"/></method>
</interface></node>"""
PROFILES = """<node><interface name="org.bluez.ProfileManager1"><method name="RegisterProfile">
<arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/></method></interface></node>"""
OBJECTS = """<node><interface name="org.freedesktop.DBus.ObjectManager"><method name="GetManagedObjects">
<arg type="a{oa{sa{sv}}}" direction="out"/></method></interface></node>"""


def call(_bus, _sender, _path, _iface, method, args, invocation):
    out.write_text(("T" if method == "SetText" else "I") + args.unpack()[0])
    invocation.return_value(None)


def objects(_bus, _sender, _path, _iface, _method, _args, invocation):
    adapter = {"Address": GLib.Variant("s", "00:11:22:33:44:55"), "Powered": GLib.Variant("b", True)}
    invocation.return_value(GLib.Variant("(a{oa{sa{sv}}})", ({"/org/bluez/hci0": {"org.bluez.Adapter1": adapter}},)))


def register(bus, sender, _path, _iface, _method, args, invocation):
    path, _uuid, options = args.unpack()
    if "Channel" in options:  # without it the real one says yes as well, but nothing can connect
        threading.Thread(target=links, args=(bus, sender, path), daemon=True).start()
    invocation.return_value(None)


def links(bus, client, path):
    door = socket.create_server(("127.0.0.1", port))
    while True:
        phone = door.accept()[0]
        fds = Gio.UnixFDList.new()
        bus.call_with_unix_fd_list_sync(
            client, path, "org.bluez.Profile1", "NewConnection",
            GLib.Variant("(oha{sv})", ("/org/bluez/hci0/dev_1", fds.append(phone.fileno()), {})),
            None, Gio.DBusCallFlags.NONE, 5000, fds, None)
        phone.close()


bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
for path, xml, answer in (("/org/clipshot/Clipboard", CLIPBOARD, call), ("/org/bluez", PROFILES, register),
                          ("/", OBJECTS, objects)):
    bus.register_object(path, Gio.DBusNodeInfo.new_for_xml(xml).interfaces[0], answer, None, None)
for name in ("org.clipshot.Clipboard", "org.bluez"):
    Gio.bus_own_name_on_connection(bus, name, 0, None, None)
GLib.MainLoop().run()
