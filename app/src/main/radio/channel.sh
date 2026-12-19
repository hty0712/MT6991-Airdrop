#!/system/bin/sh
# AirDrop channel policy. Sourced by stack.sh, owly-watch.sh and the app.
#
# Wi-Fi is never touched: no roaming, no disconnecting, no band steering.
# AirDrop follows Wi-Fi instead. The chip has one 5 GHz radio; two different
# 5 GHz channels at once make it hop between them and both sides collapse
# (Wi-Fi on 48 and AirDrop on 149 gave 0.2 Mbps). AWDL only lives on 6, 44
# and 149, so:
#   Wi-Fi off, 2.4 GHz or 6 GHz           -> 149 (nothing shared, full speed)
#   Wi-Fi 5 GHz and its block covers 149  -> 149 (Wi-Fi 149-161 at 80 MHz)
#   Wi-Fi 5 GHz and its block covers 44   -> 44  (Wi-Fi 36-48 at 80 MHz, 44/48 at 40)
#   any other 5 GHz channel (DFS 52-144)  -> 6   (2.4 GHz radio, Wi-Fi untouched)
# A block that covers the AirDrop channel keeps the radio's centre frequency
# where Wi-Fi already has it, so neither side has to retune.
#
# Even on the same block an idle AirDrop still takes radio time from Wi-Fi
# every few hundred milliseconds. So while nothing is searched, sent or
# received, AirDrop waits on 6 (the 2.4 GHz radio, Wi-Fi untouched; iPhones
# still find it there) and moves to the shared 5 GHz channel only while the
# app says it is busy. The user can keep it on 5 GHz for faster receiving.
PROFILE_DIR=$MODDIR/profiles
APP_FILES=${APP_FILES:-/data/user/0/com.owly.android/files}
BUSY_MARKER=$APP_FILES/airdrop-busy     # refreshed by the app every few seconds while busy
KEEP5_MARKER=$APP_FILES/idle-5ghz       # present: stay on the 5 GHz channel while idle
BUSY_FRESH=15

# Prints "primary_mhz width_mhz center_mhz" for a connected station, nothing otherwise.
wifi_link() {
    wf_if=${1:-wlan0}
    link=$(iw dev "$wf_if" info 2>/dev/null | awk '
        $1 == "channel" {
            f = $3; gsub(/[^0-9]/, "", f)
            w = 0; c = 0
            for (i = 4; i <= NF; i++) {
                if ($i == "width:") w = $(i + 1) + 0
                if ($i == "center1:") c = $(i + 1) + 0
            }
            if (f + 0 > 0) { print f + 0, w, c; exit }
        }')
    if [ -z "$link" ]; then
        # Some vendor drivers (MT6653 on Android 17) omit the channel from info.
        f=$(iw dev "$wf_if" link 2>/dev/null | awk '/^[[:space:]]*freq:/ && $2+0 > 0 { print int($2); exit }')
        [ -n "$f" ] && link="$f 0 0"
    fi
    [ -n "$link" ] && echo "$link"
}

wifi_freq() {
    wf_if=${1:-wlan0}
    set -- $(wifi_link "$wf_if")
    if [ -n "${1:-}" ]; then echo "$1"; return; fi
    iw dev "$wf_if" link 2>/dev/null | awk '/^[[:space:]]*freq:/ && $2+0 > 0 { print int($2); exit }'
}

# 0 when AirDrop channel $1 lies inside the band a station on "$2 $3 $4" occupies.
inside_block() {
    awk -v ch="$1" -v f="$2" -v w="$3" -v c="$4" 'BEGIN {
        a = 5000 + 5 * ch
        if (w < 20) w = 80          # width unknown: almost every 5 GHz AP runs 80 MHz
        if (c < 5000) {             # centre unknown: the standard block of that width
            n = (f - 5000) / 5; base = (n >= 149) ? 149 : 36
            span = (w >= 160) ? 32 : (w >= 80 ? 16 : (w >= 40 ? 8 : 4))
            start = base + span * int((n - base) / span)
            c = 5000 + 5 * (start + span / 2 - 2)
        }
        exit !(a - 10 >= c - w / 2 && a + 10 <= c + w / 2)
    }'
}

# The channel AWDL should run on for the current Wi-Fi state.
preferred_channel() {
    want=149
    for iface in wlan0 wlan1; do
        set -- $(wifi_link "$iface")
        [ -n "${1:-}" ] || continue
        case "$1" in 5[0-8][0-9][0-9]) ;; *) continue ;; esac
        if inside_block 149 "$1" "$2" "$3"; then pick=149
        elif inside_block 44 "$1" "$2" "$3"; then pick=44
        else pick=6
        fi
        # Two 5 GHz stations on different blocks: stay off 5 GHz entirely.
        if [ "${seen5:-}" = 1 ] && [ "$pick" != "$want" ]; then want=6; break; fi
        seen5=1; want=$pick
    done
    seen5=""
    [ "$want" = 149 ] || [ -x "$PROFILE_DIR/$want/owly" ] || want=149
    echo "$want"
}

# The daemon binary for a channel.
daemon_for() {
    if [ "$1" != 149 ] && [ -x "$PROFILE_DIR/$1/owly" ]; then echo "$PROFILE_DIR/$1/owly"; else echo "$MODDIR/owly"; fi
}

# The channel a running daemon binary was built for.
channel_of_exe() {
    case "$1" in
        */profiles/*/owly) c=${1%/owly}; echo "${c##*/}" ;;
        */owly) echo 149 ;;
    esac
}

# 0 while the app reports a search, a send or a receive (its marker is fresh).
airdrop_busy() {
    m=$(stat -c %Y "$BUSY_MARKER" 2>/dev/null) || return 1
    case "$m" in ''|*[!0-9]*) return 1 ;; esac
    a=$(( $(date +%s) - m ))
    [ "$a" -ge -5 ] && [ "$a" -lt "$BUSY_FRESH" ]
}

# 0 when a station is connected on 5 GHz.
wifi_on_5ghz() {
    for iface in wlan0 wlan1; do
        case "$(wifi_freq "$iface")" in 5[0-8][0-9][0-9]) return 0 ;; esac
    done
    return 1
}

# The channel for right now: the shared 5 GHz channel while busy (or when the
# user keeps it), 2.4 GHz while idle next to 5 GHz Wi-Fi.
wanted_channel() {
    wc=$(preferred_channel)
    if [ "$wc" != 6 ] && [ -x "$PROFILE_DIR/6/owly" ] && [ ! -f "$KEEP5_MARKER" ] &&
        ! airdrop_busy && wifi_on_5ghz; then
        wc=6
    fi
    echo "$wc"
}
