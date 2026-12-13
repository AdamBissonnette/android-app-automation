#!/usr/bin/env bash
# Serve the daemon jar to the phone's Update button.
#   ./serve_update.sh                      build if needed, then serve build/aaa-daemon.jar on port 8800
#   ./serve_update.sh --port 9000          another port
#   ./serve_update.sh --no-build           serve the jar as it is
#   ./serve_update.sh --config FILE        also offer FILE as the phone's config.json (it must contain the phone's updateUrl)
#   ./serve_update.sh --jar FILE --version V   serve a specific jar instead of build/aaa-daemon.jar
#   ./serve_update.sh --bind ADDR          listen on one address only (default 0.0.0.0, every interface)
#   ./serve_update.sh --token-file FILE    shared token (default daemon/.update-token, made on first run, never printed)
# The phone needs "updateUrl": "http://<this Mac's address>:8800" in its config.json and the token
# (./run_on_device.sh --push-update-token). Press Ctrl-C to stop.
set -e
cd "$(dirname "$0")"
BUILD=1; ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --no-build) BUILD=0; shift ;;
    --jar) ARGS+=("$1" "$2"); BUILD=0; shift 2 ;;
    -h|--help) sed -n '2,/^set -e/p' "$0" | grep '^#'; exit 0 ;;
    *) ARGS+=("$1"); shift ;;
  esac
done

if [ "$BUILD" = 1 ]; then
  if [ ! -f build/aaa-daemon.jar ] || [ -n "$(find src build.sh -newer build/aaa-daemon.jar \( -name '*.java' -o -name build.sh \) 2>/dev/null | head -1)" ]; then
    echo "building..." >&2
    ./build.sh --no-test >&2
  fi
fi

echo "this Mac's addresses (use one as updateUrl, e.g. http://ADDRESS:8800):" >&2
ifconfig 2>/dev/null | awk '/inet / && $2 != "127.0.0.1" {print "  " $2}' >&2 || true

exec python3 tools/update_server.py "${ARGS[@]}"
