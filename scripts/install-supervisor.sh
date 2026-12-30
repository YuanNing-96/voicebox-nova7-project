#!/bin/sh
# VoiceBox — install the system-supervisor program.
# Idempotent. Run as root inside the device's Arch chroot.
#
# The system default supervisor must be running and include
# /etc/supervisor.d/*.ini (see config/voicebox-supervisor.ini).
# The Android app (:8686) is not a supervisor program; the C++ watchdog starts it.

set -eu

HERE=$(cd "$(dirname "$0")/.." && pwd)
SUP_DIR="${VOICEBOX_SUPERVISOR_DIR:-/etc/supervisor.d}"
INI="$SUP_DIR/voicebox.ini"

[ -d "$SUP_DIR" ] || { echo "missing supervisor dir: $SUP_DIR" >&2; exit 1; }
[ -x /usr/bin/taskset ] || echo "warning: /usr/bin/taskset not found; edit the command in $INI" >&2

install -m 644 "$HERE/config/voicebox-supervisor.ini" "$INI"
echo "installed $INI"

if supervisorctl pid >/dev/null 2>&1; then
  supervisorctl reread
  supervisorctl update voicebox-server
else
  echo "supervisor is not running; after starting it run:" >&2
  echo "  supervisorctl reread && supervisorctl update voicebox-server" >&2
fi
