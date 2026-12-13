#!/system/bin/sh
PROFILE_6=$MODDIR/profiles/6/owly

wifi_freq() {
    iface=${1:-wlan0}
    freq_mhz=$(iw dev "$iface" link 2>/dev/null | awk '/^[[:space:]]*freq:/ && $2+0 > 0 { print int($2); exit }')
    if [ -n "$freq_mhz" ]; then
        echo "$freq_mhz"
    elif [ "$iface" = wlan0 ]; then
        cmd wifi status 2>/dev/null | sed -n 's/.*Frequency: *\([0-9][0-9][0-9][0-9]\) MHz.*/\1/p' | head -n 1
    fi
}

# Select the fast profile before peer discovery. A Wi-Fi roam must never
# cause an active AirDrop session to drop to channel 6.
preferred_channel() {
    if [ "${1:-$(settings get system oshare_state 2>/dev/null)}" = 0 ] && [ -x "$PROFILE_6" ]; then
        case "$(wifi_freq)" in
            5[0-8][0-9][0-9]) echo 6; return ;;
        esac
    fi
    echo 149
}

# Only consider a recent, strong BSS on the exact same network. Do not
# print SSIDs to logs or create/change any Android network configurations.
candidate_24() {
    network=$(iw dev "$1" link 2>/dev/null | sed -n 's/^[[:space:]]*SSID: //p' | head -n 1)
    [ -n "$network" ] || return
    iw dev "$1" scan dump 2>/dev/null | NETWORK="$network" awk '
        function check() {
            if (freq >= 2412 && freq <= 2484 && ssid == ENVIRON["NETWORK"] &&
                age <= 30000 && signal >= -72 && signal < 0 && signal > best &&
                length(mac) == 17 && mac ~ /^[0-9a-fA-F:]+$/) {
                best = signal; target = mac
            }
        }
        BEGIN { best = -100 }
        /^BSS / { check(); mac = substr($2,1,17); freq = signal = 0; age = 999999; ssid = "" }
        $1 == "freq:" { freq = $2 + 0 }
        $1 == "signal:" { signal = $2 + 0 }
        $1 == "last" && $2 == "seen:" && $4 == "ms" { age = $3 + 0 }
        $1 == "SSID:" { sub(/^[[:space:]]*SSID: /,""); ssid = $0 }
        END { check(); if (target != "") print target }'
}

# One attempt per activation, after the 149 interface is up and before
# a transfer. Never cycle Wi-Fi, touch a hotspot, or retry in a loop.
prefer_wifi_24() {
    case "$1:$2" in
        24[0-9][0-9]:5[0-8][0-9][0-9]) keep=wlan0; other=wlan1 ;;
        5[0-8][0-9][0-9]:24[0-9][0-9]) keep=wlan1; other=wlan0 ;;
        5[0-8][0-9][0-9]:*) keep=""; other=wlan0 ;;
        *) return 0 ;;
    esac
    iw dev "$other" info 2>/dev/null | grep -q 'type managed' || return 0
    if [ -n "$keep" ]; then
        # Dual Wi-Fi. Only release the extra 5 GHz link with an existing
        # 2.4 GHz default route. Never remove the only routable link.
        ip route show table all dev "$keep" 2>/dev/null | grep -q '^default ' || return 0
        case "$(wifi_freq "$keep")" in 24[0-9][0-9]) ;; *) return 0 ;; esac
        airdrop_connection_open && return 0
        iw dev "$other" disconnect 2>/dev/null && log "released extra 5 GHz link beside $keep"
        return
    fi

    target=$(candidate_24 "$other")
    [ -n "$target" ] || return 0
    airdrop_connection_open && return 0
    if command -v wpa_cli >/dev/null && wpa_cli -i "$other" roam "$target" 2>/dev/null | grep -q '^OK'; then
        log "requested same-network roam to 2.4 GHz"
    else
        # Stock Android commonly omits wpa_cli. With 149 occupied Android
        # can reselect the 2.4 GHz BSS. Do not repeat if it chooses 5 again.
        iw dev "$other" disconnect 2>/dev/null && log "requested Wi-Fi reassociation beside channel 149"
    fi
}
