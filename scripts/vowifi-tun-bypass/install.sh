#!/system/bin/sh
# Installs vowifi_tun_bypass.sh as a KernelSU/Magisk boot service and starts it now.
set -e
SRC="${1:-/sdcard/vowifi_tun_bypass.sh}"
DST=/data/adb/service.d/vowifi_tun_bypass.sh
mkdir -p /data/adb/service.d
cp "$SRC" "$DST"
chmod 755 "$DST"
pkill -f "vowifi_tun_bypass.sh daemon" 2>/dev/null || true
sleep 1
rm -f /data/local/tmp/vowifi_tun_bypass.pid
nohup "$DST" daemon >/dev/null 2>&1 &
sleep 2
"$DST" status
