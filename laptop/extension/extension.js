import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import GObject from 'gi://GObject';
import Meta from 'gi://Meta';
import St from 'gi://St';
import Clutter from 'gi://Clutter';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as PanelMenu from 'resource:///org/gnome/shell/ui/panelMenu.js';
import * as PopupMenu from 'resource:///org/gnome/shell/ui/popupMenu.js';
import {QuickMenuToggle, SystemIndicator} from 'resource:///org/gnome/shell/ui/quickSettings.js';
import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';

const NAME = 'org.clipshot.Clipboard';
const PATH = '/org/clipshot/Clipboard';
const IFACE = `<node><interface name="${NAME}">
  <method name="SetImage"><arg type="s" direction="in" name="path"/></method>
  <method name="SetText"><arg type="s" direction="in" name="text"/></method>
</interface></node>`;
const SERVICE = 'org.clipshot.Service';
const SERVICE_PATH = '/org/clipshot/Service';
const CLIPBOARD = St.ClipboardType.CLIPBOARD;

function callService(method, args, done = null) {
    Gio.DBus.session.call(SERVICE, SERVICE_PATH, SERVICE, method, args, null,
        Gio.DBusCallFlags.NO_AUTO_START, 5000, null, (bus, result) => {
            let answer = null;
            try {
                answer = bus.call_finish(result).recursiveUnpack();
            } catch (e) {
                // the service is not running
            }
            done?.(answer);
        });
}

function askToRing(on) {
    callService('Ask', new GLib.Variant('(su)', [on ? 'ring' : 'hush', 0]));
}

// Only in the top bar while the phone is being rung, so that stopping it is one click away wherever you are.
const RingButton = GObject.registerClass(
class RingButton extends PanelMenu.Button {
    _init() {
        super._init(0.5, 'ClipShot: ringing', true);
        this.set({reactive: false, can_focus: false, track_hover: false}); // the button inside is all there is
        this.label = new St.Label({y_align: Clutter.ActorAlign.CENTER});
        const inside = new St.BoxLayout({style: 'spacing: 6px;'});
        inside.add_child(new St.Icon({icon_name: 'audio-volume-high-symbolic', style_class: 'system-status-icon'}));
        inside.add_child(this.label);
        this.button = new St.Button({child: inside, can_focus: true, style: 'padding: 0 6px;'});
        this.button.connect('clicked', () => askToRing(false));
        this.add_child(this.button);
        this.show_ring({});
    }

    show_ring(ring) {
        this.visible = !!ring?.button;
        this.label.text = ring?.button ? {
            ringing: 'Phone is ringing · Stop',
            asked: 'Ringing phone… · Cancel',
        }[ring.state] ?? 'Stopping… · Try again' : '';
        this.button.accessible_name = this.label.text;
    }
});

const ShareToggle = GObject.registerClass(
class ShareToggle extends QuickMenuToggle {
    _init() {
        super._init({title: 'ClipShot', iconName: 'phone-symbolic', toggleMode: false});
        this.menu.setHeader('phone-symbolic', 'ClipShot', 'Shared clipboard with your phone');
        this._text = new PopupMenu.PopupSwitchMenuItem('Send copied text to phone', true);
        this._text.connect('toggled', (_item, on) => this._set('text', on));
        this.menu.addMenuItem(this._text);
        this._ringing = false;
        this._ring = this.menu.addAction('Ring my phone', () => askToRing(!this._ringing));
        this.menu.addAction('Open ClipShot', () => callService('Open', null));
        this.connect('clicked', () => this._set('sharing', !this.checked));
        this.refresh();
    }

    _set(name, on) {
        callService('Set', new GLib.Variant('(sb)', [name, on]), () => this.refresh());
    }

    refresh() {
        callService('GetState', null, state => {
            if (this._gone)
                return;
            const [sharing, text, phone] = state ?? [false, false, false];
            this.checked = sharing;
            this._text.setToggleState(text);
            if (!state)
                this.subtitle = 'Not running';
            else if (!sharing)
                this.subtitle = 'Paused';
            else if (this._paused)
                this.subtitle = 'Paused on the phone';
            else
                this.subtitle = phone ? this._power ?? 'Connected' : 'Phone away';
        });
    }

    /** {battery, charging, icon, power} as long as the phone is there, {ring} what is there to stop,
     *  {paused} on the phone, {no_ring} why it can't be rung. */
    about(phone) {
        this._power = phone.icon ? `${phone.battery}%${phone.charging ? ', charging' : ''}` : null;
        this._ringing = !!phone.ring?.state;
        this._paused = !!phone.paused;
        const why = phone.no_ring ?? 'not running';
        this._ring.label.text = this._ringing ? 'Stop ringing my phone' : why ? `Ring my phone (${why})` : 'Ring my phone';
        this._ring.setSensitive(this._ringing || !why);
        this.refresh();
    }

    destroy() {
        this._gone = true;
        super.destroy();
    }
});

// In the top bar: a phone, and how full its battery is. The bolt in the battery means that it is charging.
const PhoneIndicator = GObject.registerClass(
class PhoneIndicator extends SystemIndicator {
    _init(toggle, ringButton) {
        super._init();
        this._toggle = toggle;
        this._ringButton = ringButton;
        this._phone = this._addIndicator();
        this._phone.icon_name = 'phone-symbolic';
        this._battery = this._addIndicator();
        this._changed = Gio.DBus.session.signal_subscribe(SERVICE, SERVICE, 'PhoneChanged', SERVICE_PATH, null,
            Gio.DBusSignalFlags.NONE, () => this.refresh());
        // Also when the service starts or stops
        this._watch = Gio.bus_watch_name(Gio.BusType.SESSION, SERVICE, Gio.BusNameWatcherFlags.NONE,
            () => this.refresh(), () => this._show({}));
        this._show({});
    }

    refresh() {
        callService('Phone', null, answer => this._show(answer ? JSON.parse(answer[0]) : {}));
    }

    _show(phone) {
        if (this._gone)
            return;
        this._phone.visible = this._battery.visible = !!phone.icon;
        if (phone.icon) {
            this._battery.icon_name = phone.icon;
            this._battery.accessible_name = `Phone: ${phone.battery}%, ${phone.power}`;
        }
        this._toggle.about(phone);
        this._ringButton.show_ring(phone.ring);
    }

    destroy() {
        this._gone = true;
        Gio.DBus.session.signal_unsubscribe(this._changed);
        Gio.bus_unwatch_name(this._watch);
        super.destroy();
    }
});

// On Wayland only the shell may read or set the clipboard while another app has focus.
export default class ClipShotExtension extends Extension {
    enable() {
        this._object = Gio.DBusExportedObject.wrapJSObject(IFACE, this);
        this._object.export(Gio.DBus.session, PATH);
        this._owner = Gio.bus_own_name_on_connection(
            Gio.DBus.session, NAME, Gio.BusNameOwnerFlags.NONE, null, null);

        this._selection = global.display.get_selection();
        this._changed = this._selection.connect('owner-changed', (_s, type) => {
            if (type === Meta.SelectionType.SELECTION_CLIPBOARD && !this._setting)
                this._copiedHere();
        });

        this._toggle = new ShareToggle();
        this._ringButton = new RingButton();
        Main.panel.addToStatusArea(`${this.uuid}-ring`, this._ringButton, 0, 'right');
        this._indicator = new PhoneIndicator(this._toggle, this._ringButton);
        this._indicator.quickSettingsItems.push(this._toggle);
        const panel = Main.panel.statusArea.quickSettings;
        panel.addExternalIndicator(this._indicator);
        this._panelMenu = panel.menu;
        this._opened = this._panelMenu.connect('open-state-changed', (_m, open) => {
            if (open)
                this._toggle.refresh();
        });
    }

    disable() {
        this._cancelRead();
        this._selection.disconnect(this._changed);
        this._selection = null;
        this._panelMenu.disconnect(this._opened);
        this._panelMenu = null;
        this._indicator.destroy();
        this._indicator = null;
        this._toggle.destroy();
        this._toggle = null;
        this._ringButton.destroy();
        this._ringButton = null;
        Gio.bus_unown_name(this._owner);
        this._object.unexport();
        this._object = null;
    }

    // ---- laptop -> phone

    _cancelRead() {
        if (this._timer)
            GLib.source_remove(this._timer);
        this._timer = 0;
    }

    _copiedHere() {
        // Some apps set the clipboard several times for one copy; only the last one counts.
        this._cancelRead();
        this._timer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, 120, () => {
            this._timer = 0;
            this._read();
            return GLib.SOURCE_REMOVE;
        });
    }

    _read() {
        const clipboard = St.Clipboard.get_default();
        const types = clipboard.get_mimetypes(CLIPBOARD);
        // Password managers mark secrets with this. Never even read those.
        if (types.includes('x-kde-passwordManagerHint'))
            return;
        if (types.includes('x-special/gnome-copied-files'))
            return; // files copied in the file manager, not text
        if (types.some(t => t.startsWith('text/plain') || t === 'UTF8_STRING' || t === 'STRING')) {
            clipboard.get_text(CLIPBOARD, (_c, text) => {
                if (text)
                    callService('TextCopied', new GLib.Variant('(s)', [text]));
            });
        } else if (types.includes('image/png')) {
            clipboard.get_content(CLIPBOARD, 'image/png', (_c, bytes) => {
                if (bytes?.get_size()) {
                    callService('ImageCopied', GLib.Variant.new_tuple(
                        [GLib.Variant.new_from_bytes(new GLib.VariantType('ay'), bytes, true)]));
                }
            });
        }
    }

    // ---- phone -> laptop

    _setQuietly(set) {
        // Whatever comes from the phone must not be sent straight back to it.
        this._cancelRead();
        this._setting = true;
        try {
            set(St.Clipboard.get_default());
        } finally {
            this._setting = false;
        }
    }

    SetText(text) {
        this._setQuietly(clipboard => clipboard.set_text(CLIPBOARD, text));
    }

    SetImageAsync([path], invocation) {
        Gio.File.new_for_path(path).load_contents_async(null, (file, result) => {
            try {
                const [, contents] = file.load_contents_finish(result);
                this._setQuietly(clipboard =>
                    clipboard.set_content(CLIPBOARD, 'image/png', new GLib.Bytes(contents)));
                invocation.return_value(null);
            } catch (e) {
                invocation.return_dbus_error(`${NAME}.Error`, e.message);
            }
        });
    }
}
