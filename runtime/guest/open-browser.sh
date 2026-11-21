#!/bin/sh
set -eu

if [ "$#" -lt 1 ] || [ -z "${1:-}" ]; then
  exit 1
fi

URL="$1"
case "$URL" in
  https://*|http://127.0.0.1/*|http://127.0.0.1:*|http://localhost/*|http://localhost:*)
    ;;
  *)
    echo "browser-bridge: rejected unsupported url scheme" >&2
    exit 1
    ;;
esac

BRIDGE_DIR="${ANTIGRAVITY_BROWSER_BRIDGE_DIR:-/tmp/browser-bridge}"
mkdir -p "$BRIDGE_DIR"
TMP_FILE="$BRIDGE_DIR/open-url.req.$$"
printf '%s\n' "$URL" > "$TMP_FILE"
mv "$TMP_FILE" "$BRIDGE_DIR/open-url.req"
