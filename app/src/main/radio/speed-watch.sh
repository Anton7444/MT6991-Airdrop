#!/system/bin/sh
# Transmit-rate controller for the AirDrop radio.
#
# The radio transmits at one fixed rate (vendor command 3); it has no rate
# adaptation of its own. A single fast rate is quick at arm's length and
# collapses to a trickle a few metres away, so this watcher measures what
# actually gets through (awdl0 byte counters) and walks a small rate ladder:
# it steps down when a send collapses, keeps the step only if throughput
# really improved, and probes back up while the link is healthy.
#
# While receiving, our own frames are only acknowledgements. They start on the
# slow discovery rate, which is known to work, and move to a faster one only if
# the incoming stream measurably speeds up.
#
# Create /data/adb/owly/rate-fixed to get the previous behaviour back: one
# fixed fast rate whenever data is moving, the discovery rate otherwise.
MODDIR=${1:-/data/adb/o13}
S=/data/adb/owly
STATE=$S/stack
LOG=$S/daemon.log
OUT=$STATE/speed-watch.log
NET=/sys/class/net
SEND_MARKER=/data/user/0/com.owly.android/files/fast-send
PIDFILE="$STATE/speed-watch.pid"
PIN=$S/rate-fixed
mkdir -p "$STATE"
. "$MODDIR/bin/channel.sh"

old=$(cat "$PIDFILE" 2>/dev/null)
if [ -n "$old" ] && tr '\0' ' ' < "/proc/$old/cmdline" 2>/dev/null | grep -q 'speed-watch.sh'; then
    started=$(stat -c %Y "/proc/$old" 2>/dev/null)
    mine=$(stat -c %Y "$0" 2>/dev/null)
    if [ -n "$started" ] && [ -n "$mine" ] && [ "$started" -lt "$mine" ]; then
        kill "$old" 2>/dev/null
        sleep 1
    else
        exit 0
    fi
fi
echo $$ > "$PIDFILE"
trap 'rm -f "$PIDFILE"' EXIT

# Leave the cgroups of whatever started us. Started from the app's root shell we
# would otherwise be frozen, throttled or killed together with the app.
for f in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs /dev/cg2_bpf/cgroup.procs \
    /dev/cpuset/cgroup.procs /dev/cpuctl/cgroup.procs /dev/stune/cgroup.procs /dev/blkio/cgroup.procs; do
    [ -w "$f" ] && echo $$ > "$f" 2>/dev/null
done
echo -1000 > /proc/$$/oom_score_adj 2>/dev/null

note() { echo "$(date '+%m-%d %H:%M:%S') $*" >> "$OUT"; }

# preamble guard-interval mcs streams, slowest and most robust first.
# Only the last entry and DISCOVER were exercised before this controller existed.
rate_of() {
    case "$1" in
        0) echo "2 0 2 1" ;;
        1) echo "2 0 4 1" ;;
        2) echo "2 0 7 1" ;;
        3) echo "2 0 4 2" ;;
        4) echo "2 0 7 2" ;;
        *) echo "2 0 9 2" ;;
    esac
}
TOP=5
SAFE_IDX=1
DISCOVER="2 2 0 1"
# Acknowledgement rates tried while receiving, in order.
recv_rate_of() {
    case "$1" in
        0) echo "$DISCOVER" ;;
        1) rate_of 1 ;;
        *) rate_of 4 ;;
    esac
}
RECV_TOP=2

WINDOW=3            # seconds of traffic per measurement
SETTLE=1            # seconds ignored after a rate change
COLLAPSE=300000     # bytes/s: below this a send is considered collapsed
RX_MIN=8000         # include sustained 0.1 Mbps receives (12,500 B/s)
TRICKLE=8000        # bytes/s: sustained sends, including 0.1 Mbps
PROBE_GAP=15        # seconds before the first attempt at a faster rate
PROBE_GAP_MAX=30    # short: a send that slowed for a moment must not sit on a low rate for minutes
WIDE_PROVEN=2000000 # bytes/s: a wide send that once ran this fast is not blamed for a later dip
HOLD=30             # seconds to leave the rate alone after a step down that did not help
REMEMBER=180        # seconds a settled rate is reused by the next send

# Counters outgrow the shell's 32-bit arithmetic; nine digits are enough for a delta.
low9() {
    v=000000000$1
    echo "${v#"${v%?????????}"}"
}
delta9() {
    d=$(( 1$1 - 1$2 ))
    [ "$d" -lt 0 ] && d=$((d + 1000000000))
    echo "$d"
}
counter() {
    v=$(cat "$NET/awdl0/statistics/$1" 2>/dev/null)
    case "$v" in ''|*[!0-9]*) v=0 ;; esac
    echo "$v"
}

idx=$TOP
chan=""
mode=discover
applied=""
session=""
session_ok=""
wanted=""
prev_tx=""
prev_rx=""
send_until=0
recv_until=0
tick=0
win_n=0
win_sum=0
settle=0
trial=""
trial_from=$TOP
ref=0
best=0
hold_until=0
probe_gap=$PROBE_GAP
probe_at=0
saved_idx=$TOP
saved_at=0
ridx=0
rtrial=""
rref=0
rdone=""
rwin_n=0
rwin_sum=0
rsettle=0
rsaved_idx=0
rsaved_at=0

# Only what the daemon added to its log since the last look is searched; see the
# same function in owly-watch.sh.
LOG_SEEN=0
LAST_SESSION=""
scan_log() {
    size=$(stat -c %s "$LOG" 2>/dev/null)
    case "$size" in ''|*[!0-9]*) size=0 ;; esac
    if [ "$size" -lt "$LOG_SEEN" ]; then LOG_SEEN=0; LAST_SESSION=""; fi
    [ "$size" -gt "$LOG_SEEN" ] || return 0
    from=$((LOG_SEEN - 4096))
    [ "$from" -lt 0 ] && from=0
    line=$(tail -c +$((from + 1)) "$LOG" 2>/dev/null | grep -a -e 'session up as' -e 'session down' | tail -n 1)
    LOG_SEEN=$size
    [ -n "$line" ] && LAST_SESSION=$line
    return 0
}

reset_window() { win_n=0; win_sum=0; settle=$SETTLE; }

apply_rate() {
    # $1 = "pre gi mcs nss", $2 = label, $3 = bandwidth (0 = 20 MHz, 1 = 40, 2 = 80)
    rbw=${3:-0}
    key="$session|$1|$rbw"
    [ "$key" = "$applied" ] && return 0
    index=$(cat "$NET/wonder0/ifindex" 2>/dev/null)
    [ -n "$index" ] && [ "$index" = "${session%%:*}" ] || return 1
    set -- $1 "$2"
    if "$MODDIR/bin/speed-vcmd" wonder0 3 "$1" "$2" "$3" "$4" "$rbw" >> "$OUT" 2>&1; then
        applied="$key"
        note "applied $5 rate (preamble=$1 gi=$2 mcs=$3 nss=$4 bw=$(width_name "$rbw")) for interface $index"
        return 0
    fi
    return 1
}

# Wide sends. A send on 44 or 149 widens the radio to 80 MHz, the width Wi-Fi
# already uses in that block (channel.sh only picks a channel inside Wi-Fi's
# own block), so neither side retunes. 20 MHz caps a send near 10 MB/s; 80 MHz
# is what 30-40 MB/s needs. Narrower Wi-Fi (40/20 MHz) limits the send to the
# same width. /data/adb/owly/wide overrides: 0 = 20 MHz, 1 = 40, 2 = 80.
# A wide send that collapses falls back to 20 MHz for 10 minutes.
WIDE=$S/wide
width=0
width_checked=0
confirmed_width=""
send_bw=2
width_name() {
    case "$1" in 1) echo 40MHz ;; 2) echo 80MHz ;; *) echo 20MHz ;; esac
}
chan_mhz() { echo $((5000 + 5 * chan)); }
# The widest send Wi-Fi's block allows, decided once per send.
allowed_width() {
    if [ -f "$WIDE" ]; then
        case "$(tr -d ' \t\r\n' < "$WIDE" 2>/dev/null)" in 0) echo 0 ;; 1) echo 1 ;; *) echo 2 ;; esac
        return
    fi
    set -- $(wifi_link wlan0)
    case "${1:-}" in
        5[0-8][0-9][0-9]) ;;
        *) echo 2; return ;;   # Wi-Fi not on 5 GHz: the 5 GHz radio is ours
    esac
    w=${2:-0}
    if [ "$w" -ge 80 ] || [ "$w" -lt 20 ]; then echo 2; elif [ "$w" -ge 40 ]; then echo 1; else echo 0; fi
}
wanted_width() {
    case "$chan" in 44|149) ;; *) echo 0; return ;; esac
    [ "$mode" = send ] && [ "$t" -ge "${width_refused_until:-0}" ] || { echo 0; return; }
    echo "$send_bw"
}
read_width() {
    radio_index=$(cat "$NET/wonder0/ifindex" 2>/dev/null)
    [ -n "$radio_index" ] && [ "$radio_index" = "${session%%:*}" ] || return 1
    info=$(iw dev wonder0 info 2>/dev/null) || return 1
    case "$info" in
        *"channel $chan ($(chan_mhz) MHz), width: 80 MHz"*) observed=2 ;;
        *"channel $chan ($(chan_mhz) MHz), width: 40 MHz"*) observed=1 ;;
        *"channel $chan ($(chan_mhz) MHz), width: 20 MHz"*) observed=0 ;;
        *"channel $chan ($(chan_mhz) MHz)"*) observed=unknown ;;
        *) return 1 ;;
    esac
}
set_width() {
    if [ "$1" = "$width" ]; then
        [ "$1" = 0 ] && return 0
        [ $((t - width_checked)) -lt 5 ] && return 0
        width_checked=$t
        read_width || return 0
        if [ "$observed" = "$width" ]; then
            if [ "$confirmed_width" != "$width" ]; then
                note "confirmed $(width_name "$width") on channel $chan"
                confirmed_width=$width
            fi
            return 0
        fi
        [ "$observed" = 0 ] && [ "$confirmed_width" = "$width" ] || return 0
        note "channel $chan fell back to 20 MHz; restoring $(width_name "$width")"
    else
        case "$chan" in 44|149) ;; *) width=0; confirmed_width=""; return 1 ;; esac
        read_width || return 1
        if [ "$1" != 0 ] && [ "$observed" = "$1" ]; then
            width=$1; confirmed_width=$1; width_checked=$t
            return 0
        fi
    fi
    [ "$1" != 0 ] && [ "$t" -lt "${width_refused_until:-0}" ] && return 1
    width_checked=$t
    confirmed_width=""
    if "$MODDIR/bin/speed-vcmd" wonder0 1 "$(chan_mhz)" "$1" >> "$OUT" 2>&1; then
        [ "$1" = 0 ] || note "channel $chan widened to $(width_name "$1")"
        width=$1
        return 0
    fi
    if [ "$1" = 0 ]; then
        note "restore to 20 MHz refused, retrying"
        return 1
    fi
    note "ERROR the radio refused $(width_name "$1") on channel $chan; 20 MHz for 30 s"
    width_refused_until=$((t + 30))
    return 1
}

apply_send_width() {
    bw=$(wanted_width)
    if [ "$bw" != 0 ] && ! set_width "$bw"; then bw=0; fi
    if [ "$bw" = 0 ]; then
        set_width 0
        apply_rate "$(rate_of "$idx")" send 0
    elif ! apply_rate "$(rate_of "$idx")" send "$bw"; then
        note "ERROR wide rate rejected; 20 MHz for 10 minutes"
        width_refused_until=$((t + 600))
        set_width 0
        applied=""
        apply_rate "$(rate_of "$idx")" send 0
    fi
}

# One line per send: how fast it went and what Wi-Fi got meanwhile. Local
# counters only, no packet contents or network identifiers.
wifi_rx_bytes() { v=$(cat "$NET/wlan0/statistics/rx_bytes" 2>/dev/null); case "$v" in ''|*[!0-9]*) echo 0 ;; *) low9 "$v" ;; esac; }
send_summary() {
    secs=$((t - send_t0)); [ "$secs" -gt 0 ] || return 0
    sent=$(delta9 "$tx9" "$send_tx0"); wrx=$(delta9 "$(wifi_rx_bytes)" "$send_wifi0")
    [ "$sent" -ge 1000000 ] || return 0
    note "send ${secs}s: awdl $((sent / secs / 1000)) kB/s avg, peak $((best / 1000)) kB/s, step $idx, $(width_name "$width") on ch $chan; Wi-Fi rx $((wrx / secs / 1000)) kB/s"
}

start_send() {
    wide_bad=0
    send_t0=$t; send_tx0=$tx9; send_wifi0=$(wifi_rx_bytes)
    send_bw=$(allowed_width)
    if [ "$chan" = "${saved_channel:-}" ] && [ $((t - saved_at)) -lt "$REMEMBER" ]; then idx=$saved_idx; else idx=$TOP; fi
    [ -f "$PIN" ] && idx=$TOP
    trial=""; best=0; hold_until=0; drop_n=0
    probe_gap=$PROBE_GAP; probe_at=$((t + PROBE_GAP))
    reset_window
}

end_send() {
    send_summary
    [ -n "$trial" ] && idx=$trial_from
    trial=""
    saved_idx=$idx; saved_at=$t; saved_channel=$chan
}

try_step() {
    # $1 = new index, $2 = up|down, $3 = goodput that prompted it
    trial=$2; trial_from=$idx; ref=$3; idx=$1
    note "trying $2 to step $idx ($(rate_of "$idx")) from step $trial_from at $((ref / 1000)) kB/s"
    reset_window
}

start_receive() {
    # A verdict from a moment ago still holds; otherwise begin on the proven rate and probe once.
    if [ "$chan" = "${rsaved_channel:-}" ] && [ $((t - rsaved_at)) -lt "$REMEMBER" ]; then ridx=$rsaved_idx; rdone=1; else ridx=0; rdone=""; fi
    rtrial=""; rwin_n=0; rwin_sum=0; rsettle=$SETTLE
}

end_receive() {
    [ -n "$rtrial" ] && ridx=$((ridx - 1))
    rtrial=""
    rsaved_idx=$ridx; rsaved_at=$t; rsaved_channel=$chan
}

# One finished measurement window of incoming data at the current acknowledgement rate.
judge_receive() {
    g=$1
    if [ -n "$rtrial" ]; then
        rtrial=""
        if [ "$g" -gt $((rref / 100 * 110)) ]; then
            note "acknowledgement step $ridx is faster: $((g / 1000)) kB/s in (was $((rref / 1000)))"
        else
            ridx=$((ridx - 1)); rdone=1
            rwin_n=0; rwin_sum=0; rsettle=$SETTLE
        fi
    elif [ -z "$rdone" ] && [ "$ridx" -lt "$RECV_TOP" ] && [ "$g" -ge "$RX_MIN" ]; then
        rtrial=up; rref=$g; ridx=$((ridx + 1))
        rwin_n=0; rwin_sum=0; rsettle=$SETTLE
    fi
}

# One finished measurement window at the current rate.
judge() {
    g=$1
    case "$trial" in
        down)
            trial=""
            if [ "$g" -gt $((ref / 100 * 115)) ] && [ "$g" -ge "$TRICKLE" ]; then
                note "step $idx is better: $((g / 1000)) kB/s (was $((ref / 1000)))"
                best=$g; probe_gap=$PROBE_GAP; probe_at=$((t + PROBE_GAP))
            elif [ "$trial_from" = "$TOP" ] && [ "$ref" -ge "$TRICKLE" ] &&
                [ "$ref" -lt "$COLLAPSE" ] && [ "$g" -ge "$TRICKLE" ] &&
                [ "$idx" -lt $((TOP - 1)) ]; then
                # A 5 -> 1 -> 5 loop misses every intermediate rate. Compare
                # each to the same baseline and roll back on idle/cancellation.
                next_idx=$((idx + 1))
                idx=$trial_from
                try_step "$next_idx" down "$ref"
            else
                note "step $idx did not help ($((g / 1000)) kB/s); back to step $trial_from"
                idx=$trial_from; hold_until=$((t + HOLD)); reset_window
                # A slower rate just failed. Test one step up after the next live window.
                # Keep exponential backoff if a faster rate has already failed.
                if [ "$idx" -lt "$TOP" ] && [ "$probe_gap" -eq "$PROBE_GAP" ] &&
                    [ "$ref" -ge "$TRICKLE" ]; then probe_at=$t; fi
            fi
            ;;
        up)
            trial=""
            if [ "$g" -gt $((ref / 100 * 110)) ]; then
                note "step $idx is faster: $((g / 1000)) kB/s (was $((ref / 1000)))"
                best=$g; probe_gap=$PROBE_GAP; probe_at=$((t + PROBE_GAP))
            else
                idx=$trial_from
                probe_gap=$((probe_gap * 2))
                [ "$probe_gap" -gt "$PROBE_GAP_MAX" ] && probe_gap=$PROBE_GAP_MAX
                probe_at=$((t + probe_gap)); reset_window
            fi
            ;;
        *)
            [ "$g" -gt "$best" ] && best=$g
            # A failed downshift has ruled out slower rates. Give a due upward
            # probe priority even when the hold expired during backoff.
            if [ "$idx" -lt "$TOP" ] && [ "$t" -ge "$probe_at" ] &&
                [ "$g" -ge "$TRICKLE" ] && [ "$g" -lt "$COLLAPSE" ] &&
                { [ "$idx" -eq 0 ] || [ "$hold_until" -gt 0 ]; }; then
                try_step $((idx + 1)) up "$g"
                return
            fi
            if [ "$idx" -gt 0 ] && [ "$t" -ge "$hold_until" ] &&
                { [ -n "$marker_fresh" ] || [ "$g" -ge "$TRICKLE" ]; }; then
                if [ "$g" -lt "$COLLAPSE" ]; then
                    if [ "$idx" -gt "$SAFE_IDX" ]; then try_step "$SAFE_IDX" down "$g"; else try_step 0 down "$g"; fi
                    return
                elif [ "$g" -lt $((best / 100 * 40)) ]; then
                    # The end of a send dips on its own (the receiver writes, the last files are small):
                    # step down only when two windows in a row say so.
                    drop_n=$(( ${drop_n:-0} + 1 ))
                    if [ "$drop_n" -ge 2 ]; then drop_n=0; try_step $((idx - 1)) down "$g"; return; fi
                else
                    drop_n=0
                fi
            fi
            if [ "$idx" -lt "$TOP" ] && [ "$t" -ge "$probe_at" ] && [ "$g" -ge "$COLLAPSE" ]; then
                try_step $((idx + 1)) up "$g"
            fi
            ;;
    esac
}

# Require sustained traffic for small streams so isolated discovery bursts
# cannot trigger an ACK rate trial. Keep fast transfers responsive.
track_receive() {
    if [ "$rx_rate" -ge "$RX_MIN" ] && [ "$rx_rate" -gt $((tx_rate * 3)) ]; then
        if [ "$rx_rate" -gt 50000 ] || [ -n "${rx_candidate:-}" ]; then
            recv_until=$((t + 5))
        fi
        rx_candidate=1
    else
        rx_candidate=""
    fi
}

# The app refreshes its marker every five seconds during public and
# identity sends. A crash must not leave us in transmit mode indefinitely.
read_send_marker() {
    marker_fresh=""
    [ -f "$SEND_MARKER" ] || return 0
    modified=$(stat -c %Y "$SEND_MARKER" 2>/dev/null) || return 0
    case "$modified" in ''|*[!0-9]*) return 0 ;; esac
    age=$((t - modified))
    [ "$age" -ge 0 ] && [ "$age" -lt 30 ] || return 0
    case "$(head -c 16 "$SEND_MARKER" 2>/dev/null)" in
        sending|wide80) marker_fresh=1 ;;
    esac
}

# Progress from the share panel can precede the marker. Small sends must be
# sustained and TX-dominant so discovery bursts and inbound ACKs do not count.
track_send() {
    if [ -n "$marker_fresh" ]; then
        send_until=$((t + 10))
        tx_candidate=""
    elif [ "$tx_rate" -ge "$TRICKLE" ] && [ "$tx_rate" -gt "$rx_rate" ]; then
        if [ "$tx_rate" -gt 100000 ] || [ -n "${tx_candidate:-}" ]; then
            send_until=$((t + 10))
        fi
        tx_candidate=1
    else
        tx_candidate=""
        if [ "$t" -lt "$recv_until" ]; then send_until=0; fi
    fi
}

# A restarted daemon can reuse the same wonder0 index on a different
# channel. Discard measurements and trials from the old session together.
reset_session() {
    mode=discover; applied=""
    saved_channel=""; rsaved_channel=""
    trial=""; rtrial=""
    tx_candidate=""; rx_candidate=""
    tx_rate=0; rx_rate=0
    send_until=0; recv_until=0
}

# Power: once a second only while data moves or a send is due; a quiet radio
# is looked at every 3 s, no radio at all every 10 s.
quiet=0
prev_t=0
session_checked_at=0
published_tx=""
while :; do
    t=$(date +%s)
    tick=$((tick + 1))

    if [ ! -e "$NET/wonder0" ]; then
        [ -n "$session" ] && { [ "$mode" = send ] && end_send; reset_session; }
        session=""; session_ok=""; chan=""; prev_tx=""
        sleep 10
        continue
    fi

    tx=$(counter tx_bytes); rx=$(counter rx_bytes)
    tx9=$(low9 "$tx"); rx9=$(low9 "$rx")
    tx_rate=0; rx_rate=0
    dt=$((t - prev_t)); [ "$dt" -ge 1 ] || dt=1
    if [ -n "$prev_tx" ]; then
        tx_rate=$(( $(delta9 "$tx9" "$prev_tx") / dt )); rx_rate=$(( $(delta9 "$rx9" "$prev_rx") / dt ))
        # A counter that restarted (new interface) is not traffic.
        [ "$tx_rate" -gt 400000000 ] && tx_rate=0
        [ "$rx_rate" -gt 400000000 ] && rx_rate=0
    fi
    prev_tx=$tx9; prev_rx=$rx9; prev_t=$t

    previous_session=$session
    index=$(cat "$NET/wonder0/ifindex" 2>/dev/null)
    if [ -z "$index" ]; then
        session=""; session_ok=""; chan=""
    elif [ "${session%%:*}" != "$index" ] || [ -z "$session_ok" ] || [ $((t - session_checked_at)) -ge 5 ]; then
        session_checked_at=$t
        wanted=$(settings get system oshare_state 2>/dev/null)
        scan_log
        event=$LAST_SESSION
        previous_chan=$chan
        chan=$(iw dev wonder0 info 2>/dev/null | sed -n 's/.*channel \([0-9]*\).*/\1/p' | head -n 1)
        if [ "${session%%:*}" != "$index" ] || [ "$previous_chan" != "$chan" ]; then
            width=0; confirmed_width=""; width_checked=0
        fi
        session="$index:$chan:$event"
        case "$event" in *'session up as'*) session_ok=1 ;; *) session_ok="" ;; esac
    fi

    if [ "$session" != "$previous_session" ]; then
        reset_session
        # A rebuilt awdl0 counts from 0 again: the share panel must not keep the old interface's count.
        settings put global airdrop_awdl_tx "$tx" 2>/dev/null
        published_tx=$tx
    fi
    read_send_marker
    track_receive
    track_send

    # The share panel reads this for send progress, even below 100 kB/s.
    if [ "$t" -lt "$send_until" ] && [ "$tx" != "$published_tx" ]; then
        settings put global airdrop_awdl_tx "$tx" 2>/dev/null
        published_tx=$tx
    fi
    new=discover
    if [ "$t" -lt "$send_until" ]; then new=send
    elif [ "$t" -lt "$recv_until" ] && [ ! -f "$PIN" ]; then new=receive
    fi
    if [ "$new" != "$mode" ]; then
        [ "$mode" = send ] && end_send
        [ "$mode" = receive ] && end_receive
        [ "$new" = send ] && start_send
        [ "$new" = receive ] && start_receive
        mode=$new
    fi

    if [ "$wanted" = 1 ] && [ -n "$session_ok" ]; then
        case "$mode" in
            send)
                if [ -f "$PIN" ]; then
                    idx=$TOP; trial=""
                elif [ "$settle" -gt 0 ]; then
                    settle=$((settle - 1))
                else
                    win_sum=$((win_sum + tx_rate)); win_n=$((win_n + 1))
                    if [ "$win_n" -ge "$WINDOW" ]; then
                        goodput=$((win_sum / win_n))
                        win_n=0; win_sum=0
                        # Only a wide send that never got going is blamed on the width; pauses
                        # (between files, at the end) and a send already proven fast are not.
                        if [ "$width" != 0 ] && [ "$goodput" -ge "$TRICKLE" ] && [ "$goodput" -lt "$COLLAPSE" ] &&
                            [ "$best" -lt "$WIDE_PROVEN" ]; then
                            wide_bad=$(( ${wide_bad:-0} + 1 ))
                            if [ "$wide_bad" -ge 2 ]; then
                                note "$(width_name "$width") send collapsed ($((goodput / 1000)) kB/s); back to 20 MHz for 10 minutes"
                                width_refused_until=$((t + 600)); wide_bad=0
                            fi
                        else
                            wide_bad=0
                        fi
                        judge "$goodput"
                    fi
                fi
                apply_send_width
                ;;
            receive)
                if [ "$rsettle" -gt 0 ]; then
                    rsettle=$((rsettle - 1))
                else
                    rwin_sum=$((rwin_sum + rx_rate)); rwin_n=$((rwin_n + 1))
                    if [ "$rwin_n" -ge "$WINDOW" ]; then
                        goodput=$((rwin_sum / rwin_n))
                        rwin_n=0; rwin_sum=0
                        judge_receive "$goodput"
                    fi
                fi
                set_width 0
                apply_rate "$(recv_rate_of "$ridx")" receive
                ;;
            *) set_width 0; apply_rate "$DISCOVER" discover ;;
        esac
    fi

    if [ "$mode" != discover ] || [ -n "$marker_fresh" ] || [ $((tx_rate + rx_rate)) -ge "$TRICKLE" ]; then
        quiet=0
    else
        quiet=$((quiet + 1))
    fi
    # Windows count samples, not seconds: never measure on a slow poll.
    if [ "$quiet" -ge 10 ]; then sleep 3; else sleep 1; fi
done
