"""The window behind Super+Shift+V: the phone on the left, and everything it has sent on the right.

It shows what the service says and asks again only when the service has news. Whatever can be started here can be stopped in
the same place."""
import json
import math
import time
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
gi.require_version("Graphene", "1.0")
from gi.repository import (  # noqa: E402
    Adw, Gdk, GdkPixbuf, Gio, GLib, GObject, Graphene, Gsk, Gtk, Pango)

from share import plain  # noqa: E402

SERVICE, PATH = "org.clipshot.Service", "/org/clipshot/Service"
PICTURES = (".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".avif", ".heic")
READABLE = (".png", ".jpg", ".jpeg", ".webp")  # as in words.py
WIDTH, HEIGHT = 172, 196  # of a tile
PAGE = 60  # tiles at first; more on request
KEPT = 180  # small pictures in memory, about half a megabyte each
CSS = """
.tile { border-radius: 14px; background: @card_bg_color; box-shadow: 0 0 0 1px alpha(currentColor, 0.09); }
.snippet { padding: 14px; font-size: 0.95em; }
.kind { font-weight: 700; font-size: 0.8em; letter-spacing: 1px; }
.arrivals flowboxchild { border-radius: 18px; padding: 6px; }
.arrivals .quick { opacity: 0; transition: opacity 120ms; margin: 8px; }
.arrivals flowboxchild:hover .quick, .arrivals flowboxchild:focus-within .quick { opacity: 1; }
.code { font-family: monospace; font-size: 2em; font-weight: 700; letter-spacing: 2px; }
.running { background: alpha(@accent_bg_color, 0.16); }
.move { padding: 10px 6px 10px 12px; }
.move progressbar { margin-top: 4px; }
.state { font-size: 1.15em; font-weight: 700; }
window:drop(active) .sidebar-pane { background: alpha(@accent_bg_color, 0.2); }
"""


def day(when):
    past = (date.today() - datetime.fromtimestamp(when).date()).days
    return "Today" if past <= 0 else "Yesterday" if past == 1 else time.strftime(
        "%A, %-d %B" if past < 300 else "%-d %B %Y", time.localtime(when))


def clock(when):
    return time.strftime("%H:%M" if day(when) == "Today" else "%-d %B, %H:%M", time.localtime(when))


def human(size):
    for unit in ("B", "KB", "MB"):
        if size < 1000:
            return f"{size:.0f} {unit}"
        size /= 1000
    return f"{size:.1f} GB"


def many(n, word):
    return f"{n} {word}" + ("" if n == 1 else "s")


class PhoneFigure(Gtk.Widget):
    """The phone itself. How full the drawing is, is how full its battery is; when it rings, it can be seen ringing."""
    WIDE, HIGH, ROUND, EDGE = 104, 188, 20, 7
    BOLT = "M 2 -11 L -7 2 L -1 2 L -2 11 L 7 -2 L 1 -2 Z"

    def __init__(self):
        super().__init__(width_request=220, height_request=self.HIGH + 8, accessible_role=Gtk.AccessibleRole.IMG)
        self.level, self.charging, self.there, self.waves, self.beat = None, False, False, 0, 0
        style = Adw.StyleManager.get_default()
        for change in ("notify::dark", "notify::high-contrast"):
            style.connect(change, lambda *_: self.queue_draw())

    def show_phone(self, level, charging, there, ringing):
        """level: None when nothing is known about it."""
        if (level, charging, there) != (self.level, self.charging, self.there):
            self.level, self.charging, self.there = level, charging, there
            self.queue_draw()
        if ringing != bool(self.waves):
            self.waves = 3 if ringing else 0
            self.queue_draw()
            if ringing and not self.beat and self.get_settings().get_property("gtk-enable-animations"):
                self.beat = GLib.timeout_add(320, self.swing)
        name = "Your phone" if level is None else f"Your phone: battery {level}%" + (", charging" if charging else "")
        self.update_property([Gtk.AccessibleProperty.LABEL], [name + (", ringing" if ringing else "")])

    def swing(self):
        if not self.waves or not self.get_mapped():
            self.beat, self.waves = 0, 3 if self.waves else 0
            return False
        self.waves = self.waves % 3 + 1
        self.queue_draw()
        return True

    def fill(self):
        dark = Adw.StyleManager.get_default().get_dark()
        fill = ("#1b7f52" if dark else "#1f8a5b") if self.level > 20 or self.charging else \
            ("#9a6700" if dark else "#a86f00") if self.level > 10 else "#c01c28"
        return colour(fill, 1 if self.there else 0.45)

    def do_snapshot(self, snapshot):
        ink = self.get_color()

        def paint(alpha):
            return faded(ink, alpha)
        width, height = self.get_width(), self.get_height()
        x, y, w, h, edge = (width - self.WIDE) / 2, (height - self.HIGH) / 2, self.WIDE, self.HIGH, self.EDGE
        snapshot.append_stroke(rounded(x + 1.5, y + 1.5, w - 3, h - 3, self.ROUND), Gsk.Stroke.new(3),
                               paint(0.85 if self.there else 0.4))
        inside = rounded(x + edge, y + edge, w - 2 * edge, h - 2 * edge, self.ROUND - 6)
        snapshot.append_fill(inside, Gsk.FillRule.WINDING, paint(0.07))
        bottom = y + h - edge
        top = bottom - (h - 2 * edge) * (max(self.level, 3) if self.level is not None else 0) / 100
        layout = self.create_pango_layout("?" if self.level is None else f"{self.level}%")
        font = self.get_pango_context().get_font_description().copy()
        font.set_absolute_size(30 * Pango.SCALE)
        font.set_weight(Pango.Weight.BOLD)
        layout.set_font_description(font)
        wide, high = layout.get_pixel_size()
        bolt = Gsk.Path.parse(self.BOLT)
        # The number is dark where the phone is empty and white where it is full.
        for up, down, full in ((y + edge, top, False), (top, bottom, True)):
            if down <= up:
                continue
            snapshot.push_clip(rect(x, up, w, down - up))
            if full:
                snapshot.append_fill(inside, Gsk.FillRule.WINDING, self.fill())
            letters = colour("#ffffff") if full else paint(0.9 if self.there else 0.6)
            snapshot.save()
            snapshot.translate(Graphene.Point().init(width / 2 - wide / 2, height / 2 - high / 2))
            snapshot.append_layout(layout, letters)
            snapshot.restore()
            if self.charging:
                snapshot.save()
                snapshot.translate(Graphene.Point().init(width / 2, height / 2 + high / 2 + 14))
                snapshot.append_fill(bolt, Gsk.FillRule.WINDING, letters)
                snapshot.restore()
            snapshot.pop()
        accent = Adw.StyleManager.get_default().get_accent_color_rgba()
        stroke = Gsk.Stroke.new(4)
        stroke.set_line_cap(Gsk.LineCap.ROUND)
        for n in range(self.waves):
            for side in (-1, 1):
                r = 24 + n * 13
                dx, dy = side * r * math.cos(0.62), r * math.sin(0.62)
                wave = Gsk.PathBuilder.new()
                wave.move_to(width / 2 + side * w * 0.38 + dx, height / 2 - dy)
                wave.svg_arc_to(r, r, 0, False, side > 0, width / 2 + side * w * 0.38 + dx, height / 2 + dy)
                snapshot.append_stroke(wave.to_path(), stroke, faded(accent, 1 - n * 0.25))


def rect(x, y, w, h):
    return Graphene.Rect().init(x, y, w, h)


def rounded(x, y, w, h, r):
    shape = Gsk.RoundedRect()
    shape.init_from_rect(rect(x, y, w, h), r)
    path = Gsk.PathBuilder.new()
    path.add_rounded_rect(shape)
    return path.to_path()


def colour(name, alpha=1.0):
    made = Gdk.RGBA()
    made.parse(name)
    made.alpha = alpha
    return made


def faded(rgba, alpha):
    made = rgba.copy()
    made.alpha = alpha
    return made


class Switch(Adw.ActionRow):
    """Something that is started and stopped in one place. While it runs the row is coloured and stops it."""

    def __init__(self, icon, act):
        super().__init__(activatable=True, use_markup=False)
        self.icon = Gtk.Image(icon_name=icon)
        self.usual, self.running = icon, None
        self.add_prefix(self.icon)
        self.connect("activated", lambda *_: act(not self.running))

    def show_state(self, title, detail="", running=False):
        self.set_title(title)
        self.set_subtitle(detail)
        if running != self.running:
            self.running = running
            self.icon.set_from_icon_name("media-playback-stop-symbolic" if running else self.usual)
            (self.add_css_class if running else self.remove_css_class)("running")


class MoveRow(Gtk.Box):
    """A file on its way, or waiting for the phone."""

    def __init__(self, move, cancel):
        super().__init__(spacing=6, css_classes=["move"])
        words = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, hexpand=True, valign=Gtk.Align.CENTER, spacing=2)
        words.append(Gtk.Label(label=move["name"], xalign=0, ellipsize=Pango.EllipsizeMode.MIDDLE, tooltip_text=move["name"]))
        self.detail = Gtk.Label(xalign=0, css_classes=["caption", "dim-label", "numeric"], ellipsize=Pango.EllipsizeMode.END)
        words.append(self.detail)
        self.bar = Gtk.ProgressBar()
        words.append(self.bar)
        self.append(words)
        self.button = Gtk.Button(icon_name="window-close-symbolic", valign=Gtk.Align.CENTER, css_classes=["flat", "circular"],
                                 tooltip_text="Cancel")
        self.button.update_property([Gtk.AccessibleProperty.LABEL], ["Cancel " + move["name"]])
        self.button.connect("clicked", lambda *_: cancel(move["id"]))
        self.append(self.button)

    def update(self, move, sharing):
        moving = move["done"] is not None
        self.bar.set_visible(moving)
        self.button.set_visible(move["out"] or not moving)  # what comes in is the phone's to stop
        if moving:
            self.bar.set_fraction(move["done"] / max(1, move["size"]))
            way = "To the phone" if move["out"] else "From the phone"
            self.detail.set_label(f"{way} · {human(move['done'])} of {human(move['size'])}")
        else:
            waits = "Waiting for the phone" if sharing else "Waiting until you resume"
            self.detail.set_label(waits + (f" · {human(move['size'])}" if move["size"] else ""))


class PhonePane(Gtk.Box):
    """The left side: how the phone is, and what can be done with it."""

    def __init__(self, window):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=16, margin_start=14, margin_end=14, margin_bottom=18)
        self.window = window
        self.figure = PhoneFigure()
        self.append(self.figure)
        words = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=3)
        self.state = Gtk.Label(css_classes=["state"], wrap=True, justify=Gtk.Justification.CENTER)
        self.detail = Gtk.Label(css_classes=["dim-label"], wrap=True, justify=Gtk.Justification.CENTER)
        words.append(self.state)
        words.append(self.detail)
        self.append(words)
        self.pair = Gtk.Button(label="Pair a phone", css_classes=["pill", "suggested-action"], action_name="win.pair")
        self.send = Gtk.Button(label="Send files…", css_classes=["pill", "suggested-action"],
                               tooltip_text="You can also drop files anywhere on this window, or paste them")
        self.send.connect("clicked", lambda *_: window.pick())
        self.append(self.pair)
        self.append(self.send)

        self.ring = Switch("audio-volume-high-symbolic", window.ring)
        self.cast = Switch("phone-symbolic", lambda on: window.screen("cast", on))
        self.watch = Switch("video-display-symbolic", lambda on: window.screen("watch", on))
        self.acts = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"])
        for row in (self.ring, self.cast, self.watch):
            self.acts.append(row)
        self.append(self.acts)

        self.moves = {}
        self.moving = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.moving.append(Gtk.Label(label="On the way", xalign=0, css_classes=["heading"], margin_start=4))
        self.move_list = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"])
        self.moving.append(self.move_list)
        self.append(self.moving)

        self.about = Adw.ExpanderRow(title="About this phone")
        self.about_box = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"])
        self.about_box.append(self.about)
        self.append(self.about_box)
        self.facts, self.lines = [], None

    def show_status(self, now):
        about, ring = now["about"] or {}, now["ring"]
        known = now["paired"] or now["phone"]
        there = now["phone"]
        self.figure.show_phone(about.get("battery"), about.get("charging", False), there, ring.get("state") == "ringing")
        if not known:
            state, detail = "No phone yet", "Pair one to share screenshots, files and copied text."
        elif ring:
            state, detail = ring["title"], ring["detail"]
        elif not now["sharing"]:
            state, detail = "Paused", "Nothing is shared until you resume."
        elif now["paused"]:
            state, detail = about.get("model") or "Your phone", "Paused there. Open ClipShot on the phone to resume."
        elif there:
            state = about.get("model") or "Connected"
            route = (("Connected over " if about.get("model") else "Over ") + now["route"]) if now["route"] else \
                "Connected" if about.get("model") else ""
            detail = " · ".join(filter(None, (route, "screen off" if now["asleep"] else "")))
            if about.get("charging") or about.get("plugged"):
                detail += "\n" + about["power"][:1].upper() + about["power"][1:]
        else:
            state = about.get("model") or "Your phone is away"
            seen = max(now["seen"], about.get("when", 0))
            detail = ("Away. " if about.get("model") else "") + (f"Last seen {clock(seen)}" if seen else "Waiting for it")
        self.state.set_label(state)
        self.detail.set_label(detail)
        self.detail.set_visible(bool(detail))
        self.pair.set_visible(not known)
        self.send.set_visible(bool(known))
        self.acts.set_visible(bool(known))
        self.show_acts(now)
        self.show_moves(now["moves"], now["sharing"])
        self.show_about(now, about)

    def show_acts(self, now):
        ring, asked = now["ring"], now["asked"]
        findable, paused = (now["about"] or {}).get("findable", True), "Not while ClipShot is paused there"
        resting = "Not while sharing is paused" if not now["sharing"] else paused if now["paused"] else ""
        self.ring.set_sensitive(bool(ring) or findable and not now["paused"])
        self.ring.show_state({"asked": "Cancel ringing", "stopping": "Stopping…"}.get(ring["state"], "Stop ringing")
                             if ring else "Ring my phone", "" if ring else paused if now["paused"] else
                             "Even when it is silent" if findable else "Turned off in ClipShot on the phone", running=bool(ring))
        waits = "Waiting for you to allow it on the phone"
        for row, kind, on, start, stop, hint in (
                (self.cast, "cast", now["casting"], "See the phone's screen", "Stop showing its screen", "In a window here"),
                (self.watch, "watch", now["watched"], "Share this screen", "Stop sharing this screen", "To see it on the phone")):
            row.show_state(stop if on else "Cancel" if kind in asked else start,
                           ("Your phone sees this screen now" if kind == "watch" else "It is open in a window") if on else
                           waits if kind in asked else resting or hint, running=on or kind in asked)
            row.set_sensitive(on or kind in asked or not resting)

    def show_moves(self, moves, sharing):
        now = {m["id"]: m for m in moves}
        for gone in [i for i in self.moves if i not in now]:
            self.move_list.remove(self.moves.pop(gone).get_parent())
        for i, move in now.items():
            if i not in self.moves:
                self.moves[i] = MoveRow(move, self.window.cancel)
                self.move_list.append(Gtk.ListBoxRow(child=self.moves[i], activatable=False))
            self.moves[i].update(move, sharing)
        self.moving.set_visible(bool(now))

    def show_about(self, now, about):
        lines = [(n, v) for n, v in about.get("lines", ())]
        if lines:
            lines.append(("Heard at", clock(about["when"])))
        if now["version"]:
            lines.append(("App on the phone", now["version"]))
        self.about_box.set_visible(bool(lines))
        if lines == self.lines:
            return
        self.lines = lines
        for row in self.facts:
            self.about.remove(row)
        self.facts = [Adw.ActionRow(use_markup=False, title=name, subtitle=value, css_classes=["property"])
                      for name, value in lines]
        for row in self.facts:
            self.about.add_row(row)


class Window(Adw.ApplicationWindow):
    def __init__(self, app):
        super().__init__(application=app, title="ClipShot", default_width=1080, default_height=740, width_request=360,
                         height_request=400)
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.loader = ThreadPoolExecutor(3)
        self.pictures = OrderedDict()  # the small ones, those used last at the end
        self.items, self.found, self.built = [], [], None
        self.kind, self.wanted, self.most = "all", "", PAGE
        self.now = None
        self.boxes = []
        self.pairing = self.fix = None
        self.unsure = {}  # taken off the list a moment ago: toast -> what to do when nobody wants it back

        self.make_actions()
        self.pane = PhonePane(self)
        side = Adw.ToolbarView(css_classes=["sidebar-pane"], content=Gtk.ScrolledWindow(
            child=self.pane, hscrollbar_policy=Gtk.PolicyType.NEVER, vexpand=True))
        bar = Adw.HeaderBar(title_widget=Adw.WindowTitle(title="ClipShot"))
        bar.pack_end(Gtk.MenuButton(icon_name="open-menu-symbolic", menu_model=self.menu(), tooltip_text="Menu", primary=True))
        side.add_top_bar(bar)
        self.split = Adw.OverlaySplitView(sidebar=side, content=self.arrivals(), min_sidebar_width=270, max_sidebar_width=310,
                                          sidebar_width_fraction=0.28)
        narrow = Adw.Breakpoint.new(Adw.BreakpointCondition.parse("max-width: 700sp"))
        narrow.add_setter(self.split, "collapsed", True)
        narrow.add_setter(self.split, "show-sidebar", False)
        narrow.add_setter(self.reveal, "visible", True)
        self.add_breakpoint(narrow)
        self.split.connect("notify::collapsed", lambda *_: self.show_banner())
        self.reveal.bind_property("active", self.split, "show-sidebar",
                                  GObject.BindingFlags.BIDIRECTIONAL | GObject.BindingFlags.SYNC_CREATE)
        self.toasts = Adw.ToastOverlay(child=self.split)
        self.set_content(self.toasts)

        drop = Gtk.DropTarget.new(Gdk.FileList, Gdk.DragAction.COPY)
        drop.connect("drop", lambda _t, files, _x, _y: self.send([f.get_path() for f in files.get_files()]))
        self.add_controller(drop)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", self.pressed)
        self.add_controller(keys)
        self.connect("close-request", self.leave)
        for signal, act in (("Changed", self.refresh_items), ("PhoneChanged", self.refresh_status),
                            ("Moving", self.refresh_status)):
            self.bus.signal_subscribe(SERVICE, SERVICE, signal, PATH, None, Gio.DBusSignalFlags.NONE, lambda *_, a=act: a())
        Gio.bus_watch_name_on_connection(self.bus, SERVICE, Gio.BusNameWatcherFlags.NONE,
                                         lambda *_: (self.refresh_status(), self.refresh_items()), lambda *_: self.offline())

    def make_actions(self):
        for name, act in (("folders", lambda: FolderDialog(self).present(self)), ("clear", self.clear), ("forget", self.forget),
                          ("pair", lambda: self.call("Pair", done=self.show_code)), ("copy", self.copy), ("open", self.open),
                          ("copy-text", self.copy_text), ("show-text", self.read_text), ("folder", self.folder),
                          ("delete", self.delete)):
            action = Gio.SimpleAction.new(name, None)
            action.connect("activate", lambda *_, a=act: a())
            self.add_action(action)
        fetch = Gio.SimpleAction.new("fetch", GLib.VariantType("i"))
        fetch.connect("activate", lambda _a, days: self.call("Ask", GLib.Variant("(su)", ("shots", days.get_int32()))))
        self.add_action(fetch)
        self.switches = {}
        for name in ("sharing", "text"):
            action = Gio.SimpleAction.new_stateful(name, None, GLib.Variant("b", True))
            action.connect("change-state", lambda _a, on, n=name: self.call("Set", GLib.Variant("(sb)", (n, on.get_boolean()))))
            self.add_action(action)
            self.switches[name] = action

    @staticmethod
    def menu():
        menu, fetch, older = Gio.Menu(), Gio.Menu(), Gio.Menu()
        for label, days in (("Last 24 hours", 1), ("Last 7 days", 7), ("Last 30 days", 30)):
            older.append(label, f"win.fetch({days})")
        fetch.append_submenu("Fetch the phone's screenshots", older)
        menu.append_section(None, fetch)
        for section in ((("Share with the phone", "win.sharing"), ("Send copied text to it", "win.text"),
                         ("Folders the phone may open…", "win.folders")),
                        (("Clear this list", "win.clear"),),
                        (("Pair a phone…", "win.pair"), ("Forget the phone…", "win.forget"))):
            part = Gio.Menu()
            for label, action in section:
                part.append(label, action)
            menu.append_section(None, part)
        return menu

    def arrivals(self):
        """The right side: what the phone has sent."""
        self.reveal = Gtk.ToggleButton(icon_name="phone-symbolic", tooltip_text="Your phone", visible=False, active=True)
        self.entry = Gtk.SearchEntry(placeholder_text="Search names, texts and words in screenshots", hexpand=True)
        self.entry.connect("search-changed", lambda e: self.look_for(e.get_text()))
        self.entry.connect("stop-search", lambda _e: self.back())
        self.entry.set_key_capture_widget(self)
        bar = Adw.HeaderBar(title_widget=Adw.Clamp(child=self.entry, maximum_size=460))
        bar.pack_start(self.reveal)
        self.banner = Adw.Banner()
        self.banner.connect("button-clicked", lambda *_: self.fix and self.fix())
        kinds = Adw.ToggleGroup(halign=Gtk.Align.CENTER, margin_top=4, margin_bottom=8, css_classes=["round"])
        for name, label in (("all", "All"), ("shot", "Screenshots"), ("file", "Files"), ("text", "Text")):
            kinds.add(Adw.Toggle(name=name, label=label))
        kinds.connect("notify::active-name", lambda g, _p: self.choose(g.get_active_name()))

        self.list = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, margin_start=18, margin_end=18, margin_bottom=18,
                            css_classes=["arrivals"])
        scroll = Gtk.ScrolledWindow(child=self.list, hscrollbar_policy=Gtk.PolicyType.NEVER, vexpand=True)
        self.first = Gtk.Button(label="Pair a phone", halign=Gtk.Align.CENTER, action_name="win.pair",
                                css_classes=["pill", "suggested-action"])
        self.empty = Adw.StatusPage(icon_name="phone-symbolic", vexpand=True, child=self.first)
        self.stack = Gtk.Stack()
        self.stack.add_named(scroll, "list")
        self.stack.add_named(self.empty, "empty")

        chosen = Gio.Menu()
        for section in ((("Open", "win.open"), ("Copy", "win.copy"), ("Copy the text in it", "win.copy-text"),
                         ("Read the text in it…", "win.show-text"), ("Show in folder", "win.folder")), (("Delete", "win.delete"),)):
            part = Gio.Menu()
            for label, action in section:
                item = Gio.MenuItem.new(label, action)
                item.set_attribute_value("hidden-when", GLib.Variant("s", "action-disabled"))
                part.append_item(item)
            chosen.append_section(None, part)
        self.popover = Gtk.PopoverMenu.new_from_model(chosen)
        self.popover.set_has_arrow(False)
        self.popover.set_halign(Gtk.Align.START)
        self.popover.set_parent(self.stack)

        self.selection = Gtk.ActionBar(revealed=False)
        self.count = Gtk.Label(css_classes=["dim-label"])
        self.selection.pack_start(self.count)
        self.selection.pack_end(Gtk.Button(icon_name="user-trash-symbolic", tooltip_text="Delete (Del)", action_name="win.delete"))
        for label, action, style in (("Copy", "copy", ["suggested-action"]), ("Copy text", "copy-text", []), ("Open", "open", []),
                                     ("Show in folder", "folder", [])):
            button = Gtk.Button(label=label, css_classes=style, action_name="win." + action)
            self.selection.pack_end(button)
            if action != "copy":  # the menu of the right mouse button has them all
                self.lookup_action(action).bind_property("enabled", button, "visible", GObject.BindingFlags.SYNC_CREATE)
        page = Adw.ToolbarView(content=self.stack)
        page.add_top_bar(bar)
        page.add_top_bar(self.banner)
        page.add_top_bar(kinds)
        page.add_bottom_bar(self.selection)
        return page

    # ------------------------------------------------------------ service

    def call(self, method, args=None, done=None):
        def finished(bus, result):
            try:
                answer = bus.call_finish(result).unpack()
            except GLib.Error as e:
                if method not in ("Recent", "Status", "Find"):  # the banner says so already
                    self.say(plain(e))
                return
            if done:
                done(*answer)
        self.bus.call(SERVICE, PATH, SERVICE, method, args, None, Gio.DBusCallFlags.NO_AUTO_START, 5000, None, finished)

    def refresh_status(self):
        self.call("Status", done=lambda text: self.show_status(json.loads(text)))

    def refresh_items(self):
        self.call("Recent", done=lambda text: self.show_items(json.loads(text)))
        if self.wanted:
            self.ask_for_found()  # more may have been read meanwhile

    def show_status(self, now):
        self.now = now
        self.pane.show_status(now)
        for name, action in self.switches.items():
            action.set_state(GLib.Variant("b", now[name]))
        self.lookup_action("forget").set_enabled(now["paired"])
        self.show_banner()
        if self.pairing and now["pairing"] != "open":
            self.pairing.close()
        if self.stack.get_visible_child() == self.empty:
            self.show_nothing()

    def show_banner(self):
        now = self.now
        if not now:
            return
        if now["ring"] and self.split.get_collapsed():  # the button for it is out of sight
            self.warn(now["ring"]["title"], now["ring"]["button"], lambda: self.ring(False))
        elif not now["sharing"]:
            self.warn("Sharing is paused", "Resume", lambda: self.call("Set", GLib.Variant("(sb)", ("sharing", True))))
        elif now["bluetooth"] == "off" and not now["phone"]:
            self.warn("With Bluetooth on, your phone reaches this laptop without Wi-Fi.", "Bluetooth settings",
                      self.bluetooth_settings)
        else:
            self.warn(None)

    def warn(self, text, button=None, fix=None):
        if text:
            self.banner.set_title(text)
            self.banner.set_button_label(button or None)
        self.fix = fix
        self.banner.set_revealed(bool(text))

    def offline(self):
        self.now = None
        self.warn("ClipShot's background service isn't running.", "Start", lambda: Gio.Subprocess.new(
            ["systemctl", "--user", "start", "clipshot"], Gio.SubprocessFlags.NONE))

    @staticmethod
    def bluetooth_settings():
        for app in Gio.AppInfo.get_all():
            if app.get_id() == "gnome-bluetooth-panel.desktop":
                app.launch([], None)

    def say(self, text, button=None, act=None):
        toast = Adw.Toast(title=GLib.markup_escape_text(text), timeout=5 if button else 3)
        if button:
            toast.set_button_label(button)
            toast.connect("button-clicked", lambda *_: act())
        self.toasts.add_toast(toast)
        return toast

    # ------------------------------------------------------------ the phone

    def ring(self, on):
        self.call("Ask", GLib.Variant("(su)", ("ring" if on else "hush", 0)))

    def screen(self, what, on):
        if not on:
            return self.call("StopScreen", GLib.Variant("(s)", (what,)))
        now = self.now or {}
        said = "Your phone is away. It asks you when it is back within two minutes." if not now.get("phone") else \
            "Unlock your phone, then tap the ClipShot message on it." if now.get("asleep") else \
            "Now tap the ClipShot message on your phone."
        return self.call("Ask", GLib.Variant("(su)", (what, 0)), lambda: self.say(said))

    def cancel(self, item_id):
        self.call("Cancel", GLib.Variant("(s)", (item_id,)))

    def send(self, paths):
        paths = [p for p in paths if p]
        if paths:
            self.call("Send", GLib.Variant("(as)", (paths,)))
        return bool(paths)

    def paste(self):
        """Files copied in the file manager go to the phone."""
        def read(clipboard, result):
            try:
                files = clipboard.read_value_finish(result).get_files()
            except GLib.Error as e:
                return self.say(plain(e))
            return self.send([f.get_path() for f in files])
        self.get_clipboard().read_value_async(Gdk.FileList, GLib.PRIORITY_DEFAULT, None, read)

    def pick(self):
        def picked(dialog, result):
            try:
                files = dialog.open_multiple_finish(result)
            except GLib.Error:
                return  # cancelled
            self.send([files.get_item(i).get_path() for i in range(files.get_n_items())])
        Gtk.FileDialog(title="Send to the phone").open_multiple(self, None, picked)

    def show_code(self, text):
        """The code to type on the phone. The dialog goes away by itself once that has happened, and the code with it."""
        offer = json.loads(text)
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        box.append(Gtk.Label(label=offer["code"], css_classes=["code"], margin_top=6, selectable=True, can_focus=False))
        where = "\n".join(offer["addresses"])
        which = "this address" if len(offer["addresses"]) == 1 else "one of these addresses"
        box.append(Gtk.Label(label=f"If the phone doesn't find this laptop, also type {which} there:\n{where}"
                             if where else "This laptop has no network. Pair the phone in Bluetooth settings first, "
                             "then type the code.", wrap=True, justify=Gtk.Justification.CENTER, css_classes=["dim-label"]))
        dialog = Adw.AlertDialog(heading="Type this code on the phone",
                                 body="Open ClipShot there. The code works once, within 10 minutes, while this is open.",
                                 extra_child=box)
        dialog.add_response("close", "Cancel")

        def closed(_dialog):
            self.pairing = None

            def check(text):
                state = json.loads(text)["pairing"]
                if state == "open":
                    self.call("CancelPair")
                elif state:
                    self.say({"used": "Phone paired", "guessed": "Too many wrong codes. Pair again to get a new one"}.get(
                        state, "The code has expired"))
            self.call("Status", done=check)
        dialog.connect("closed", closed)
        self.pairing = dialog
        dialog.present(self)

    def forget(self):
        dialog = Adw.AlertDialog(heading="Forget the phone?", body="It can't reach this laptop any more until you pair it again. "
                                 "What it has sent stays here.")
        dialog.add_response("keep", "Cancel")
        dialog.add_response("forget", "Forget")
        dialog.set_response_appearance("forget", Adw.ResponseAppearance.DESTRUCTIVE)
        dialog.connect("response::forget", lambda *_: self.call("Forget", done=lambda: self.say("Phone forgotten")))
        dialog.present(self)

    # ------------------------------------------------------------ search

    def look_for(self, wanted):
        wanted = " ".join(wanted.split())
        if wanted != self.wanted:
            self.wanted, self.most = wanted, PAGE
            if wanted:
                self.ask_for_found()
            else:
                self.found = []
                self.build()

    def ask_for_found(self):
        wanted = self.wanted
        self.call("Find", GLib.Variant("(s)", (wanted,)), lambda text: self.show_found(wanted, json.loads(text)))

    def show_found(self, wanted, found):
        if wanted == self.wanted and (self.built != (wanted, found)):
            self.found = found
            self.build()

    def back(self):
        """Escape: one step at a time."""
        if self.entry.get_text():
            self.entry.set_text("")
        elif self.selected():
            for box in self.boxes:
                box.unselect_all()
        else:
            self.close()

    # ------------------------------------------------------------ list

    def choose(self, kind):
        self.kind, self.most = kind, PAGE
        self.build()

    def show_items(self, items):
        if items != self.items or self.built is None:
            self.items = items
            if not self.wanted or self.built is None:
                self.build()

    def show_nothing(self):
        paired = not self.now or self.now["paired"] or self.now["phone"]
        what = {"shot": "screenshots", "file": "files", "text": "texts"}.get(self.kind)
        self.first.set_visible(not paired and not self.wanted)
        self.empty.set_icon_name("system-search-symbolic" if self.wanted else "phone-symbolic")
        self.empty.set_title("Nothing found" if self.wanted else f"No {what} yet" if what else "Nothing here yet")
        self.empty.set_description(
            "Screenshots you take on the phone, and what you share to ClipShot there, appear here." if not self.wanted else
            "Only names were searched. To search the text in pictures, install the package tesseract-ocr, then log in "
            "again." if self.now and self.now["reading"] == "missing" else "Try fewer or other words.")
        self.stack.set_visible_child(self.empty)

    def build(self):
        chosen = {i["id"] for i in self.selected()}
        while child := self.list.get_first_child():
            self.list.remove(child)
        self.boxes = []
        items = self.found if self.wanted else self.items
        self.built = self.wanted, items
        visible = [i for i in items if self.kind in ("all", i["kind"])]
        if visible:
            self.stack.set_visible_child_name("list")
        else:
            self.show_nothing()
        heading = None
        for item in visible[:self.most]:
            if day(item["time"]) != heading:
                heading = day(item["time"])
                self.list.append(Gtk.Label(label=heading, xalign=0, css_classes=["heading"], margin_top=14, margin_bottom=4,
                                           margin_start=6))
                box = Gtk.FlowBox(selection_mode=Gtk.SelectionMode.MULTIPLE, homogeneous=True, max_children_per_line=12,
                                  activate_on_single_click=False, valign=Gtk.Align.START, min_children_per_line=1)
                box.connect("selected-children-changed", lambda *_: self.changed())
                box.connect("child-activated", lambda _b, child: self.open([child.item]))
                self.boxes.append(box)
                self.list.append(box)
            child = self.tile(item)
            self.boxes[-1].append(child)
            if item["id"] in chosen:
                self.boxes[-1].select_child(child)
        if len(visible) > self.most:
            more = Gtk.Button(label=f"Show older ({len(visible) - self.most})", halign=Gtk.Align.CENTER, margin_top=16,
                              css_classes=["pill"])
            more.connect("clicked", lambda *_: self.show_more())
            self.list.append(more)
        self.changed()

    def show_more(self):
        self.most += PAGE
        self.build()

    @staticmethod
    def is_picture(item):
        return bool(item["path"]) and item["name"].lower().endswith(PICTURES)

    def tile(self, item):
        frame = Gtk.Overlay(css_classes=["tile"], overflow=Gtk.Overflow.HIDDEN, width_request=WIDTH, height_request=HEIGHT)
        if item["kind"] == "text":
            frame.set_child(Gtk.Label(label=item["text"][:400], wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, lines=8,
                                      ellipsize=Pango.EllipsizeMode.END, xalign=0, yalign=0, max_width_chars=18,
                                      css_classes=["snippet"]))
        elif self.is_picture(item):
            # On top of an empty box, because an overlay's extra children don't influence its size.
            picture = Gtk.Picture(content_fit=Gtk.ContentFit.COVER, can_shrink=True)
            frame.set_child(Gtk.Box())
            frame.add_overlay(picture)
            self.thumbnail(item, picture, lambda: frame.set_child(self.symbol(item)))
        else:
            frame.set_child(self.symbol(item))
        quick = Gtk.Button(icon_name="edit-copy-symbolic", tooltip_text="Copy", halign=Gtk.Align.END, valign=Gtk.Align.START,
                           css_classes=["quick", "osd", "circular"])
        quick.connect("clicked", lambda *_: self.copy([item]))
        frame.add_overlay(quick)
        name = item.get("line") or (item["name"] if item["kind"] == "file" else item.get("caption") or (
            "Text" if item["kind"] == "text" else "Screenshot"))  # "line" is why it was found
        when = time.strftime("%H:%M", time.localtime(item["time"]))
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2, halign=Gtk.Align.CENTER, width_request=WIDTH)
        box.append(frame)
        box.append(Gtk.Label(label=name, xalign=0, max_width_chars=18, margin_top=6, margin_start=4, margin_end=4,
                             ellipsize=Pango.EllipsizeMode.MIDDLE if name == item["name"] else Pango.EllipsizeMode.END))
        box.append(Gtk.Label(label=f"{when} · {human(item['size'])}" if item["kind"] == "file" else when, xalign=0,
                             margin_start=4, css_classes=["dim-label", "caption", "numeric"]))
        child = Gtk.FlowBoxChild(child=box, tooltip_text=name[:300])
        child.item = item
        drag = Gtk.DragSource(actions=Gdk.DragAction.COPY)
        drag.connect("prepare", self.drag, child)
        child.add_controller(drag)
        click = Gtk.GestureClick(button=Gdk.BUTTON_SECONDARY)
        click.connect("pressed", lambda _g, _n, x, y: self.show_menu(child, x, y))
        child.add_controller(click)
        return child

    @staticmethod
    def symbol(item):
        """For what can't be shown itself."""
        icon = Gio.content_type_get_icon(Gio.content_type_guess(item["name"], None)[0])
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10, valign=Gtk.Align.CENTER)
        box.append(Gtk.Image(gicon=icon, pixel_size=64))
        if ending := item["name"].rpartition(".")[2][:8].upper() if "." in item["name"] else "":
            box.append(Gtk.Label(label=ending, css_classes=["kind", "dim-label"]))
        return box

    def show_menu(self, child, x, y):
        if not child.is_selected():
            for box in self.boxes:
                box.unselect_all()
            child.get_parent().select_child(child)
        found, point = child.compute_point(self.stack, Graphene.Point().init(x, y))
        where = Gdk.Rectangle()
        where.x, where.y, where.width, where.height = (int(point.x), int(point.y), 1, 1) if found else (0, 0, 1, 1)
        self.popover.set_pointing_to(where)
        self.popover.popup()

    def thumbnail(self, item, picture, broken):
        key = item["path"], item["size"]
        if key in self.pictures:
            self.pictures.move_to_end(key)
            picture.set_paintable(self.pictures[key])
            return
        scale = self.get_scale_factor()
        wide, high = WIDTH * scale, HEIGHT * scale

        def load():
            try:
                image = GdkPixbuf.Pixbuf.new_from_file_at_scale(key[0], wide, -1, True)
            except GLib.Error:
                GLib.idle_add(lambda: broken() and False)
                return
            if image.get_height() > high:  # the top says what a screenshot is about; the rest isn't kept
                image = image.new_subpixbuf(0, 0, image.get_width(), high).copy()
            texture = Gdk.Texture.new_for_pixbuf(image)
            GLib.idle_add(ready, texture)

        def ready(texture):
            self.pictures[key] = texture
            while len(self.pictures) > KEPT:
                self.pictures.popitem(last=False)
            picture.set_paintable(texture)
            return False
        try:
            self.loader.submit(load)
        except RuntimeError:
            pass  # the window is closing

    def drag(self, _source, _x, _y, child):
        items = self.selected()
        if child.item not in items:
            items = [child.item]
        files = [Gio.File.new_for_path(i["path"]) for i in items if i["path"]]
        if files:
            return Gdk.ContentProvider.new_for_value(Gdk.FileList.new_from_list(files))
        return Gdk.ContentProvider.new_for_value(GObject.Value(str, "\n".join(i["text"] for i in items)))

    def selected(self):
        return [child.item for box in self.boxes for child in box.get_selected_children()]

    def changed(self):
        items = self.selected()
        n = len(items)
        readable = n == 1 and bool(items[0]["path"]) and items[0]["name"].lower().endswith(READABLE)
        for name, on in (("open", 0 < n <= 10), ("copy", n > 0), ("delete", n > 0), ("copy-text", readable),
                         ("show-text", n == 1 and (readable or items[0]["kind"] == "text")),
                         ("folder", n == 1 and bool(items[0]["path"]))):
            self.lookup_action(name).set_enabled(on)
        self.selection.set_revealed(n > 0)
        self.count.set_label(f"{n} selected")

    # ------------------------------------------------------------ what can be done with them

    def copy(self, items=None):
        items = items or self.selected()
        if not items:
            return
        if len(items) == 1 and (items[0]["kind"] == "text" or self.is_picture(items[0])):
            # Through the service, so that it isn't sent straight back to the phone.
            self.call("Copy", GLib.Variant("(s)", (items[0]["id"],)), lambda: self.say("Copied. Press Ctrl+V to paste."))
        elif files := [Gio.File.new_for_path(i["path"]) for i in items if i["path"]]:
            self.get_clipboard().set_content(Gdk.ContentProvider.new_for_value(Gdk.FileList.new_from_list(files)))
            self.say(many(len(files), "file") + " copied")
        else:
            self.get_clipboard().set("\n".join(i["text"] for i in items))
            self.say("Copied")

    def copy_text(self):
        """All of the text in a picture. Whoever needs only a part of it gets it from "Show"."""
        item = self.selected()[0]
        self.call("CopyText", GLib.Variant("(s)", (item["id"],)),
                  lambda: self.say("Text copied", "Show", lambda: self.read_text(item)))

    def read_text(self, item=None):
        item = item or self.selected()[0]
        self.call("TextIn", GLib.Variant("(s)", (item["id"],)), lambda text: self.show_text(text, item["kind"] == "text"))

    def show_text(self, text, whole):
        view = Gtk.TextView(editable=False, wrap_mode=Gtk.WrapMode.WORD_CHAR, top_margin=14, bottom_margin=14, left_margin=18,
                            right_margin=18)
        view.get_buffer().set_text(text)
        page = Adw.ToolbarView(content=Gtk.ScrolledWindow(child=view, propagate_natural_height=True))
        page.add_top_bar(Adw.HeaderBar())
        Adw.Dialog(title="Text from the phone" if whole else "Text in the picture", child=page, content_width=480,
                   content_height=420).present(self)

    def open(self, items=None):
        for item in (items or self.selected())[:10]:
            if item["path"]:
                Gtk.FileLauncher.new(Gio.File.new_for_path(item["path"])).launch(self, None, None)
            else:
                self.show_text(item["text"], True)

    def folder(self):
        Gtk.FileLauncher.new(Gio.File.new_for_path(self.selected()[0]["path"])).open_containing_folder(self, None, None)

    def delete(self):
        items = self.selected()
        files = sum(bool(i["path"]) for i in items)
        self.take_away([i["id"] for i in items], ("Deleted" if not files else "Moved to the trash" if len(items) == 1 else
                                                  many(len(items), "item") + " deleted"), trash=True)

    def clear(self):
        if self.items:
            self.take_away([i["id"] for i in self.items], "List cleared. The files stay in their folders.", trash=False)

    def take_away(self, ids, said, trash):
        """Off the list at once, but only for good when the message about it is gone."""
        def finish():
            if self.unsure.pop(toast, None):
                self.call("Drop", GLib.Variant("(asb)", (ids, trash)))

        def undo():
            self.unsure.pop(toast, None)
            self.call("Hide", GLib.Variant("(asb)", (ids, False)))
        self.call("Hide", GLib.Variant("(asb)", (ids, True)))
        toast = self.say(said, "Undo", undo)
        self.unsure[toast] = finish
        toast.connect("dismissed", lambda *_: finish())

    def leave(self, _window):
        for finish in list(self.unsure.values()):
            finish()
        self.bus.flush_sync(None)
        self.loader.shutdown(wait=False, cancel_futures=True)
        self.popover.unparent()
        return False

    def pressed(self, _c, key, _code, mods):
        control = mods & Gdk.ModifierType.CONTROL_MASK
        typing = isinstance(self.get_focus(), Gtk.Text) and self.entry.get_text()
        if key == Gdk.KEY_Escape:
            self.back()
        elif control and key == Gdk.KEY_f:
            self.entry.grab_focus()
        elif control and key == Gdk.KEY_c and self.selected():
            self.copy()
        elif control and key == Gdk.KEY_v and self.get_clipboard().get_formats().contain_gtype(Gdk.FileList):
            self.paste()
        elif control and key == Gdk.KEY_a and not typing:
            for box in self.boxes:
                box.select_all()
        elif key == Gdk.KEY_Delete and self.selected() and not typing:
            self.delete()
        else:
            return False
        return True


class FolderDialog(Adw.PreferencesDialog):
    """Which folders of this laptop the phone may look into. None, until you turn one on."""

    def __init__(self, window):
        super().__init__(content_height=560, title="Folders the phone may open", content_width=460)
        self.window = window
        page = Adw.PreferencesPage()
        self.group = Adw.PreferencesGroup(description="Your phone can open and fetch what is in the folders you turn on, "
                                          "also from another network, as long as this laptop is awake. It can't change "
                                          "or delete anything, and doesn't see hidden files.")
        page.add(self.group)
        add = Adw.PreferencesGroup()
        button = Adw.ButtonRow(title="Add another folder…", start_icon_name="folder-new-symbolic")
        button.connect("activated", self.pick)
        add.add(button)
        page.add(add)
        self.add(page)
        self.rows = []
        self.refresh()

    def refresh(self):
        self.window.call("Folders", done=self.show)

    def show(self, text):
        for row in self.rows:
            self.group.remove(row)
        self.rows = []
        home = GLib.get_home_dir()
        for f in json.loads(text):
            where = "~" + f["path"][len(home):] if f["path"].startswith(home + "/") else f["path"]
            row = Adw.SwitchRow(title=GLib.markup_escape_text(f["name"]), subtitle=GLib.markup_escape_text(where),
                                active=f["on"])
            row.connect("notify::active", lambda r, _p, path=f["path"]: self.share(path, r.get_active()))
            self.group.add(row)
            self.rows.append(row)

    def share(self, path, on):
        self.window.call("ShareFolder", GLib.Variant("(sb)", (path, on)))

    def pick(self, _row):
        def picked(dialog, result):
            try:
                path = dialog.select_folder_finish(result).get_path()
            except GLib.Error:
                return  # cancelled
            if path:
                self.window.call("ShareFolder", GLib.Variant("(sb)", (path, True)), self.refresh)
        Gtk.FileDialog(title="A folder the phone may open").select_folder(self.window, None, picked)


def main():
    app = Adw.Application(application_id="org.clipshot.Inbox")

    def activate(app):
        if not app.get_active_window():
            css = Gtk.CssProvider()
            css.load_from_string(CSS)
            Gtk.StyleContext.add_provider_for_display(Gdk.Display.get_default(), css,
                                                      Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
            Window(app)
        app.get_active_window().present()

    app.connect("activate", activate)
    app.run(None)


if __name__ == "__main__":
    main()
