#!/usr/bin/env sh
set -eu

: "${HOME:?HOME is required}"
: "${ANTIGRAVITY_PROJECTS:?ANTIGRAVITY_PROJECTS is required}"

printf '%s\n' "probe: shell=$(/bin/sh -c 'printf ready')"
printf '%s\n' "probe: uid=$(id -u 2>/dev/null || printf unknown)"
printf '%s\n' "probe: home=$HOME"
printf '%s\n' "probe: projects=$ANTIGRAVITY_PROJECTS"

test -d "$HOME"
test -d "$ANTIGRAVITY_PROJECTS"
test -d /tmp
test -w /tmp

if [ -d /dev/shm ]; then
    test -w /dev/shm
    printf '%s\n' "probe: dev-shm=available"
else
    printf '%s\n' "probe: dev-shm=missing"
fi

printf '%s\n' "probe: filesystem=ok"
