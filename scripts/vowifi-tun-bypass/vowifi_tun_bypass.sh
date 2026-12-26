#!/system/bin/sh
# VoWiFi: keep IKE/ESP of root/system UIDs out of AdGuard's tun0 -- without hardcoding any IPs.
#
# Android routes every socket of UIDs 0-999 (except 1000/1001) into the VPN table via rules like
#   13000: from all fwmark 0x0/0x20000 iif lo uidrange 0-999 lookup tun0
# We add a rule with a *lower* priority number (checked earlier) that sends only IKE/NAT-T/ESP traffic
# of those UIDs to the real default network table (wlan0 / rmnet_data0 ...). The table name is
# detected at runtime, so it survives network changes. Nothing else leaves the VPN.
#
# Usage:  vowifi_tun_bypass.sh daemon | apply | remove | status | diag
PREF=12500
UIDS="${VOWIFI_UIDS:-0-999}"
LOG=/data/local/tmp/vowifi_tun_bypass.log
INTERVAL="${VOWIFI_INTERVAL:-15}"
IP=/system/bin/ip; [ -x "$IP" ] || IP=ip

log() { echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"; [ -f "$LOG" ] && [ "$(wc -c < "$LOG")" -gt 262144 ] && tail -n 300 "$LOG" > "$LOG.tmp" && mv "$LOG.tmp" "$LOG"; }

# Table of the real (non-VPN) default network: mark 0x20000 = "protectedFromVpn", skips VPN rules.
real_table() {
  fam="$1"; probe=1.1.1.1; [ "$fam" = "-6" ] && probe=2606:4700:4700::1111
  out=$($IP $fam route get "$probe" mark 0x20000 2>/dev/null | head -n 1)
  t=$(echo "$out" | sed -n 's/.* table \([^ ]*\).*/\1/p')
  [ -z "$t" ] && t=$(echo "$out" | sed -n 's/.* dev \([^ ]*\).*/\1/p')
  case "$t" in ""|tun*|dummy*|local_network|local) echo "" ;; *) echo "$t" ;; esac
}

flush() { while $IP "$1" rule del pref $PREF 2>/dev/null; do :; done; }

add_rules() { # $1 family flag, $2 table
  f="$1"; t="$2"
  $IP $f rule add pref $PREF uidrange "$UIDS" ipproto udp dport 500  lookup "$t" 2>/dev/null &&
  $IP $f rule add pref $PREF uidrange "$UIDS" ipproto udp dport 4500 lookup "$t" 2>/dev/null &&
  $IP $f rule add pref $PREF uidrange "$UIDS" ipproto esp            lookup "$t" 2>/dev/null
}

apply_family() { # $1 = -4 | -6
  f="$1"; t=$(real_table "$f")
  [ -z "$t" ] && return 0
  cur=$($IP $f rule show 2>/dev/null | awk -v p="$PREF:" '$1 == p { for (i = 1; i <= NF; i++) if ($i == "lookup" && i < NF) print $(i+1) }' | sort -u)
  n=$($IP $f rule show 2>/dev/null | awk -v p="$PREF:" '$1 == p { c++ } END { print c+0 }')
  if [ "$n" = "3" ] && [ "$cur" = "$t" ]; then return 0; fi
  flush "$f"
  if add_rules "$f" "$t"; then
    log "applied $f uids=$UIDS table=$t"
  else
    flush "$f"
    log "FAILED $f: this 'ip' lacks ipproto/dport rule support (need iproute2 + kernel>=4.17)"
  fi
}

apply() { apply_family -4; apply_family -6; }
remove() { flush -4; flush -6; log "removed"; }

status() {
  for f in -4 -6; do echo "== ip $f rule (pref $PREF) =="; $IP $f rule show | grep "^$PREF:" || echo "(none)"; done
  echo "== real table v4: $(real_table -4)  v6: $(real_table -6)"
  echo "== log tail =="; tail -n 15 "$LOG" 2>/dev/null
}

diag() { # one-shot snapshot for the moment when VoWiFi is DOWN (and AdGuard is ON)
  O=/sdcard/vowifi_diag.txt
  {
    echo "### date"; date
    echo "### ip rule (4/6) without per-app uid ranges"
    $IP -4 rule show | grep -vE 'uidrange 10[0-9]{3}|uidrange 20[0-9]{3}'
    $IP -6 rule show | grep -vE 'uidrange 10[0-9]{3}|uidrange 20[0-9]{3}'
    echo "### route get ePDG-like probe for uid 0 / 1001 / marked"
    EP=$(grep -hoE '213\.87\.[0-9]+\.[0-9]+' /sdcard/vowifi_tcpdump.log 2>/dev/null | tail -n 1); [ -z "$EP" ] && EP=213.87.142.77
    echo "ePDG=$EP"
    for u in 0 1001 10116; do $IP route get "$EP" uid $u; done
    $IP route get "$EP" mark 0x20000
    echo "### xfrm state / policy / stat"
    $IP xfrm state; $IP xfrm policy; awk '$2!=0' /proc/net/xfrm_stat
    echo "### VPN summary (tun0 routes omitted)"
    dumpsys connectivity | grep -E 'VpnTransportInfo|VPN CONNECTED' | sed 's/Routes: \[.*\]}}/Routes: [...]}}/' | cut -c1-900
    echo "### logcat (iwlan/cne/xfrm/netmgr/epdg/ipsec/vpn)"
    logcat -b all -d | grep -iE 'iwlan|qcne|cneJni|xfrm|ipsec|netmgr|ipacm|epdg|handover|vpn' | tail -n 150
    echo "### tcpdump tail"
    tail -n 40 /sdcard/vowifi_tcpdump.log 2>/dev/null
  } > "$O" 2>&1
  echo "Saved: $O"
}

PIDFILE=/data/local/tmp/vowifi_tun_bypass.pid

start_daemon() {
  if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE" 2>/dev/null)" 2>/dev/null; then
    exit 0
  fi
  echo $$ > "$PIDFILE"
  trap 'rm -f "$PIDFILE"' EXIT INT TERM
  log "daemon start uids=$UIDS interval=${INTERVAL}s"
  while true; do apply; sleep "$INTERVAL"; done
}

case "$1" in
  "")     # Called with no args by KernelSU/Magisk service.d at boot; detach so boot is not blocked.
          nohup "$0" daemon >/dev/null 2>&1 & ;;
  daemon) start_daemon ;;
  apply)  apply; status ;;
  remove) remove; status ;;
  status) status ;;
  diag)   diag ;;
  *) echo "usage: $0 [daemon|apply|remove|status|diag]"; exit 1 ;;
esac
