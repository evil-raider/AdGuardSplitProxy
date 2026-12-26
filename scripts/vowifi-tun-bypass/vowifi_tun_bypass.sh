#!/system/bin/sh
# VoWiFi / system TUN bypass: directly synced with AdGuardSplitProxy's 3-way Settings toggle
# ("Обход TUN AdGuard (ядро / VoWiFi)"):
#   - off        : remove all pref 12500 rules
#   - telephony  : UID 0-999 IKE/NAT-T/ESP (UDP 500/4500, ESP) -> real default network table
#   - all_system : ALL traffic of UID 0-999 (no port filter) -> real default network table
#
# No hardcoded IPs. The active table name (wlan0 / rmnet_data0 ...) is detected at runtime via
# mark 0x20000 ("protectedFromVpn"). Mode is read from AdGuardSplitProxy's SharedPreferences XML.
#
# Env overrides: VOWIFI_MODE=off|telephony|all_system  VOWIFI_UIDS=0-999  VOWIFI_INTERVAL=5
# Usage: vowifi_tun_bypass.sh [daemon|apply|remove|status|diag]
PREF=12500
UIDS="${VOWIFI_UIDS:-0-999}"
LOG=/data/local/tmp/vowifi_tun_bypass.log
PIDFILE=/data/local/tmp/vowifi_tun_bypass.pid
INTERVAL="${VOWIFI_INTERVAL:-5}"
IP=/system/bin/ip; [ -x "$IP" ] || IP=ip

PREFS_CANDIDATES="
/data/user/0/ru.evilraider.adguardsplit/shared_prefs/split_proxy_prefs.xml
/data/data/ru.evilraider.adguardsplit/shared_prefs/split_proxy_prefs.xml
"

log() {
  echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
  if [ -f "$LOG" ] && [ "$(wc -c < "$LOG")" -gt 262144 ]; then
    tail -n 300 "$LOG" > "$LOG.tmp" && mv "$LOG.tmp" "$LOG"
  fi
}

# Echoes "<mode> <source>" where mode is off | telephony | all_system.
read_mode_with_source() {
  if [ -n "$VOWIFI_MODE" ]; then
    case "$VOWIFI_MODE" in
      off|none|disabled|false) echo "off env" ;;
      all_system|all|system|root) echo "all_system env" ;;
      *) echo "telephony env" ;;
    esac
    return
  fi
  for f in $PREFS_CANDIDATES; do
    [ -r "$f" ] || continue
    decoded=$(tr -d '\n' < "$f" 2>/dev/null | sed 's/&quot;/"/g')
    m=$(echo "$decoded" | sed -nE 's/.*"tunBypassMode"[[:space:]]*:[[:space:]]*"(off|telephony|all_system)".*/\1/p' | head -n 1)
    if [ -n "$m" ]; then
      echo "$m $f"
      return
    fi
    b=$(echo "$decoded" | sed -nE 's/.*"tunBypassTelephony"[[:space:]]*:[[:space:]]*(true|false).*/\1/p' | head -n 1)
    case "$b" in
      false) echo "off $f (legacy)"; return ;;
      true)  echo "telephony $f (legacy)"; return ;;
    esac
  done
  echo "telephony default"
}

read_mode() { read_mode_with_source | awk '{print $1}'; }

# Table of the real (non-VPN) default network: mark 0x20000 skips VPN rules.
real_table() {
  fam="$1"; probe=1.1.1.1; [ "$fam" = "-6" ] && probe=2606:4700:4700::1111
  out=$($IP $fam route get "$probe" mark 0x20000 2>/dev/null | head -n 1)
  t=$(echo "$out" | sed -n 's/.* table \([^ ]*\).*/\1/p')
  [ -z "$t" ] && t=$(echo "$out" | sed -n 's/.* dev \([^ ]*\).*/\1/p')
  case "$t" in ""|tun*|dummy*|local_network|local) echo "" ;; *) echo "$t" ;; esac
}

flush() { while $IP "$1" rule del pref $PREF 2>/dev/null; do :; done; }

add_rules_telephony() { # $1 family flag, $2 table
  f="$1"; t="$2"
  $IP $f rule add pref $PREF uidrange "$UIDS" ipproto udp dport 500  lookup "$t" 2>/dev/null &&
  $IP $f rule add pref $PREF uidrange "$UIDS" ipproto udp dport 4500 lookup "$t" 2>/dev/null &&
  $IP $f rule add pref $PREF uidrange "$UIDS" ipproto esp            lookup "$t" 2>/dev/null
}

add_rules_all() { # $1 family flag, $2 table
  $IP "$1" rule add pref $PREF uidrange "$UIDS" lookup "$2" 2>/dev/null
}

apply_family() { # $1 = -4 | -6, $2 = mode
  f="$1"; mode="$2"
  if [ "$mode" = "off" ]; then
    n=$($IP $f rule show 2>/dev/null | awk -v p="$PREF:" '$1 == p { c++ } END { print c+0 }')
    if [ "$n" != "0" ]; then
      flush "$f"
      log "off: removed $f pref=$PREF rules"
    fi
    return 0
  fi

  t=$(real_table "$f")
  [ -z "$t" ] && return 0

  rules=$($IP $f rule show 2>/dev/null | awk -v p="$PREF:" '$1 == p')
  n=$(echo "$rules" | awk 'NF { c++ } END { print c+0 }')
  cur=$(echo "$rules" | awk '{ for (i = 1; i <= NF; i++) if ($i == "lookup" && i < NF) print $(i+1) }' | sort -u)
  has_proto=$(echo "$rules" | grep -c 'ipproto' || true)

  if [ "$mode" = "telephony" ]; then
    if [ "$n" = "3" ] && [ "$cur" = "$t" ] && [ "$has_proto" = "3" ]; then return 0; fi
    flush "$f"
    if add_rules_telephony "$f" "$t"; then
      log "applied $f mode=telephony uids=$UIDS table=$t"
    else
      flush "$f"
      log "FAILED $f mode=telephony: 'ip' lacks ipproto/dport support; switch app toggle to 'Вся система'"
    fi
  else
    if [ "$n" = "1" ] && [ "$cur" = "$t" ] && [ "$has_proto" = "0" ]; then return 0; fi
    flush "$f"
    if add_rules_all "$f" "$t"; then
      log "applied $f mode=all_system uids=$UIDS table=$t"
    else
      flush "$f"
      log "FAILED $f mode=all_system uids=$UIDS table=$t"
    fi
  fi
}

apply() {
  mode=$(read_mode)
  apply_family -4 "$mode"
  apply_family -6 "$mode"
}

remove() { flush -4; flush -6; log "removed"; }

status() {
  echo "== mode: $(read_mode_with_source) =="
  for f in -4 -6; do
    echo "== ip $f rule (pref $PREF) =="
    $IP $f rule show | grep "^$PREF:" || echo "(none)"
  done
  echo "== real table v4: $(real_table -4)  v6: $(real_table -6) =="
  echo "== log tail =="; tail -n 15 "$LOG" 2>/dev/null
}

diag() { # optional one-shot snapshot if VoWiFi ever drops again
  O=/sdcard/vowifi_diag.txt
  {
    echo "### date"; date
    echo "### mode"; read_mode_with_source
    echo "### ip rule (4/6) without per-app uid ranges"
    $IP -4 rule show | grep -vE 'uidrange 10[0-9]{3}|uidrange 20[0-9]{3}'
    $IP -6 rule show | grep -vE 'uidrange 10[0-9]{3}|uidrange 20[0-9]{3}'
    echo "### route get ePDG probe for uid 0 / 1001 / 10116 / marked"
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

start_daemon() {
  if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE" 2>/dev/null)" 2>/dev/null; then
    exit 0
  fi
  echo $$ > "$PIDFILE"
  trap 'rm -f "$PIDFILE"' EXIT INT TERM
  log "daemon start uids=$UIDS interval=${INTERVAL}s mode=$(read_mode)"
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
