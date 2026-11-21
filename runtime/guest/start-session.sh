#!/usr/bin/env sh
set -eu

: "${HOME:?HOME is required}"
: "${ANTIGRAVITY_PROJECTS:?ANTIGRAVITY_PROJECTS is required}"
: "${ANTIGRAVITY_CLIENT_COMMAND:?ANTIGRAVITY_CLIENT_COMMAND is required}"

mkdir -p "$HOME" "$ANTIGRAVITY_PROJECTS" /tmp
export LANG="${LANG:-C.UTF-8}"
export LANGUAGE="${LANGUAGE:-en}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/runtime-$(id -u)}"
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"

exec "$ANTIGRAVITY_CLIENT_COMMAND" "$@"
