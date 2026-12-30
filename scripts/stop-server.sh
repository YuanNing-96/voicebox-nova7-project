#!/bin/sh
# VoiceBox — stop the C++ server.
# If the program is managed by the system supervisor, stop it with supervisorctl
# (otherwise supervisor's autorestart would immediately bring it back).
set -u
CONF="${VOICEBOX_CONFIG:-/opt/voicebox-server/voicebox.conf}"
BIN="${VOICEBOX_BIN:-/opt/voicebox-server/voicebox-server}"

PORT=$(sed -n 's/^[[:space:]]*VOICEBOX_PORT[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$CONF" 2>/dev/null | tail -1)
[ -n "$PORT" ] || PORT=8687

managed=0
if command -v supervisorctl >/dev/null 2>&1 && supervisorctl pid >/dev/null 2>&1; then
  rc=0
  supervisorctl status voicebox-server >/dev/null 2>&1 || rc=$?
  if [ "$rc" -ne 4 ]; then
    managed=1
    if [ "$rc" -eq 0 ]; then
      supervisorctl stop voicebox-server
    else
      echo "voicebox-server not running (supervisor-managed)"
    fi
  fi
fi

if [ "$managed" -eq 0 ]; then
  if pkill -f "^/opt/bionic/linker64 ${BIN} ${PORT}\$" 2>/dev/null; then
    echo "voicebox-server stopped"
  else
    echo "voicebox-server not running"
  fi
fi
