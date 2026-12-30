#!/bin/sh
# VoiceBox — force-stop the Android VoiceBox app (the watchdog will restart it
# within ~5s, so stop the C++ server first if you want it to stay down).
set -u
A=/proc/1/root
LD_LIBRARY_PATH=/opt/bionic:$A/system/lib64:$A/vendor/lib64 \
  /opt/bionic/linker64 $A/system/bin/cmd activity force-stop com.voicebox.app >/dev/null 2>&1 || true
echo "voicebox app force-stopped"
