#!/system/bin/sh
# VoWiFi / system TUN bypass: directly synced with AdGuardSplitProxy's 3-way Settings toggle
# ("Обход TUN AdGuard (ядро / VoWiFi)"):
#   - off        : remove all bypass rules (ip rule pref 12500 + mangle VOWIFI_BYPASS)
#   - telephony  : UID 0-999 IKE/NAT-T/ESP (UDP 500/4500, ESP) -> MARK 0x20000 (protectedFromVpn)
#                  via iptables/ip6tables mangle OUTPUT (works on Android where `ip` lacks ipproto/dport)
#   - all_system : ALL traffic of UID 0-999 -> real default network table via ip rule pref 12500
#
# No hardcoded IPs. Mode is read from AdGuardSplitProxy's SharedPreferences XML (including
# LSPosed's /data/misc/*/prefs/... path for MODE_WORLD_READABLE).
#
# Env overrides: VOWIFI_MODE=off|telephony|all_system  VOWIFI_UIDS=0-999  VOWIFI_INTERVAL=5
# Usage: vowifi_tun_bypass.sh [daemon|apply|remove|status|diag]
PREF=12500
CHAIN=VOWIFI_BYPASS
UIDS="${VOWIFI_UIDS:-0-999}"
LOG=/data/local/tmp/vowifi_tun_bypass.log
PIDFILE=/data/local/tmp/vowifi_tun_bypass.pid
INTERVAL="${VOWIFI_INTERVAL:-5}"
IP=/system/bin/ip; [ -x "$IP" ] || IP=ip
IPT=/system/bin/iptables; [ -x "$IPT" ] || IPT=iptables
IP6T=/system/bin/ip6tables; [ -x "$IP6T" ] || IP6T=ip6tables
LAST_ERR=""

log() {
  echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
  if [ -f "$LOG" ] && [ "$(wc -c < "$LOG")" -gt 262144 ]; then
    tail -n 300 "$LOG" > "$LOG.tmp" && mv "$LOG.tmp" "$LOG"
  fi
}

log_err_once() {
  if [ "$1" != "$LAST_ERR" ]; then
    LAST_ERR="$1"
    log "$1"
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
  for f in \
    /data/misc/*/prefs/ru.evilraider.adguardsplit/split_proxy_prefs.xml \
    /data/user/0/ru.evilraider.adguardsplit/shared_prefs/split_proxy_prefs.xml \
    /data/data/ru.evilraider.adguardsplit/shared_prefs/split_proxy_prefs.xml; do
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

flush_ip_rule() { while $IP "$1" rule del pref $PREF 2>/dev/null; do :; done; }

remove_mangle_for() { # $1 = iptables | ip6tables
  tool="$1"
  while $tool -w -t mangle -D OUTPUT -j "$CHAIN" 2>/dev/null; do :; done
  $tool -w -t mangle -F "$CHAIN" 2>/dev/null || true
  $tool -w -t mangle -X "$CHAIN" 2>/dev/null || true
}

apply_mangle_telephony() { # $1 = iptables | ip6tables
  tool="$1"
  cur=$($tool -w -t mangle -S "$CHAIN" 2>/dev/null)
  if [ -n "$cur" ] && [ "$(echo "$cur" | grep -c '0x20000')" = "3" ] && \
     $tool -w -t mangle -C OUTPUT -j "$CHAIN" 2>/dev/null; then
    return 0
  fi
  remove_mangle_for "$tool"
  if $tool -w -t mangle -N "$CHAIN" 2>/dev/null && \
     $tool -w -t mangle -A "$CHAIN" -m owner --uid-owner "$UIDS" -p udp --dport 500  -j MARK --or-mark 0x20000 2>/dev/null && \
     $tool -w -t mangle -A "$CHAIN" -m owner --uid-owner "$UIDS" -p udp --dport 4500 -j MARK --or-mark 0x20000 2>/dev/null && \
     $tool -w -t mangle -A "$CHAIN" -m owner --uid-owner "$UIDS" -p esp              -j MARK --or-mark 0x20000 2>/dev/null && \
     $tool -w -t mangle -I OUTPUT 1 -j "$CHAIN" 2>/dev/null; then
    LAST_ERR=""
    log "applied $tool mangle/$CHAIN mode=telephony uids=$UIDS (UDP 500/4500, ESP -> mark 0x20000)"
    return 0
  else
    remove_mangle_for "$tool"
    log_err_once "FAILED $tool mangle/$CHAIN mode=telephony"
    return 1
  fi
}

apply_ip_rule_all() { # $1 = -4 | -6
  f="$1"; t=$(real_table "$f")
  [ -z "$t" ] && return 0
  rules=$($IP $f rule show 2>/dev/null | awk -v p="$PREF:" '$1 == p')
  n=$(echo "$rules" | awk 'NF { c++ } END { print c+0 }')
  cur=$(echo "$rules" | awk '{ for (i = 1; i <= NF; i++) if ($i == "lookup" && i < NF) print $(i+1) }' | sort -u)
  if [ "$n" = "1" ] && [ "$cur" = "$t" ]; then return 0; fi
  flush_ip_rule "$f"
  if $IP $f rule add pref $PREF uidrange "$UIDS" lookup "$t" 2>/dev/null; then
    LAST_ERR=""
    log "applied $f mode=all_system uids=$UIDS table=$t"
  else
    flush_ip_rule "$f"
    log_err_once "FAILED $f mode=all_system uids=$UIDS table=$t"
  fi
}

apply() {
  mode=$(read_mode)
  case "$mode" in
    off)
      n4=$($IP -4 rule show 2>/dev/null | awk -v p="$PREF:" '$1 == p { c++ } END { print c+0 }')
      n6=$($IP -6 rule show 2>/dev/null | awk -v p="$PREF:" '$1 == p { c++ } END { print c+0 }')
      has_m=0
      $IPT -w -t mangle -S "$CHAIN" >/dev/null 2>&1 && has_m=1
      $IP6T -w -t mangle -S "$CHAIN" >/dev/null 2>&1 && has_m=1
      if [ "$n4" != "0" ] || [ "$n6" != "0" ] || [ "$has_m" = "1" ]; then
        flush_ip_rule -4; flush_ip_rule -6
        remove_mangle_for "$IPT"; remove_mangle_for "$IP6T"
        LAST_ERR=""
        log "off: removed all bypass rules"
      fi
      ;;
    telephony)
      flush_ip_rule -4; flush_ip_rule -6
      apply_mangle_telephony "$IPT"
      apply_mangle_telephony "$IP6T"
      ;;
    all_system)
      remove_mangle_for "$IPT"; remove_mangle_for "$IP6T"
      apply_ip_rule_all -4
      apply_ip_rule_all -6
      ;;
  esac
}

remove() {
  flush_ip_rule -4; flush_ip_rule -6
  remove_mangle_for "$IPT"; remove_mangle_for "$IP6T"
  log "removed"
}

status() {
  echo "== mode: $(read_mode_with_source) =="
  for f in -4 -6; do
    echo "== ip $f rule (pref $PREF) =="
    $IP $f rule show | grep "^$PREF:" || echo "(none)"
  done
  for tool in "$IPT" "$IP6T"; do
    echo "== $(basename "$tool") -t mangle -S $CHAIN =="
    $tool -w -t mangle -S "$CHAIN" 2>/dev/null || echo "(none)"
  done
  echo "== real table v4: $(real_table -4)  v6: $(real_table -6) =="
  echo "== log tail =="; tail -n 15 "$LOG" 2>/dev/null
}

diag() { # optional one-shot snapshot if VoWiFi ever drops again
  O=/sdcard/vowifi_diag.txt
  {
    echo "### date"; date
    echo "### mode"; read_mode_with_source
    echo "### mangle $CHAIN"
    $IPT -w -t mangle -nvL "$CHAIN" 2>/dev/null || echo "(none v4)"
    $IP6T -w -t mangle -nvL "$CHAIN" 2>/dev/null || echo "(none v6)"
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
