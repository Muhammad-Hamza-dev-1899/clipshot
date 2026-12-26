#!/bin/bash
# Tests the phone's networking code against the real laptop service. The three routes (directly, through a relay,
# over Bluetooth with a pretend adapter) run at the same time, each with its own service, folders, ports and
# message bus. Your running ClipShot isn't touched.
# "vanished" is about a laptop that is suddenly gone, "knock" about one that is back or forgets the phone, "link" about
# opening and closing the Bluetooth link.
# "more" is the laptop's folders and ringing the phone.
#   ./run.sh [wifi|relay|bluetooth|vanished|knock|link|wifi-more|relay-more|bluetooth-more]
set -euo pipefail
cd "$(dirname "$0")"
root=$(cd .. && pwd)
java=$root/.tools/jdk/bin

if [ -z "${IN_TEST_BUS:-}" ]; then
  if [ ! -e "$root/relay/node_modules/ws" ]; then
    if [ -d /usr/share/nodejs/ws ]; then
      mkdir -p "$root/relay/node_modules" && ln -sfn /usr/share/nodejs/ws "$root/relay/node_modules/ws"
    else
      (cd "$root/relay" && npm install)
    fi
  fi
  work=$(mktemp -d)
  trap 'rm -rf "$work"' EXIT
  "$java/javac" -d "$work/classes" ./*.java \
    "$root"/android/src/org/clipshot/{Link,Tunnel,TempFiles,Waiting,Pace,Codes,Chooser,Retry,Advice,State,Moves,Knock}.java
  declare -A pids
  start() { # name, command: runs it next to the others, output in a file
    local name=$1
    shift
    { SECONDS=0; "$@" && echo "     $name: $SECONDS s"; } >"$work/$name.log" 2>&1 &
    pids[$name]=$!
  }
  if [ -z "${1:-}" ]; then
    start files "$java/java" -cp "$work/classes" org.clipshot.TempFilesTest "$work"
    start waiting "$java/java" -cp "$work/classes" org.clipshot.WaitingTest "$work"
    start pace "$java/java" -cp "$work/classes" org.clipshot.PaceTest
    start routes "$java/java" -cp "$work/classes" org.clipshot.ChooserTest
    start moves "$java/java" -cp "$work/classes" org.clipshot.MovesTest
    start laptop env PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 -W ignore test_parts.py -q
    start phone env PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 -W ignore test_about.py -q
  fi
  n=0
  for route in ${1:-wifi relay bluetooth vanished knock link wifi-more relay-more bluetooth-more}; do
    n=$((n + 1))
    mkdir -m 700 "$work/$route"
    start "$route" env IN_TEST_BUS=1 BASE=$((${PORTS:-18700} + n * 10)) XDG_RUNTIME_DIR="$work/$route" \
      CLASSES="$work/classes" GIO_USE_VFS=local timeout 90 dbus-run-session -- "$PWD/run.sh" "$route"
  done
  status=0
  for name in "${!pids[@]}"; do
    wait "${pids[$name]}" || { status=1; echo "FAILED: $name"; }
    grep -v '^dbus-daemon' "$work/$name.log" || true
  done
  exit $status
fi

tmp=$XDG_RUNTIME_DIR
jobs=()
trap 'kill "${jobs[@]}" 2>/dev/null || true' EXIT
export CLIPSHOT_PORT=$BASE CLIPSHOT_CONFIG=$tmp/config CLIPSHOT_PICTURES=$tmp/pics CLIPSHOT_FILES=$tmp/files
export CLIPSHOT_KNOCK_PORT=$((BASE + 3)) CLIPSHOT_CACHE=$tmp/cache DBUS_SYSTEM_BUS_ADDRESS=$DBUS_SESSION_BUS_ADDRESS # desk.py plays BlueZ there
export PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
export CLIPSHOT_TEST_SCREEN="videotestsrc is-live=true pattern=ball ! video/x-raw,width=1280,height=720,framerate=30/1"
relay=ws://127.0.0.1:$((BASE + 1))
HOST=127.0.0.1 PORT=$((BASE + 1)) node "$root/relay/server.mjs" >"$tmp/relay.log" 2>&1 & jobs+=($!)
/usr/bin/python3 -W ignore desk.py "$tmp/clipboard" $((BASE + 2)) & jobs+=($!)
mkdir -p "$CLIPSHOT_CONFIG"
/usr/bin/python3 -W ignore -c "
import sys; sys.path.insert(0, '$root/laptop')
from pathlib import Path; from bridges import Relay
Relay.save(Path('$CLIPSHOT_CONFIG'), '$relay')"
echo '["127.0.0.1"]' >"$CLIPSHOT_CONFIG/phone.addresses" # where the phone was last, for "knocks" in LinkTest
/usr/bin/python3 -W ignore "$root/laptop/clipshot.py" serve >"$tmp/service.log" 2>&1 & jobs+=($!)
for _ in $(seq 100); do ss -ltn | grep -q ":$CLIPSHOT_PORT " && break; sleep 0.1; done
/usr/bin/python3 "$root/laptop/clipshot.py" pair >"$tmp/pair.txt" & jobs+=($!)
for _ in $(seq 100); do
  code=$(grep -oE '[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}' "$tmp/pair.txt" || true)
  [ -n "$code" ] && break
  sleep 0.1
done
/usr/bin/python3 - "$tmp/phone.jpg" <<'P'
import sys
import gi
gi.require_version("GdkPixbuf", "2.0")
from gi.repository import GdkPixbuf
image = GdkPixbuf.Pixbuf.new(GdkPixbuf.Colorspace.RGB, False, 8, 720, 1600)
image.fill(0x2456c7ff)
image.savev(sys.argv[1], "jpeg", [], [])
P
status=0
"$java/java" -Dclipshot.port="$CLIPSHOT_PORT" -cp "$CLASSES" org.clipshot.LinkTest \
  "$code" "$tmp" "$relay" $((BASE + 2)) "$1" || status=$?
if [ "$status" != 0 ]; then echo "--- service log"; cat "$tmp/service.log" "$tmp/relay.log"; fi
exit "$status"
