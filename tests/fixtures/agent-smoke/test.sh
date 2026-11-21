#!/bin/sh
set -eu
OUTPUT="$(sh ./greet.sh)"
if [ "$OUTPUT" = "Hello, Antigravity" ]; then
  echo "SMOKE_PASS"
  exit 0
fi
echo "SMOKE_FAIL: expected 'Hello, Antigravity', got '$OUTPUT'" >&2
exit 1
