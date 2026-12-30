#!/bin/sh
# VoiceBox — start the Android VoiceBox app foreground service (system-TTS bridge,
# loopback :8686). Usually not needed: the C++ server's watchdog starts it.
set -u
A=/proc/1/root

LD_LIBRARY_PATH=/opt/bionic:$A/system/lib64:$A/vendor/lib64 \
  /opt/bionic/linker64 $A/system/bin/cmd activity start-foreground-service --user 0 \
  -n com.voicebox.app/.VoiceBoxService >/dev/null 2>&1 || true

i=0
while [ $i -lt 40 ]; do
  if curl -fsS -m 1 http://127.0.0.1:8686/health >/dev/null 2>&1; then
    echo "voicebox app up (127.0.0.1:8686)"
    exit 0
  fi
  sleep 0.5
  i=$((i + 1))
done

echo "voicebox app failed to start" >&2
exit 1
