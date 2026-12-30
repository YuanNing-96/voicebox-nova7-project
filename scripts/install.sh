#!/bin/sh
# VoiceBox — install / upgrade runtime files on the device (nova7) chroot.
# Run as root INSIDE the Arch chroot; /proc/1/root is the Android root.
set -eu

HERE=$(cd "$(dirname "$0")/.." && pwd)
A=/proc/1/root
APPF=$A/data/user/0/com.voicebox.app/files

# --- C++ server binary (+ default config on first install)
BIN="${VOICEBOX_SERVER_BIN:-}"
if [ -z "$BIN" ]; then
  for candidate in "$HERE/dist/voicebox-server" "$HERE/server/voicebox-server"; do
    if [ -f "$candidate" ]; then BIN="$candidate"; break; fi
  done
fi
if [ -z "$BIN" ]; then
  echo "ERROR: no voicebox-server binary. Download the Release asset into dist/ or build it with server/build.sh." >&2
  exit 1
fi

install -d /opt/voicebox-server
# write to a temp name + rename (safe while the old binary is still running)
install -m 755 "$BIN" /opt/voicebox-server/voicebox-server.new
mv -f /opt/voicebox-server/voicebox-server.new /opt/voicebox-server/voicebox-server
if [ ! -f /opt/voicebox-server/voicebox.conf ]; then
  install -m 644 "$HERE/config/voicebox.conf" /opt/voicebox-server/voicebox.conf
  echo "installed default /opt/voicebox-server/voicebox.conf (VOICEBOX_TOKEN=defaulttoken — change it before exposing the service)"
fi

# --- Android app token config (files/voicebox.conf)
mkdir -p "$APPF"
install -m 644 "$HERE/config/voicebox-app.conf" "$APPF/voicebox.conf"
APPUID=$(stat -c %u "$APPF")
chown "$APPUID:$APPUID" "$APPF/voicebox.conf"
python3 - "$APPF" <<'PY'
import os, sys
d = sys.argv[1]
p = os.path.join(d, "voicebox.conf")
try:
    os.setxattr(p, "security.selinux", os.getxattr(d, "security.selinux"))
except Exception as e:
    print("selinux label not set:", e)
PY

# --- APK (optional; skipped if no dist/*.apk)
APK=$(ls "$HERE"/dist/voicebox-*.apk 2>/dev/null | head -1 || true)
if [ -n "$APK" ]; then
  cp "$APK" "$A/data/local/tmp/voicebox.apk"
  if LD_LIBRARY_PATH=/opt/bionic:$A/system/lib64:$A/vendor/lib64 \
      /opt/bionic/linker64 $A/system/bin/cmd package install -r $A/data/local/tmp/voicebox.apk >/dev/null 2>&1; then
    echo "app installed"
  else
    echo "app install failed"
  fi
fi

echo "done. next: scripts/start-server.sh   (the server's watchdog starts the app when needed)"
