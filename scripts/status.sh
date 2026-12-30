#!/bin/sh
# VoiceBox — quick status of the two services (C++ server + Android TTS bridge).
set -u
CONF="${VOICEBOX_CONFIG:-/opt/voicebox-server/voicebox.conf}"
PORT=$(sed -n 's/^[[:space:]]*VOICEBOX_PORT[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$CONF" 2>/dev/null | tail -1)
[ -n "$PORT" ] || PORT=8687
LOG="${VOICEBOX_LOG:-}"
if [ -z "$LOG" ]; then
  if [ -f /var/log/supervisor/voicebox-server.log ]; then LOG=/var/log/supervisor/voicebox-server.log; else LOG=/tmp/voicebox-server.log; fi
fi

code() { curl -s -m 2 -o /dev/null -w "%{http_code}" "http://127.0.0.1:$1/health" 2>/dev/null || true; }

managed=0
if command -v supervisorctl >/dev/null 2>&1 && supervisorctl pid >/dev/null 2>&1; then
  rc=0
  supervisorctl status voicebox-server >/dev/null 2>&1 || rc=$?
  if [ "$rc" -ne 4 ]; then
    managed=1
    supervisorctl status voicebox-server 2>&1 || true
    pid=$(supervisorctl pid voicebox-server 2>/dev/null || true)
    if [ -n "$pid" ] && [ "$pid" != "0" ]; then
      taskset -pc "$pid" 2>/dev/null || true
    fi
  fi
fi

printf "C++ server  :%s  /health -> %s\n" "$PORT" "$(code "$PORT")"
printf "Android app :8686 /health -> %s\n" "$(code 8686)"
if [ "$managed" -eq 0 ]; then
  printf "server process: "; pgrep -af "^/opt/bionic/linker64 /opt/voicebox-server/voicebox-server" | head -1 || echo "(not running, not supervised)"
fi
echo "--- last server log ---"
tail -6 "$LOG" 2>/dev/null || true
