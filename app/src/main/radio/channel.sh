#!/system/bin/sh
# Shared by initial bring-up and the watchdog. Only the two packaged
# AWDL profiles are usable. Leave 5 GHz free while Wi-Fi is associating.
PROFILE_6=$MODDIR/profiles/6/owly
wifi_freq() {
    freq_mhz=$(iw dev wlan0 link 2>/dev/null | awk '/^[[:space:]]*freq:/ && $2+0 > 0 { print int($2); exit }')
    if [ -n "$freq_mhz" ]; then
        echo "$freq_mhz"
    else
        # Some vendor builds only report frequency in Android's WifiInfo.
        cmd wifi status 2>/dev/null | sed -n 's/.*Frequency: *\([0-9][0-9][0-9][0-9]\) MHz.*/\1/p' | head -n 1
    fi
}

preferred_channel() {
    [ -x "$PROFILE_6" ] || { echo 149; return; }
    case "$(wifi_freq)" in
        5745) echo 149 ;;
        5[0-8][0-9][0-9]) echo 6 ;;
        "")
            case "$(settings get global wifi_on 2>/dev/null)" in
                1|2) echo 6 ;;
                0|3) echo 149 ;;
                *) echo "${CH:-6}" ;;
            esac ;;
        *) echo 149 ;;
    esac
}
