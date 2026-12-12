#!/system/bin/sh

MODDIR=""
for candidate in "${0%/*}/.." /data/adb/o13 /data/adb/modules/owly /data/adb/owly/radio; do
    [ -x "$candidate/owly" ] && [ -f "$candidate/bin/stack.sh" ] || continue
    MODDIR=$(CDPATH= cd -- "$candidate" && pwd)
    break
done
[ -n "$MODDIR" ] || MODDIR=$(CDPATH= cd -- "${0%/*}/.." && pwd)

S=/data/adb/owly
STATE=$S/stack
LOG=$STATE/watch.log
MARK=$STATE/watch-last
LOCK=$STATE/watch.pid
DAEMON_LOG=$S/daemon.log

MIN_GAP=45
POLL=2

# Rebuilds back off: 45 s after the first (as before), doubling to 6 minutes
# while they keep failing, and back to 45 s once the stack has stayed healthy
# for 5 minutes, so a broken radio is not reloaded over and over.
GAP_MIN=45
GAP_MAX=360
GAP_RESET=300
rebuilds=0
rebuild_gap() {
    g=$GAP_MIN; n=1
    while [ "$n" -lt "$rebuilds" ] && [ "$g" -lt "$GAP_MAX" ]; do g=$((g * 2)); n=$((n + 1)); done
    [ "$g" -gt "$GAP_MAX" ] && g=$GAP_MAX
    echo "$g"
}

RX_HOLD_MAX=180

REFRESH_AT=480

SESSION_GRACE_SKIPS=2

PROFILE_6=$MODDIR/profiles/6/owly
# Where a fast send left Wi-Fi: its 5 GHz frequency before it stepped aside.
WIFI5_FILE=$STATE/wifi-5g
STEP_BACK_FOR=90      # seconds after a fast send in which that is trusted
step_back_until=0

# Channel 149 (5 GHz) is fast but, beside Wi-Fi on another 5 GHz channel, makes
# the chip switch channels and slows Wi-Fi to a crawl. Channel 6 (2.4 GHz) leaves
# such Wi-Fi alone: the chip runs 2.4 and 5 GHz at once. AirDrop therefore never
# takes Wi-Fi's band away from it:
#   Wi-Fi on 149        -> 149 (one channel, nothing to switch)
#   Wi-Fi on other 5GHz -> 6
#   Wi-Fi on 2.4 GHz    -> 149 (other band, full speed)
#   Wi-Fi off           -> 149
# channel-pin (written by the app) overrides this with 6 or 149, for Macs whose
# AWDL can only listen on one channel. AWDL lives on 6, 44 and 149 only: the
# daemon has no frequency for anything else, so a stale "48" pin (from 1.0.26)
# is removed and the choice goes back to the rule above. With the
# "faster sends" option a send turns coexistence off for its duration, which
# moves it to 149 and pauses Wi-Fi until the send is over.
wifi_freq() { iw dev wlan0 link 2>/dev/null | awk '/^[[:space:]]*freq:/ { print int($2); exit }'; }
preferred_channel() {
    case "$(cat "$S/channel-pin" 2>/dev/null)" in
        6) [ -x "$PROFILE_6" ] && { echo 6; return; } ;;
        149) echo 149; return ;;
        48) rm -f "$S/channel-pin" ;;
    esac
    [ -x "$PROFILE_6" ] || { echo 149; return; }
    # Coexistence off: the app's "faster sends" option has Wi-Fi step aside for a
    # send (the daemon pauses it), so the send takes 149 at full speed.
    [ -f "$S/coex-on" ] || { echo 149; return; }
    frequency=$(wifi_freq)
    case "$frequency" in
        5[0-8][0-9][0-9]) echo "$frequency" > "$WIFI5_FILE" 2>/dev/null ;;
    esac
    case "$frequency" in
        5745) echo 149 ;;
        5[0-8][0-9][0-9]) echo 6 ;;
        2[0-9][0-9][0-9])
            # Just after a fast send Wi-Fi is about to be moved back to 5 GHz: keep it free.
            if step_back_due; then echo 6; else echo 149; fi ;;
        "")
            if [ "$(settings get global wifi_on 2>/dev/null)" = 1 ] && step_back_due; then
                # Wi-Fi is rejoining after a fast send: free 5 GHz for it first,
                # or it lands on 2.4 GHz and stays there.
                echo 6
            elif [ "$(settings get global wifi_on 2>/dev/null)" = 1 ]; then
                # Between networks or scanning: stay put rather than restart twice.
                echo "${CH:-149}"
            else
                echo 149
            fi
            ;;
        *) echo 149 ;;
    esac
}

# Right after a fast send, while Wi-Fi was on 5 GHz other than 149 before it.
step_back_due() {
    [ "$(date +%s)" -lt "$step_back_until" ] || return 1
    case "$(cat "$WIFI5_FILE" 2>/dev/null)" in
        5745|"") return 1 ;;
        5[0-8][0-9][0-9]) return 0 ;;
    esac
    return 1
}

# Leave the cgroups of whatever started us. Started from the app's root shell the
# watchdog and the daemon would otherwise be frozen, throttled (background CPU
# set) or killed together with the app.
for f in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs /dev/cg2_bpf/cgroup.procs     /dev/cpuset/cgroup.procs /dev/cpuctl/cgroup.procs /dev/stune/cgroup.procs /dev/blkio/cgroup.procs; do
    [ -w "$f" ] && echo $$ > "$f" 2>/dev/null
done
echo -1000 > /proc/$$/oom_score_adj 2>/dev/null

mkdir -p "$STATE"
log() { echo "$(date '+%H:%M:%S') $*" >> "$LOG"; }
now() { date +%s; }

SETMETHOD_FILE=$STATE/setmethod

# TCP over AWDL sees the radio leave the channel many times a second. With the
# defaults Linux treats those gaps as idle and drops back to slow start, and
# caches the low window of a bad send for the next one to the same address. Both
# are global settings, so they are applied only while AirDrop is on and the
# previous values are put back afterwards (and by remove.sh).
TCP_SAVED=$STATE/tcp-saved
TCP_KNOBS="tcp_slow_start_after_idle:0 tcp_no_metrics_save:1"
# Socket buffers, for the same reason: the window has to cover the radio's
# off-channel gaps or a send stalls on every one of them. Android caps the
# send buffer at 4 MB with a 16 KB start; 16 MB with a 512 KB start lets a
# send reach full speed in the first second (OPAirDrop does the same for its
# AWDL sends). Only ever raised, never lowered, and put back like the rest.
BUF_KNOBS="core/wmem_max:16777216 core/rmem_max:16777216 ipv4/tcp_wmem:524288,2097152,16777216 ipv4/tcp_rmem:524288,2097152,16777216"
tune_tcp() {
    for kv in $TCP_KNOBS; do
        k=${kv%%:*}; v=${kv#*:}; f=/proc/sys/net/ipv4/$k
        [ -w "$f" ] || continue
        grep -q "^$k " "$TCP_SAVED" 2>/dev/null || echo "$k $(cat "$f")" >> "$TCP_SAVED"
        echo "$v" > "$f" 2>/dev/null
    done
    for kv in $BUF_KNOBS; do
        k=${kv%%:*}; v=$(echo "${kv#*:}" | tr ',' ' '); f=/proc/sys/net/$k
        [ -w "$f" ] || continue
        cur=$(cat "$f" 2>/dev/null)
        # The largest figure decides: leave a system that already allows more alone.
        cur_max=${cur##*[!0-9]}; want_max=${v##* }
        [ -n "$cur_max" ] && [ "$cur_max" -ge "$want_max" ] 2>/dev/null && continue
        grep -q "^$k " "$TCP_SAVED" 2>/dev/null || echo "$k $cur" >> "$TCP_SAVED"
        echo "$v" > "$f" 2>/dev/null
    done
}
restore_tcp() {
    [ -f "$TCP_SAVED" ] || return 0
    while read -r k v; do
        [ -n "$v" ] || continue
        case "$k" in
            tcp_*) echo "$v" > "/proc/sys/net/ipv4/$k" 2>/dev/null ;;
            core/*|ipv4/tcp_*) echo "$v" > "/proc/sys/net/$k" 2>/dev/null ;;
        esac
    done < "$TCP_SAVED"
    rm -f "$TCP_SAVED"
}

set_state() {
    want=$1

    case "$(cat "$SETMETHOD_FILE" 2>/dev/null)" in
        direct)
            settings put system oshare_state "$want" 2>/dev/null
            [ "$(settings get system oshare_state 2>/dev/null)" = "$want" ] && return 0
            ;;
        su)
            /system/bin/su -c "settings put system oshare_state $want" >/dev/null 2>&1
            [ "$(settings get system oshare_state 2>/dev/null)" = "$want" ] && return 0
            ;;
    esac

    settings put system oshare_state "$want" 2>/dev/null
    if [ "$(settings get system oshare_state 2>/dev/null)" = "$want" ]; then
        echo direct > "$SETMETHOD_FILE" 2>/dev/null
        return 0
    fi

    /system/bin/su -c "settings put system oshare_state $want" >/dev/null 2>&1
    if [ "$(settings get system oshare_state 2>/dev/null)" = "$want" ]; then
        echo su > "$SETMETHOD_FILE" 2>/dev/null
        return 0
    fi

    log "could not write oshare_state=$want by any route"
    return 1
}

# The daemon appends to its log for ever and both watchers search it every few
# seconds; without a cap that search grows until it competes with transfers.
# The newest session lines are carried over because the loop below acts on them.
LOG_CAP=2097152
trim_logs() {
    size=0
    [ -f "$DAEMON_LOG" ] && size=$(wc -c < "$DAEMON_LOG")
    if [ "${size:-0}" -gt "$LOG_CAP" ]; then
        {
            grep -a -e 'session up as' -e 'session down' -e 'holding off: Wi-Fi was turned back on' "$DAEMON_LOG" | tail -n 6
            tail -n 1500 "$DAEMON_LOG"
        } > "$DAEMON_LOG.tmp" 2>/dev/null && cat "$DAEMON_LOG.tmp" > "$DAEMON_LOG"
        rm -f "$DAEMON_LOG.tmp"
        log "trimmed the daemon log (was $size bytes)"
    fi
    for f in "$LOG" "$STATE/radio.log" "$STATE/stack.log" "$S/stderr.log"; do
        [ -f "$f" ] || continue
        size=$(wc -c < "$f")
        if [ "${size:-0}" -gt 524288 ]; then
            tail -n 800 "$f" > "$f.tmp" 2>/dev/null && cat "$f.tmp" > "$f"
            rm -f "$f.tmp"
        fi
    done
}

SLEEP_FRAC=
if sleep 0.05 2>/dev/null; then SLEEP_FRAC=1; fi
files() { ls /sys/class/net 2>/dev/null | grep -E 'wonder0|awdl0|wondertap0' | tr '\n' ' '; }

wanted() {
    case "$(settings get system oshare_state 2>/dev/null)" in
        1) return 0 ;;
        *) return 1 ;;
    esac
}

if [ -f "$LOCK" ]; then
    other=$(cat "$LOCK" 2>/dev/null)
    if [ -n "$other" ] && [ "$other" != "$$" ] && kill -0 "$other" 2>/dev/null; then
        echo "$(date '+%H:%M:%S') another watchdog (pid $other) is already running; exiting" >> "$LOG"
        exit 0
    fi
fi
echo $$ > "$LOCK"
trap 'rm -f "$LOCK"' EXIT

KEEPER=$MODDIR/bin/osharekeep.sh

# The daemon's log only grows until trim_logs rewrites it. Searching all of it
# (up to 2 MB) several times every two seconds competes with transfers, so
# remember how far it has been read and look only at what was added. The scan
# starts 4 KiB before the old end so a line that was half written last time is
# read whole; for a "last such line" answer reading it twice changes nothing.
LOG_SEEN=0
LAST_SESSION=""
LAST_HOLD=""
scan_log() {
    size=$(stat -c %s "$DAEMON_LOG" 2>/dev/null)
    case "$size" in ''|*[!0-9]*) size=0 ;; esac
    if [ "$size" -lt "$LOG_SEEN" ]; then
        LOG_SEEN=0; LAST_SESSION=""; LAST_HOLD=""
    fi
    [ "$size" -gt "$LOG_SEEN" ] || return 0
    from=$((LOG_SEEN - 4096))
    [ "$from" -lt 0 ] && from=0
    found=$(tail -c +$((from + 1)) "$DAEMON_LOG" 2>/dev/null |
        grep -a -e 'session up as' -e 'session down' -e 'holding off: Wi-Fi was turned back on')
    LOG_SEEN=$size
    [ -n "$found" ] || return 0
    line=$(printf '%s\n' "$found" | grep -a -e 'session up as' -e 'session down' | tail -n 1)
    [ -n "$line" ] && LAST_SESSION=$line
    line=$(printf '%s\n' "$found" | grep -a -e 'session up as' -e 'holding off' | tail -n 1)
    [ -n "$line" ] && LAST_HOLD=$line
    return 0
}

session_count() {
    count=$(grep -ac 'session up as' "$DAEMON_LOG" 2>/dev/null)
    echo "${count:-0}"
}

nudge_session() {
    log "no session while AirDrop is wanted; cycling oshare_state to start one"
    set_state 0
    if [ -n "$SLEEP_FRAC" ]; then sleep 0.3; else sleep 1; fi
    tries=0
    while [ "$tries" -lt 4 ]; do
        set_state 1
        v=$(settings get system oshare_state 2>/dev/null)
        case "$v" in 1) return 0 ;; esac
        tries=$((tries + 1))
        log "oshare_state came back as '$v' after the nudge, not 1; retry $tries"
        sleep 1
    done
    log "could not put oshare_state back to 1 after the nudge; AirDrop stays off until the user turns it on"
    return 1
}

session_is_stale() { return 1; }

# Polled every half second where sleep takes fractions: the session usually comes
# up within a second or two of the daemon starting, and the old 2 s steps added
# up to that much again to every start.
wait_session() {
    i=0
    while [ "$i" -lt "$(($1 * 2))" ]; do
        if [ -n "$SLEEP_FRAC" ]; then sleep 0.5; i=$((i + 1)); else sleep 2; i=$((i + 4)); fi
        [ "$(session_count)" -gt "$2" ] && [ -e /sys/class/net/awdl0 ] && return 0
    done
    return 1
}

# The daemon reads its AirDrop name from global owly_d_name (see
# package-mt6991.py). The app keeps it set to the custom name or the device name;
# fill it in here when the app has never run.
NAME_KEY=owly_d_name
sync_name() {
    case "$(settings get global "$NAME_KEY" 2>/dev/null)" in
        ''|null) settings put global "$NAME_KEY" "$(settings get global device_name 2>/dev/null)" 2>/dev/null ;;
    esac
}

start_owly() {
    cd "$MODDIR" 2>/dev/null || return 1
    sync_name
    rmmod owly_coex 2>/dev/null
    daemon=$MODDIR/owly
    [ "$CH" = 6 ] && daemon=$PROFILE_6
    if command -v nice >/dev/null 2>&1; then
        setsid nice -n -5 "$daemon" android-daemon >> "$DAEMON_LOG" 2>&1 &
    else
        setsid "$daemon" android-daemon >> "$DAEMON_LOG" 2>&1 &
    fi
}

stop_owly() {
    pkill -x owly 2>/dev/null
    remaining=30
    while pidof owly >/dev/null 2>&1; do
        if [ "$remaining" -le 0 ]; then
            # A daemon stuck in bring-up ignores SIGTERM; left running it holds the
            # radio and every rebuild after it fails.
            [ -n "${killed_hard:-}" ] && { killed_hard=""; return 1; }
            log "owly ignored SIGTERM for 3 s; killing it"
            pkill -9 -x owly 2>/dev/null
            killed_hard=1
            remaining=20
        fi
        sleep 0.1
        remaining=$((remaining - 1))
    done
    killed_hard=""
}

airdrop_connection_open() {
    connections=$(ss -tn state established 2>/dev/null) || return 0
    printf '%s\n' "$connections" | grep -qE '%awdl0|:877[01]([[:space:]]|$)'
}

light_rebuild() {
    [ -e /sys/class/net/wondertap0 ] || { log "  light rebuild: no wondertap0"; return 1; }
    if [ ! -e /sys/class/net/wonder0 ]; then
        iw phy wonder interface add wonder0 type monitor 2>>"$LOG" || { log "  light rebuild: could not add wonder0"; return 1; }
    fi
    ip link set wonder0 up 2>>"$LOG" || { log "  light rebuild: wonder0 will not come up"; return 1; }
    iw dev wonder0 set channel "$CH" 2>>"$LOG" || { log "  light rebuild: channel $CH refused"; return 1; }
    tap=$(cat /sys/class/net/wondertap0/operstate 2>/dev/null)
    [ "$tap" = up ] || { log "  light rebuild: wondertap0 is $tap"; return 1; }
    [ "$(rx_nodrv)" = 0 ] || { log "  light rebuild: rx has no driver ($(rx_nodrv))"; return 1; }
}

# --- Giving 5 GHz back to Wi-Fi ----------------------------------------------
# Wi-Fi that (re)connects while AirDrop holds 149 finds the chip's 5 GHz side
# taken and joins the network on 2.4 GHz. The rule above then keeps AirDrop on
# 149 ("Wi-Fi on 2.4 -> 149"), and with a strong signal Android never moves
# Wi-Fi back, so it stays on slow 2.4 GHz for good. When the same network is
# heard on 5 GHz with a good signal, free 5 GHz (AirDrop to 6) and reconnect
# Wi-Fi once; it then picks 5 GHz and AirDrop settles beside it on 6.
RECLAIM_MARK=$STATE/reclaiming
RECLAIM_MIN_RSSI=-70
RECLAIM_AFTER=20      # seconds on 2.4 GHz before acting (not mid-connect)
reclaim_next=0
reclaim_fails=0
on24_since=""
wifi_ssid() {
    st=$(cmd wifi status 2>/dev/null)
    ssid=$(printf '%s\n' "$st" | sed -n 's/.*connected to "\(.*\)".*/\1/p' | head -n 1)
    [ -n "$ssid" ] || ssid=$(printf '%s\n' "$st" | sed -n 's/.*SSID: "\([^"]*\)".*/\1/p' | head -n 1)
    printf '%s' "$ssid"
}
# The strongest 5 GHz signal of network $1 in the latest scan, or nothing.
best_5g_rssi() {
    cmd wifi list-scan-results 2>/dev/null | awk -v s="$1" '
        $1 ~ /^[0-9a-fA-F:]+$/ && length($1) == 17 && index($0, s) {
            f = $2; gsub(/[^0-9]/, "", f); r = $3; gsub(/[^-0-9]/, "", r)
            if (f + 0 >= 5000 && f + 0 < 5900 && r != "" && (best == "" || r + 0 > best + 0)) best = r
        }
        END { if (best != "") print best }'
}
reclaim_due() {
    case "$(wifi_freq)" in
        2[0-9][0-9][0-9]) [ -n "$on24_since" ] || on24_since=$(now) ;;
        *) on24_since=""; return 1 ;;
    esac
    after=$RECLAIM_AFTER
    step_back_due && after=5   # just after a fast send: Wi-Fi was on 5 GHz a minute ago
    [ $(( $(now) - on24_since )) -ge "$after" ] || return 1
    [ "$(now)" -ge "$reclaim_next" ] || return 1
    # A 149 pin asks for 5 GHz on purpose; a fast send has Wi-Fi paused on purpose.
    [ "$(cat "$S/channel-pin" 2>/dev/null)" = 149 ] && return 1
    [ -f "$S/coex-on" ] || return 1
    [ -x "$PROFILE_6" ] || return 1
    airdrop_connection_open && return 1
    ssid=$(wifi_ssid)
    rssi=""
    [ -n "$ssid" ] && rssi=$(best_5g_rssi "$ssid")
    if [ -z "$rssi" ] || [ "$rssi" -lt "$RECLAIM_MIN_RSSI" ] 2>/dev/null; then
        reclaim_next=$(( $(now) + 120 ))   # look again later, without asking every poll
        return 1
    fi
    RECLAIM_RSSI=$rssi
    return 0
}
reclaim_5g() {
    log "Wi-Fi is on 2.4 GHz but its network is on 5 GHz at ${RECLAIM_RSSI} dBm; freeing 5 GHz and reconnecting Wi-Fi"
    stop_owly || { reclaim_next=$(( $(now) + 300 )); return 1; }
    CH=6
    # Stopping the daemon is not enough: its interfaces stay tuned to 149 and keep
    # the chip's 5 GHz side, and Wi-Fi rejoins on 2.4 GHz again. Move them to 6 (or
    # take them down) before Wi-Fi reconnects; the loop below rebuilds on 6.
    clear_awdl
    if [ -e /sys/class/net/wonder0 ]; then
        iw dev wonder0 set channel 6 2>>"$LOG" || ip link set wonder0 down 2>>"$LOG"
    fi
    : > "$RECLAIM_MARK"
    svc wifi disable 2>/dev/null
    sleep 3
    svc wifi enable 2>/dev/null
    i=0; f=""
    while [ "$i" -lt 30 ]; do
        sleep 1
        f=$(wifi_freq)
        [ -n "$f" ] && break
        i=$((i + 1))
    done
    rm -f "$RECLAIM_MARK"
    case "$f" in
        5[0-8][0-9][0-9])
            log "Wi-Fi is back on 5 GHz ($f MHz)"
            reclaim_fails=0; reclaim_next=$(( $(now) + 600 )) ;;
        *)
            # The router itself may steer this device to 2.4 GHz: back off rather than drop Wi-Fi hourly.
            reclaim_fails=$((reclaim_fails + 1))
            back=3600; [ "$reclaim_fails" -ge 2 ] && back=21600
            log "Wi-Fi came back on ${f:-no network yet}; not trying again for $((back / 3600)) h"
            reclaim_next=$(( $(now) + back )) ;;
    esac
    on24_since=""
    CH=$(preferred_channel)
    previous_channel=$CH
    idle_start_at=0
    rm -f "$MARK"
}

heavy_rebuild() {
    WONDER_CHANNEL=$CH sh "$MODDIR/bin/stack.sh" up >> "$LOG" 2>&1 || return 1
    return 0
}

rx_nodrv() { cat /sys/module/wonder/parameters/opairshare_rx_nodrv 2>/dev/null || echo 0; }
rx_summary() {
    p=/sys/module/wonder/parameters
    echo "entry=$(cat $p/opairshare_rx_entry 2>/dev/null) delivered=$(cat $p/opairshare_rx_delivered 2>/dev/null) wonder_rx=$(cat $p/opairshare_wonder_rx 2>/dev/null) invalid=$(cat $p/opairshare_wonder_rx_invalid 2>/dev/null) nodrv=$(cat $p/opairshare_rx_nodrv 2>/dev/null)"
}

clear_awdl() {
    if [ -e /sys/class/net/awdl0 ]; then
        ip link set awdl0 down 2>/dev/null
        iw dev awdl0 del 2>/dev/null
    fi
}

# Killed between turning Wi-Fi off and on again: turn it back on.
if [ -f "$RECLAIM_MARK" ]; then
    rm -f "$RECLAIM_MARK"
    svc wifi enable 2>/dev/null
fi

CH=$(preferred_channel)
for daemon_pid in $(pidof owly); do
    case "$(readlink "/proc/$daemon_pid/exe")" in
        */profiles/6/owly) CH=6 ;;
        */profiles/48/owly) CH=48 ;;
        */owly) CH=149 ;;
    esac
done
log "watchdog started (channel $CH, module $MODDIR, gated on oshare_state)"
was_wanted=""

# --- Liveness of a session that looks healthy --------------------------------
# The interface checks below only see a radio that has fallen apart. A daemon
# that hangs, is frozen, or whose radio stops transmitting leaves every interface
# in place, so AirDrop silently disappears until the stack is rebuilt by hand.
# While a session is up the daemon logs a STATS line every 10 s, and tx_action
# rises steadily because it beacons even with nobody nearby; both stopping means
# the session is dead whatever the interfaces say.
LIVE_EVERY=15        # polls between checks (30 s)
LIVE_STRIKES=3       # failed checks in a row before rebuilding (90 s)
live_tick=0
live_stats=""
live_tx=""
stale_strikes=0
tx_strikes=0
late_strikes=0

reset_liveness() {
    live_tick=0; live_stats=""; live_tx=""
    stale_strikes=0; tx_strikes=0; late_strikes=0
}

# Sets dead_reason when the running session is dead. Not called through $(...):
# the strike counters must survive between calls.
session_dead() {
    dead_reason=""
    live_tick=$((live_tick + 1))
    [ "$live_tick" -ge "$LIVE_EVERY" ] || return 0
    live_tick=0
    stats=$(tail -c 16384 "$DAEMON_LOG" 2>/dev/null | grep -a 'STATS tx_action' | tail -1)
    if [ -z "$stats" ] || [ "$stats" = "$live_stats" ]; then
        stale_strikes=$((stale_strikes + 1))
        [ "$stale_strikes" -ge "$LIVE_STRIKES" ] && dead_reason="daemon has not reported for $((stale_strikes * LIVE_EVERY * POLL))s"
        return 0
    fi
    stale_strikes=0
    live_stats=$stats
    tx=$(printf '%s\n' "$stats" | sed -n 's/.*STATS tx_action \([0-9]*\).*/\1/p')
    if [ -n "$tx" ] && [ "$tx" = "$live_tx" ]; then
        tx_strikes=$((tx_strikes + 1))
        [ "$tx_strikes" -ge "$LIVE_STRIKES" ] && dead_reason="radio stopped transmitting (tx_action stuck at $tx)"
    else
        tx_strikes=0
    fi
    live_tx=$tx
    late=$(printf '%s\n' "$stats" | sed -n 's/.*timer late avg \([0-9]*\).*/\1/p')
    if [ -n "$late" ] && [ "$late" -gt 20000 ]; then
        late_strikes=$((late_strikes + 1))
        # AWDL keeps time in 16 ms slots; this late, peers lose sync with us.
        [ "$late_strikes" -eq 1 ] && log "daemon timers run ${late}us late; the CPU is starving it"
    else
        late_strikes=0
    fi
    return 0
}

rx_traffic() {
    cat /sys/module/wonder/parameters/opairshare_wonder_rx 2>/dev/null
}

hold_since=""
last_rx=""

APP=com.owly.android
APP_CHECK_EVERY=15
APP_GONE_AFTER=90
app_checked_at=0
app_gone_since=""

app_removed() {
    [ "$(getprop sys.boot_completed)" = 1 ] || return 1
    [ -f "$MODDIR/bin/remove.sh" ] || return 1
    [ -n "$(pm path android 2>/dev/null)" ] || return 1
    [ -z "$(pm path --user 0 "$APP" 2>/dev/null)" ]
}

check_app() {
    t=$(now)
    [ $((t - app_checked_at)) -ge "$APP_CHECK_EVERY" ] || return 0
    app_checked_at=$t
    if app_removed; then
        [ -n "$app_gone_since" ] || app_gone_since=$t
        if [ $((t - app_gone_since)) -ge "$APP_GONE_AFTER" ]; then
            log "app $APP has been uninstalled; removing the service"
            setsid sh "$MODDIR/bin/remove.sh" gone </dev/null >/dev/null 2>&1 &
            exit 0
        fi
    else
        app_gone_since=""
    fi
}

while true; do
    check_app
    channel=$(preferred_channel)
    if [ "$channel" != "$CH" ] && [ "$channel" = "${previous_channel:-}" ] &&
        ! airdrop_connection_open; then
        if stop_owly; then
            CH=$channel
            rm -f "$MARK"
            idle_start_at=0
            log "selected AirDrop channel $CH for the current Wi-Fi band"
        else
            log "could not stop the previous daemon for a channel change"
        fi
    fi
    previous_channel=$channel

    if ! wanted; then
        if [ "$was_wanted" != "no" ]; then
            log "AirDrop not wanted (oshare_state != 1); keeping hands off the radio"
            was_wanted="no"
            restore_tcp
        fi
        hold_since=""
        if ! pidof owly >/dev/null 2>&1 &&
            [ $(( $(now) - ${idle_start_at:-0} )) -ge "$MIN_GAP" ]; then
            idle_start_at=$(now)
            start_owly
        fi
        sleep "$POLL"
        continue
    fi

    coex=off
    [ -f "$S/coex-on" ] && coex=on
    # A change made during a transfer waits for it to end: restarting now would cut it off.
    if [ "$coex" != "${last_coex:-}" ] && ! airdrop_connection_open; then
        stepped_back=""
        if [ "$coex" = on ] && [ "${last_coex:-}" = off ]; then
            # A fast send is over and Wi-Fi is rejoining. Let it find 5 GHz free
            # (AirDrop to 6 at once, before the poll that would see it on 2.4),
            # and if it lands on 2.4 anyway, win 5 GHz back without the usual wait.
            step_back_until=$(( $(now) + STEP_BACK_FOR ))
            step_back_due && stepped_back=1
        fi
        last_coex=$coex
        between_rounds=0
        rm -f "$MARK"
        newch=$(preferred_channel)
        if [ "$newch" != "$CH" ] && stop_owly; then
            CH=$newch
            idle_start_at=0
            if [ -n "$stepped_back" ] && [ "$CH" = 6 ] && [ -e /sys/class/net/wonder0 ]; then
                clear_awdl
                iw dev wonder0 set channel 6 2>>"$LOG" || ip link set wonder0 down 2>>"$LOG"
            fi
            log "coexistence is $coex; AirDrop channel $CH"
        fi
        if [ -n "$stepped_back" ]; then
            reclaim_next=0; reclaim_fails=0
        fi
    fi

    if reclaim_due; then
        reclaim_5g
        sleep "$POLL"
        continue
    fi

    if [ "$coex" = off ] && [ "$(settings get global wifi_on 2>/dev/null)" = 1 ] &&
        pidof owly >/dev/null 2>&1; then
        scan_log
        last=$LAST_HOLD
        case "$last" in
            *'holding off'*) sleep "$POLL"; continue ;;
        esac
    fi

    rx_delta=""
    rx_seen=$(rx_traffic)
    if [ -n "$last_rx" ] && [ "$rx_seen" != "$last_rx" ]; then rx_delta=1; fi
    last_rx="$rx_seen"

    if [ "$was_wanted" != "yes" ]; then
        log "AirDrop wanted (oshare_state = 1); looking after the stack"
        was_wanted="yes"
        tune_tcp
        rm -f "$MARK"
        between_rounds=0
        reset_liveness
    fi

    # The app asks for a clean start when the user turns AirDrop back on: that is
    # what someone does when the device has stopped showing up, so do a full
    # rebuild rather than trust a stack that only looks healthy.
    force=""
    if [ -f "$S/restart-request" ]; then
        rm -f "$S/restart-request"
        force=1
    fi

    bad=""
    if [ -n "$force" ]; then bad="restart requested by the app"
    elif [ ! -e /sys/class/net/wonder0 ]; then bad="no wonder0"
    elif [ ! -e /sys/class/net/wondertap0 ]; then bad="no wondertap0"
    elif [ "$(cat /sys/class/net/wondertap0/operstate 2>/dev/null)" != "up" ]; then
        bad="wondertap0 is $(cat /sys/class/net/wondertap0/operstate 2>/dev/null)"
    elif [ ! -e /sys/class/net/awdl0 ]; then bad="no awdl0"
    elif ! pidof owly >/dev/null 2>&1; then bad="owly not running"
    else
        scan_log
        case "$LAST_SESSION" in
            *'session up as'*) session_dead; bad=$dead_reason ;;
            *) reset_liveness ;;
        esac
    fi

    if [ -n "$bad" ]; then
        last=0
        [ -f "$MARK" ] && last=$(cat "$MARK" 2>/dev/null)
        gap=$(( $(now) - ${last:-0} ))

        between=0
        scan_log
        last_word=$LAST_SESSION
        [ -n "$force" ] && last_word=forced
        case "$last_word" in
            *'session down'*) if pidof owly >/dev/null 2>&1; then
                between=$(( ${between_rounds:-0} + 1 ))
                between_rounds=$between
                if [ "$between" -le "$SESSION_GRACE_SKIPS" ]; then
                    log "unhealthy: $bad -- owly is between sessions (round ${between}/${SESSION_GRACE_SKIPS}); waiting for it"
                    sleep "$POLL"
                    continue
                fi
                fi ;;
            *) between_rounds=0 ;;
        esac

        if [ -n "$rx_delta" ] && [ -z "$force" ]; then
            [ -z "$hold_since" ] && hold_since=$(now)
            held=$(( $(now) - hold_since ))
            if [ "$held" -lt "$RX_HOLD_MAX" ]; then
                log "unhealthy: $bad -- but frames are moving (${rx_seen}); holding off ${held}s/${RX_HOLD_MAX}s"
                sleep "$POLL"
                continue
            fi
            log "traffic has kept the watchdog off for ${held}s; rebuilding anyway"
        fi
        hold_since=""

        hold=$(rebuild_gap)
        if [ "$gap" -lt "$hold" ] && [ -z "$force" ]; then
            waited=$(( ${waited:-0} + $POLL ))
            [ $((waited % 15)) -eq 5 ] && log "unhealthy: $bad -- holding off ${gap}s/${hold}s since the last restart"
            sleep "$POLL"
            continue
        fi
        waited=0

        log "unhealthy: $bad -- restarting the stack"
        echo "$(now)" > "$MARK"
        rebuilds=$((rebuilds + 1))

        last_rx=""
        reset_liveness

        if ! stop_owly; then
            log "owly did not stop, retrying after ${MIN_GAP}s"
            sleep "$POLL"
            continue
        fi

        before=$(session_count)
        path=""

        # A session that died with its interfaces intact was not saved by them; reload the radio.
        case "$bad" in
            'restart requested'*|'daemon has not'*|'radio stopped'*) light=no ;;
            *) light=yes ;;
        esac
        if [ "$light" = yes ] && light_rebuild; then
            clear_awdl
            start_owly
            if wait_session 20 "$before"; then
                path="light"
                log "  light rebuild worked (files=[$(files)])"
            else
                log "  light rebuild gave interfaces but no session; falling back to heavy"
                if ! stop_owly; then
                    log "owly did not stop after the light rebuild, retrying after ${MIN_GAP}s"
                    sleep "$POLL"
                    continue
                fi
            fi
        fi

        if [ -z "$path" ]; then
            if heavy_rebuild; then
                clear_awdl
                before=$(session_count)
                start_owly
                if wait_session 30 "$before"; then
                    path="heavy"
                else
                    log "  heavy rebuild gave a radio but no session"
                fi
            else
                log "  bring-up failed; owly left stopped, will retry after ${MIN_GAP}s"
            fi
        fi

        if [ -n "$path" ]; then
            log "owly up on channel $CH via the $path path (files=[$(files)])"
            log "  rx: $(rx_summary)"
        fi
    fi

    if [ -z "$bad" ]; then
        between_rounds=0
        if [ "$rebuilds" -gt 0 ]; then
            last=0
            [ -f "$MARK" ] && last=$(cat "$MARK" 2>/dev/null)
            [ $(( $(now) - ${last:-0} )) -ge "$GAP_RESET" ] && rebuilds=0
        fi
        trim_tick=$(( ${trim_tick:-0} + 1 ))
        if [ "$trim_tick" -ge 150 ]; then
            trim_tick=0
            trim_logs
        fi
        scan_log
        last=$LAST_SESSION
        case "$last" in
            *'session up as'*)
                if session_is_stale; then
                    log "session has run ${REFRESH_AT}s; renewing it before owly's ten-minute deadline"
                    rm -f "$STATE/session-up"
                    nudge_session
                fi
                ;;
            *)
                rm -f "$STATE/session-up"
                nudge_last=0
                [ -f "$STATE/nudge-last" ] && nudge_last=$(cat "$STATE/nudge-last" 2>/dev/null)
                if [ $(( $(now) - ${nudge_last:-0} )) -ge "$MIN_GAP" ]; then
                    echo "$(now)" > "$STATE/nudge-last"
                    nudge_session
                fi
                ;;
        esac
    fi

    sleep "$POLL"
done
