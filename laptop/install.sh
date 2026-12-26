#!/bin/bash
# Installs the ClipShot laptop side for this user only. No sudo needed.
#   ./install.sh             install or update
#   ./install.sh uninstall   remove it (your screenshots and received files are kept)
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
app=~/.local/share/clipshot
ext=~/.local/share/gnome-shell/extensions/clipshot@local
unit=~/.config/systemd/user/clipshot.service
bin=~/.local/bin/clipshot
desktop=~/.local/share/applications/org.clipshot.Inbox.desktop
icons=~/.local/share/icons/hicolor
icon=$icons/scalable/apps/org.clipshot.Inbox.svg
menu="$HOME/.local/share/nautilus/scripts/Send to phone"
parts=(clipshot.py share.py bridges.py screen.py inbox.py phone.py folders.py words.py pictures.py)

if [ "${1:-}" = uninstall ]; then
  systemctl --user disable --now clipshot.service 2>/dev/null || true
  /usr/bin/python3 "$here/setup_gnome.py" remove
  rm -f "$unit" "$bin" "$desktop" "$icon" "$menu" "${parts[@]/#/$app/}" "$ext/metadata.json" "$ext/extension.js"
  rm -f ~/.config/clipshot/{cert.pem,key.pem,device.key,pair.json,paired,phone.addresses,settings.json,relay.json,screen.token}
  rm -f ~/.config/clipshot/{arrivals.json,todo.json,folders.json,texts.db}
  rm -rf "$app/__pycache__" ~/.cache/clipshot
  rmdir "$app" "$ext" ~/.config/clipshot 2>/dev/null || true
  systemctl --user daemon-reload
  echo "ClipShot removed."
  exit
fi

# Everything else comes with GNOME.
missing=()
need() { # package, python code that works when it is installed
  /usr/bin/python3 -c "$2" 2>/dev/null || missing+=("$1")
}
element() { # package, GStreamer elements of which one is enough
  /usr/bin/python3 -c '
import sys, gi
gi.require_version("Gst", "1.0")
from gi.repository import Gst
Gst.init(None)
sys.exit(not any(Gst.ElementFactory.find(n) for n in sys.argv[1:]))' "${@:2}" 2>/dev/null || missing+=("$1")
}
need gir1.2-adw-1 'import gi; gi.require_version("Gtk", "4.0"); gi.require_version("Adw", "1"); from gi.repository import Adw'
need gir1.2-gst-plugins-base-1.0 'import gi; gi.require_version("GstVideo", "1.0"); from gi.repository import GstVideo'
need python3-websockets 'import websockets.sync.client'
element gstreamer1.0-gtk4 gtk4paintablesink
element gstreamer1.0-libav avdec_h264
element gstreamer1.0-plugins-ugly x264enc openh264enc
element gstreamer1.0-pipewire pipewiresrc
command -v openssl >/dev/null || missing+=(openssl)
if [ ${#missing[@]} -gt 0 ]; then
  echo "Some packages are missing (names for Ubuntu and Debian). Install them, then run this again:"
  echo "  sudo apt install ${missing[*]}"
  exit 1
fi

for part in "${parts[@]}"; do install -Dm644 "$here/$part" "$app/$part"; done
chmod 755 "$app/clipshot.py"
cmp -s "$here/extension/extension.js" "$ext/extension.js" && same=1 || same=
install -Dm644 -t "$ext" "$here/extension/metadata.json" "$here/extension/extension.js"
install -Dm644 "$here/org.clipshot.Inbox.svg" "$icon"
touch "$icons" # tells the desktop that there is something new
mkdir -p "$(dirname "$bin")" "$(dirname "$unit")" "$(dirname "$desktop")" "$(dirname "$menu")"
ln -sfn "$app/clipshot.py" "$bin"

cat >"$desktop" <<END
[Desktop Entry]
Type=Application
Name=ClipShot
Comment=Screenshots, files and text from your phone
Exec="$bin" inbox
Icon=org.clipshot.Inbox
Categories=Utility;
StartupNotify=true
END

# In Files: right-click > Scripts > Send to phone
cat >"$menu" <<END
#!/bin/bash
mapfile -t files < <(printf '%s' "\$NAUTILUS_SCRIPT_SELECTED_FILE_PATHS")
[ \${#files[@]} -gt 0 ] && exec "$bin" send "\${files[@]}"
END
chmod 755 "$menu"

cat >"$unit" <<END
[Unit]
Description=ClipShot: clipboard, files and screen shared with your phone
PartOf=graphical-session.target
After=graphical-session.target

[Service]
ExecStart=/usr/bin/python3 $app/clipshot.py serve
Restart=on-failure
RestartSec=3

[Install]
WantedBy=graphical-session.target
END

/usr/bin/python3 "$here/setup_gnome.py" add "$bin"
systemctl --user daemon-reload
systemctl --user enable clipshot.service
systemctl --user restart clipshot.service
echo "ClipShot installed. Super+Shift+V shows what your phone sent."
command -v tesseract >/dev/null || echo "To search the text in screenshots too: sudo apt install tesseract-ocr, then log out and in."
# GNOME reads an extension only once, when you log in.
[ -n "$same" ] && gnome-extensions info clipshot@local 2>/dev/null | grep -q 'ACTIVE\|ENABLED' \
  || echo "Log out and back in once, so that the new part in the top bar is loaded."
