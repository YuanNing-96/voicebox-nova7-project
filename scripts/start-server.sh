#!/bin/sh
# VoiceBox — start the C++ server (single public entry, :8687 by default).
# Run as root inside the device (nova7) Arch chroot; /proc/1/root is the Android root.
#
# If the "voicebox-server" program is installed in the system supervisor (see
# scripts/install-supervisor.sh), delegate to supervisorctl so it stays the
# single owner of the process. Otherwise fall back to a manual start on CPU 4-6.
set -eu

CONF="${VOICEBOX_CONFIG:-/opt/voicebox-server/voicebox.conf}"
BIN="${VOICEBOX_BIN:-/opt/voicebox-server/voicebox-server}"
LOG="${VOICEBOX_LOG:-/tmp/voicebox-server.log}"
A=/proc/1/root

if [ ! -x "$BIN" ]; then echo "missing binary: $BIN" >&2; exit 1; fi
if [ ! -f "$CONF" ]; then echo "missing config: $CONF" >&2; exit 1; fi

PORT=$(sed -n 's/^[[:space:]]*VOICEBOX_PORT[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$CONF" | tail -1)
[ -n "$PORT" ] || PORT=8687

managed=0
if command -v supervisorctl >/dev/null 2>&1 && supervisorctl pid >/dev/null 2>&1; then
  rc=0
  supervisorctl status voicebox-server >/dev/null 2>&1 || rc=$?
  if [ "$rc" -ne 4 ]; then
    managed=1
    supervisorctl start voicebox-server >/dev/null 2>&1 || true
  fi
fi

if [ "$managed" -eq 0 ]; then
  # Manual fallback: stop an old instance (same binary + port), then start on 4-6.
  pkill -f "^/opt/bionic/linker64 ${BIN} ${PORT}\$" 2>/dev/null || true
  sleep 1

  cd "$(dirname "$BIN")"
  setsid env VOICEBOX_CONFIG="$CONF" \
    LD_LIBRARY_PATH=/opt/voicebox-server/lib:/opt/bionic:$A/system/lib64:$A/vendor/lib64 \
    taskset -c 4-6 /opt/bionic/linker64 "$BIN" "$PORT" </dev/null >"$LOG" 2>&1 &
fi

i=0
while [ $i -lt 40 ]; do
  if curl -fsS -m 1 "http://127.0.0.1:${PORT}/health" >/dev/null 2>&1; then
    echo "voicebox-server up on :${PORT}"
    exit 0
  fi
  sleep 0.5
  i=$((i + 1))
done

echo "voicebox-server failed to start; last log lines:" >&2
tail -5 "$LOG" >&2 || true
exit 1
