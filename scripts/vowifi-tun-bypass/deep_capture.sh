#!/system/bin/sh
# One-shot deep capture around a single VoWiFi IKE attempt (no filtering out unknown culprits).
# Produces /sdcard/vowifi_deep_capture.tar.gz containing:
#   01_static.txt            - script status, all processes+UIDs, all packages+UIDs, ip addr/rule/route,
#                              iptables-save/ip6tables-save, VPN/WiFi NetworkAgentInfo, xfrm before
#   02_ike_dns_any.log       - tcpdump on ANY interface (IKE 500/4500, ESP, DNS 53, ICMP/ICMPv6)
#   03_tun0_tail.log         - last 1500 packets seen on tun0 around the IKE attempt
#   04_logcat_all.txt        - UNFILTERED last 8000 lines of ALL logcat buffers (main/system/radio/events/crash)
#   05_dmesg.txt             - last 400 kernel log lines
#   06_after.txt             - xfrm/stat/telephony state right after the attempt
#
# Usage: sh deep_capture.sh [wait_seconds]   (default 960s = 16 min)

WAIT_SEC="${1:-960}"
WORKDIR=/data/local/tmp/vowifi_deep_capture
OUT=/sdcard/vowifi_deep_capture.tar.gz
IP=/system/bin/ip; [ -x "$IP" ] || IP=ip

find_tcpdump() {
  for p in "$(command -v tcpdump 2>/dev/null)" /system/bin/tcpdump /system/xbin/tcpdump /vendor/bin/tcpdump /data/local/tmp/tcpdump /data/adb/ksu/bin/tcpdump; do
    [ -n "$p" ] && [ -x "$p" ] && { echo "$p"; return; }
  done
  echo ""
}
TCPDUMP=$(find_tcpdump)

rm -rf "$WORKDIR"
mkdir -p "$WORKDIR"

echo "[1/4] Collecting static state (rules, routes, iptables, packages, UIDs, VPN)..."
{
  echo "=== DATE ==="; date
  echo "=== KERNEL / BUILD ==="; uname -a; getprop ro.build.fingerprint
  echo "=== SCRIPT STATUS ==="
  /data/adb/service.d/vowifi_tun_bypass.sh status 2>&1 || true
  echo "=== IP ADDR ==="
  $IP addr 2>&1
  echo "=== IP -4 RULE ==="
  $IP -4 rule show 2>&1
  echo "=== IP -6 RULE ==="
  $IP -6 rule show 2>&1
  echo "=== IP -4 ROUTE TABLE ALL ==="
  $IP -4 route show table all 2>&1
  echo "=== IP -6 ROUTE TABLE ALL ==="
  $IP -6 route show table all 2>&1
  echo "=== IPTABLES-SAVE ==="
  iptables-save 2>&1 || true
  echo "=== IP6TABLES-SAVE ==="
  ip6tables-save 2>&1 || true
  echo "=== XFRM BEFORE ==="
  $IP xfrm state 2>&1
  $IP xfrm policy 2>&1
  awk '$2!=0' /proc/net/xfrm_stat 2>&1
  echo "=== CONNECTIVITY NETWORK AGENTS ==="
  dumpsys connectivity 2>&1 | awk '/Active default network:/,/^$/ {print} /NetworkAgentInfo\{/ {print}'
  echo "=== PROCESSES (UID/PID/USER/NAME/ARGS) ==="
  ps -A -o uid,pid,ppid,user,name,args 2>&1
  echo "=== PACKAGES WITH UIDS ==="
  pm list packages -U 2>&1
} > "$WORKDIR/01_static.txt" 2>&1

PIDS=""
cleanup_bg() {
  for p in $PIDS; do kill "$p" 2>/dev/null || true; done
  wait 2>/dev/null || true
}
trap cleanup_bg EXIT INT TERM

if [ -n "$TCPDUMP" ]; then
  echo "[2/4] Starting background packet capture (tcpdump=$TCPDUMP)..."
  "$TCPDUMP" -i any -nn -tt -l -s 160 'udp port 500 or udp port 4500 or esp or udp port 53 or tcp port 53 or icmp or icmp6' \
    > "$WORKDIR/02_ike_dns_any.log" 2>&1 &
  PIDS="$PIDS $!"

  if $IP link show tun0 >/dev/null 2>&1; then
    "$TCPDUMP" -i tun0 -nn -tt -l -s 128 > "$WORKDIR/03_tun0_raw.log" 2>&1 &
    PIDS="$PIDS $!"
  fi

  echo "[3/4] Waiting up to ${WAIT_SEC}s for next IKE packet on wlan0 (UDP 500/4500)..."
  echo "      (Modem retries every 10-15 min; leave terminal open until it triggers.)"
  if command -v timeout >/dev/null 2>&1; then
    timeout "$WAIT_SEC" "$TCPDUMP" -i wlan0 -c 1 -nn -tt 'udp port 500 or udp port 4500' > "$WORKDIR/trigger.txt" 2>&1 || true
  else
    "$TCPDUMP" -i wlan0 -c 1 -nn -tt 'udp port 500 or udp port 4500' > "$WORKDIR/trigger.txt" 2>&1 || true
  fi
  echo "      Trigger finished at $(date '+%H:%M:%S'): $(tail -n 2 "$WORKDIR/trigger.txt" | tr '\n' ' ')"
  sleep 5
  cleanup_bg
  PIDS=""

  if [ -f "$WORKDIR/03_tun0_raw.log" ]; then
    tail -n 1500 "$WORKDIR/03_tun0_raw.log" > "$WORKDIR/03_tun0_tail.log"
    rm -f "$WORKDIR/03_tun0_raw.log"
  fi
  if [ -f "$WORKDIR/02_ike_dns_any.log" ]; then
    tail -n 2000 "$WORKDIR/02_ike_dns_any.log" > "$WORKDIR/02_ike_dns_any.tmp"
    mv "$WORKDIR/02_ike_dns_any.tmp" "$WORKDIR/02_ike_dns_any.log"
  fi
else
  echo "[2/4] tcpdump not found; skipping packet wait and capturing current logs..."
fi

echo "[4/4] Capturing UNFILTERED logcat (all buffers, last 8000 lines), dmesg, and post-state..."
logcat -b all -d -t 8000 > "$WORKDIR/04_logcat_all.txt" 2>&1 || true
dmesg | tail -n 400 > "$WORKDIR/05_dmesg.txt" 2>&1 || true
{
  echo "=== DATE ==="; date
  echo "=== TRIGGER ==="; cat "$WORKDIR/trigger.txt" 2>/dev/null || true
  echo "=== XFRM AFTER ==="
  $IP xfrm state 2>&1
  $IP xfrm policy 2>&1
  awk '$2!=0' /proc/net/xfrm_stat 2>&1
  echo "=== TELEPHONY IMS/DATA ==="
  dumpsys telephony.registry 2>&1 | grep -iE 'ims|iwlan|mDataConnectionState|PreciseDataConnectionState' | head -n 80
  echo "=== SOCKETS (500/4500/ESP/RAW) ==="
  ss -tunawp 2>&1 | grep -E '500|4500|esp|raw|netmgr|iwlan|ims|cne|ipacm' || true
} > "$WORKDIR/06_after.txt" 2>&1

tar -czf "$OUT" -C "$WORKDIR" . 2>/dev/null || tar -cf "${OUT%.gz}" -C "$WORKDIR" .
rm -rf "$WORKDIR"
ls -lh "$OUT" "${OUT%.gz}" 2>/dev/null
echo "DONE: $OUT"
