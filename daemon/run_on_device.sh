#!/usr/bin/env bash
# Push aaa-daemon, config.json and the images it names to the phone, and run it with app_process.
#
#   ./run_on_device.sh                 build, push, run in this terminal (Ctrl-C stops it on the phone too)
#   ./run_on_device.sh --detach        run untethered under nohup; unplugging the cable leaves it running
#   ./run_on_device.sh --stop          stop it
#   ./run_on_device.sh --restart       stop, then start detached again without pushing anything
#   ./run_on_device.sh --status        is it running, its web toggle URL, and the last log lines
#   ./run_on_device.sh --log           follow the log
#   ./run_on_device.sh --push-config   push config.json and images only; a running daemon reloads them
#   ./run_on_device.sh --push-update-token [FILE]   send the shared update token (default daemon/.update-token) to the phone; prints only a fingerprint
#   ./run_on_device.sh --probe         capture for 3 seconds, print the size and fps, tap nothing
#   ./run_on_device.sh --probe-keys    8 s: press Volume Down on the phone, see what getevent reports (3x fires the toggle)
#
# Options: --mode buttons   --config ../apps/demo/config.json   --dry-run (log taps, do not tap)
#          --no-volume-toggle   do not listen for Volume Down x3 (or "volumeToggle": false in config.json)
#          --port N   web toggle on the phone's 127.0.0.1:N (default 8765 or config "port"; 0 = off)
#          (the web toggle: http://127.0.0.1:PORT/ , reach it from the Mac with: adb forward tcp:PORT tcp:PORT)
#          self-update: add "updateUrl": "http://MAC-ADDRESS:8800" to config.json, push the token, run ./serve_update.sh on the Mac,
#          then press Update on the web toggle page (see README, "Updating without a cable")
#          -s SERIAL (e.g. -s 192.168.1.50:5555 over Wi-Fi ADB)   --no-build
set -eo pipefail
cd "$(dirname "$0")"
ADB=adb
command -v adb >/dev/null 2>&1 || ADB="$HOME/Library/Android/sdk/platform-tools/adb"
DIR=/data/local/tmp/aaa
CONFIG=../apps/demo/config.json
MODE=buttons; ACTION=run; EXTRA=""; SERIAL=""; BUILD=1; TOKEN_FILE=.update-token

# Optional local defaults, not committed: daemon/.local.env may set CONFIG= and MODE= (one KEY=VALUE per line).
# Command-line --config and --mode still win.
if [ -f .local.env ]; then
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in
      ""|\#*) ;;
      CONFIG=*) CONFIG="${line#CONFIG=}"; CONFIG="${CONFIG%\"}"; CONFIG="${CONFIG#\"}" ;;
      MODE=*) MODE="${line#MODE=}"; MODE="${MODE%\"}"; MODE="${MODE#\"}" ;;
    esac
  done < .local.env
fi

while [ $# -gt 0 ]; do
  case "$1" in
    --mode) MODE="$2"; shift 2 ;;
    --config) CONFIG="$2"; shift 2 ;;
    -s|--serial) SERIAL="-s $2"; shift 2 ;;
    --detach|-d) ACTION=detach; shift ;;
    --stop) ACTION=stop; shift ;;
    --restart) ACTION=restart; shift ;;
    --status) ACTION=status; shift ;;
    --log) ACTION=log; shift ;;
    --push-config) ACTION=config; shift ;;
    --push-update-token) ACTION=pushtoken; shift; if [ -n "$1" ] && [ "${1#-}" = "$1" ]; then TOKEN_FILE="$1"; shift; fi ;;
    --probe) ACTION=probe; shift ;;
    --probe-keys) ACTION=probekeys; shift ;;
    --no-volume-toggle) EXTRA="$EXTRA --no-volume-toggle"; shift ;;
    --dry-run) EXTRA="$EXTRA --dry-run"; shift ;;
    --port) EXTRA="$EXTRA --port $2"; shift 2 ;;
    --no-build) BUILD=0; shift ;;
    -h|--help) sed -n '2,/^set -e/p' "$0" | grep '^#'; exit 0 ;;
    *) echo "Unknown option $1 (see --help)" >&2; exit 2 ;;
  esac
done

A() { $ADB $SERIAL "$@"; }
CMD="CLASSPATH=$DIR/aaa-daemon.jar app_process / --nice-name=aaa-daemon com.aaa.daemon.Main --config $DIR/config.json --mode $MODE --pid $DIR/daemon.pid$EXTRA"

push_config() {
  local base img
  base=$(cd "$(dirname "$CONFIG")" && pwd)
  A shell mkdir -p $DIR
  # Images first, so a running daemon that sees the new config finds them.
  for img in $(grep -oE '"[^"]+\.png"' "$CONFIG" | tr -d '"' | sort -u); do
    if [ -f "$base/$img" ]; then
      A shell mkdir -p "$DIR/$(dirname "$img")"
      A push "$base/$img" "$DIR/$img" >/dev/null
    else
      echo "warning: $img is named in the config but is not in $base" >&2
    fi
  done
  A push "$CONFIG" $DIR/config.json >/dev/null
  echo "pushed $CONFIG and its images to $DIR"
}

push_all() {
  if [ "$BUILD" = 1 ] || [ ! -f build/aaa-daemon.jar ]; then ./build.sh --no-test; fi
  A shell mkdir -p $DIR
  A push build/aaa-daemon.jar $DIR/aaa-daemon.jar >/dev/null
  push_config
}

push_token() {
  [ -s "$TOKEN_FILE" ] || { echo "no token at $TOKEN_FILE: run ./serve_update.sh once to make one" >&2; exit 1; }
  A shell mkdir -p $DIR
  A push "$TOKEN_FILE" $DIR/update-token >/dev/null
  A shell chmod 600 $DIR/update-token
  echo "pushed the update token to $DIR/update-token (fingerprint $(tr -d '\n' < "$TOKEN_FILE" | shasum -a 256 | cut -c1-8); serve_update.sh prints the same)"
}

stop() {
  A shell "pid=\$(pidof aaa-daemon); if [ -n \"\$pid\" ]; then kill \$pid; echo \"stopped \$pid\"; else echo 'not running'; fi; rm -f $DIR/daemon.pid"
}

start_detached() {
  A shell "cd $DIR && setsid nohup sh -c '$CMD' > $DIR/daemon.log 2>&1 < /dev/null &"
  sleep 2
  status
}

status() {
  local out url port
  out=$(A shell "pid=\$(pidof aaa-daemon); if [ -n \"\$pid\" ]; then echo \"running, pid \$pid\"; else echo 'not running'; fi; grep -a 'aaa-daemon: version' $DIR/daemon.log 2>/dev/null | tail -n 1 | sed 's/^[0-9:]* aaa-daemon: //'; [ -f $DIR/update-result ] && echo \"last update: \$(cat $DIR/update-result)\"; grep -a 'control:' $DIR/daemon.log 2>/dev/null | tail -n 1; echo '--- log'; tail -n 8 $DIR/daemon.log 2>/dev/null")
  echo "$out" | grep -v '^control:' | sed 's/^--- log$/log:/'
  url=$(echo "$out" | grep -a 'control: http' | grep -o 'http://127.0.0.1:[0-9]*/' | head -1)
  if [ -n "$url" ]; then
    port=$(echo "$url" | sed 's|.*:\([0-9]*\)/|\1|')
    echo "web toggle (on the phone): $url"
    echo "  from the Mac: adb forward tcp:$port tcp:$port   then open $url"
  fi
}

case "$ACTION" in
  stop) stop ;;
  status) status ;;
  log) A shell tail -n 40 -f $DIR/daemon.log ;;
  config) push_config ;;
  pushtoken) push_token ;;
  restart) stop; start_detached ;;
  detach) push_all; stop >/dev/null; start_detached ;;
  probekeys)
    if [ "$BUILD" = 1 ] || [ ! -f build/aaa-daemon.jar ]; then ./build.sh --no-test; fi
    A shell mkdir -p $DIR
    A push build/aaa-daemon.jar $DIR/aaa-daemon.jar >/dev/null
    echo "Press Volume Down on the phone now (3 times quickly to see the toggle fire)..."
    A shell "CLASSPATH=$DIR/aaa-daemon.jar app_process / --nice-name=aaa-daemon com.aaa.daemon.Main --probe-keys"
    ;;
  probe) push_all; stop >/dev/null; A shell "CLASSPATH=$DIR/aaa-daemon.jar app_process / --nice-name=aaa-daemon com.aaa.daemon.Main --probe" ;;
  run)
    push_all
    stop >/dev/null
    trap 'echo; stop' INT TERM
    A shell "$CMD" || true
    ;;
esac
