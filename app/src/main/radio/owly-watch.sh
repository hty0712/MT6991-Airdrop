#!/system/bin/sh
# Radio watchdog: keeps the AirDrop stack healthy and on the right channel.
# It never changes the Wi-Fi connection (see channel.sh).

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

# Polling. A shell loop that forks iw/settings every 2 s keeps the CPU out of
# deep idle; poll fast only while AirDrop is on and something is happening.
POLL_ON=3            # AirDrop on
POLL_OFF=15          # AirDrop off: only the daemon's presence is checked
MIN_GAP=45
GAP_MAX=360          # rebuild back-off doubles from MIN_GAP up to this
GAP_RESET=300        # healthy this long: back-off starts over
RX_HOLD_MAX=180      # frames still moving: hold a rebuild this long at most
SESSION_GRACE=2      # polls a daemon between sessions is left alone
CHANNEL_EVERY=10     # seconds between Wi-Fi channel checks
CHANNEL_STABLE=20    # a new channel must hold this long (roams, scans)
LIVE_EVERY=30        # seconds between liveness checks of a running session
LIVE_STRIKES=3       # failed liveness checks in a row before a rebuild

. "$MODDIR/bin/channel.sh"

for f in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs /dev/cg2_bpf/cgroup.procs \
    /dev/cpuset/cgroup.procs /dev/cpuctl/cgroup.procs /dev/stune/cgroup.procs /dev/blkio/cgroup.procs; do
    [ -w "$f" ] && echo $$ > "$f" 2>/dev/null
done
echo -1000 > /proc/$$/oom_score_adj 2>/dev/null

mkdir -p "$STATE"
# One line per event, never per poll: the log is for finding causes.
log() { echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"; }
now() { date +%s; }

if [ -f "$LOCK" ]; then
    other=$(cat "$LOCK" 2>/dev/null)
    if [ -n "$other" ] && [ "$other" != "$$" ] && kill -0 "$other" 2>/dev/null; then
        log "another watchdog (pid $other) is running; exiting"
        exit 0
    fi
fi
echo $$ > "$LOCK"
trap 'rm -f "$LOCK"' EXIT

# --- TCP over AWDL ----------------------------------------------------------
# The radio leaves the channel many times a second; with the defaults Linux
# treats those gaps as idle and drops back to slow start. Applied only while
# AirDrop is on, put back afterwards (and by remove.sh). Only ever raised.
TCP_SAVED=$STATE/tcp-saved
TCP_KNOBS="ipv4/tcp_slow_start_after_idle:0 ipv4/tcp_no_metrics_save:1"
BUF_KNOBS="core/wmem_max:16777216 core/rmem_max:16777216 ipv4/tcp_wmem:524288,2097152,16777216 ipv4/tcp_rmem:524288,2097152,16777216"
tune_tcp() {
    for kv in $TCP_KNOBS $BUF_KNOBS; do
        k=${kv%%:*}; v=$(echo "${kv#*:}" | tr ',' ' '); f=/proc/sys/net/$k
        [ -w "$f" ] || continue
        cur=$(cat "$f" 2>/dev/null)
        case "$k" in
            *mem*) cur_max=${cur##*[!0-9]}; [ -n "$cur_max" ] && [ "$cur_max" -ge "${v##* }" ] 2>/dev/null && continue ;;
            *) [ "$cur" = "$v" ] && continue ;;
        esac
        grep -q "^$k " "$TCP_SAVED" 2>/dev/null || echo "$k $cur" >> "$TCP_SAVED"
        echo "$v" > "$f" 2>/dev/null
    done
}
restore_tcp() {
    [ -f "$TCP_SAVED" ] || return 0
    while read -r k v; do
        [ -n "$v" ] || continue
        case "$k" in
            tcp_*) echo "$v" > "/proc/sys/net/ipv4/$k" 2>/dev/null ;;   # saved by 1.0.46 and older
            core/*|ipv4/*) echo "$v" > "/proc/sys/net/$k" 2>/dev/null ;;
        esac
    done < "$TCP_SAVED"
    rm -f "$TCP_SAVED"
}

set_state() {
    settings put system oshare_state "$1" 2>/dev/null
    [ "$(settings get system oshare_state 2>/dev/null)" = "$1" ] && return 0
    /system/bin/su -c "settings put system oshare_state $1" >/dev/null 2>&1
    [ "$(settings get system oshare_state 2>/dev/null)" = "$1" ] && return 0
    log "ERROR could not write oshare_state=$1"
    return 1
}

# --- Logs -------------------------------------------------------------------
LOG_CAP=2097152
trim_logs() {
    size=$(stat -c %s "$DAEMON_LOG" 2>/dev/null || echo 0)
    if [ "$size" -gt "$LOG_CAP" ]; then
        {
            grep -a -e 'session up as' -e 'session down' "$DAEMON_LOG" | tail -n 4
            tail -n 1500 "$DAEMON_LOG"
        } > "$DAEMON_LOG.tmp" 2>/dev/null && cat "$DAEMON_LOG.tmp" > "$DAEMON_LOG"
        rm -f "$DAEMON_LOG.tmp"
        LOG_SEEN=0
    fi
    for f in "$LOG" "$STATE/radio.log" "$STATE/stack.log" "$S/stderr.log" "$STATE/speed-watch.log"; do
        [ "$(stat -c %s "$f" 2>/dev/null || echo 0)" -gt 262144 ] || continue
        tail -n 600 "$f" > "$f.tmp" 2>/dev/null && cat "$f.tmp" > "$f"
        rm -f "$f.tmp"
    done
}

# Only what the daemon appended since the last look is searched (4 KiB of
# overlap, so a line half written last time is read whole).
LOG_SEEN=0
LAST_SESSION=""
scan_log() {
    size=$(stat -c %s "$DAEMON_LOG" 2>/dev/null)
    case "$size" in ''|*[!0-9]*) size=0 ;; esac
    [ "$size" -lt "$LOG_SEEN" ] && { LOG_SEEN=0; LAST_SESSION=""; }
    [ "$size" -gt "$LOG_SEEN" ] || return 0
    from=$((LOG_SEEN - 4096)); [ "$from" -lt 0 ] && from=0
    line=$(tail -c +$((from + 1)) "$DAEMON_LOG" 2>/dev/null | grep -a -e 'session up as' -e 'session down' | tail -n 1)
    LOG_SEEN=$size
    [ -n "$line" ] && LAST_SESSION=$line
    return 0
}

session_count() { grep -ac 'session up as' "$DAEMON_LOG" 2>/dev/null || echo 0; }

wait_session() {
    i=0
    while [ "$i" -lt "$(($1 * 2))" ]; do
        sleep 0.5; i=$((i + 1))
        [ "$(session_count)" -gt "$2" ] && [ -e /sys/class/net/awdl0 ] && { scan_log; return 0; }
    done
    return 1
}

nudge_session() {
    log "no session while AirDrop is on; cycling oshare_state"
    set_state 0; sleep 0.3
    for _ in 1 2 3 4; do set_state 1 && return 0; sleep 1; done
    log "ERROR oshare_state would not go back to 1; AirDrop stays off until it is turned on again"
    return 1
}

# The daemon reads its AirDrop name from global owly_d_name.
sync_name() {
    case "$(settings get global owly_d_name 2>/dev/null)" in
        ''|null) settings put global owly_d_name "$(settings get global device_name 2>/dev/null)" 2>/dev/null ;;
    esac
}

start_owly() {
    cd "$MODDIR" 2>/dev/null || return 1
    sync_name
    rmmod owly_coex 2>/dev/null
    # The daemon only loads its coexistence module for the WLAN driver build it
    # was tested against; the module is a kretprobe on a symbol by name, so
    # load it here for other MT6991 drivers (such as PLC110) as well.
    [ -f "$MODDIR/owly_coex.ko" ] && insmod "$MODDIR/owly_coex.ko" 2>>"$LOG"
    if command -v nice >/dev/null 2>&1; then
        setsid nice -n -5 "$(daemon_for "$CH")" android-daemon >> "$DAEMON_LOG" 2>&1 &
    else
        setsid "$(daemon_for "$CH")" android-daemon >> "$DAEMON_LOG" 2>&1 &
    fi
}

stop_owly() {
    pkill -x owly 2>/dev/null
    for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30; do
        pidof owly >/dev/null 2>&1 || return 0
        sleep 0.1
    done
    log "owly ignored SIGTERM for 3 s; killing it"
    pkill -9 -x owly 2>/dev/null
    sleep 1
    ! pidof owly >/dev/null 2>&1
}

# An AirDrop TCP connection (8770/8771 over awdl0) is open.
airdrop_connection_open() {
    if connections=$(ss -tn state established 2>/dev/null); then
        printf '%s\n' "$connections" | grep -qE '%awdl0|:877[01]([[:space:]]|$)'
        return
    fi
    awk '$4 == "01" && ($2 ~ /:224[23]$/ || $3 ~ /:224[23]$/) { f = 1 } END { exit !f }' \
        /proc/net/tcp6 /proc/net/tcp 2>/dev/null
}

rx_param() { cat "/sys/module/wonder/parameters/opairshare_$1" 2>/dev/null || echo 0; }
rx_summary() { echo "entry=$(rx_param rx_entry) delivered=$(rx_param rx_delivered) wonder_rx=$(rx_param wonder_rx) invalid=$(rx_param wonder_rx_invalid) nodrv=$(rx_param rx_nodrv)"; }
files() { ls /sys/class/net 2>/dev/null | grep -E 'wonder0|awdl0|wondertap0' | tr '\n' ' '; }

light_rebuild() {
    [ -e /sys/class/net/wondertap0 ] || { log "  light rebuild: no wondertap0"; return 1; }
    [ -e /sys/class/net/wonder0 ] || iw phy wonder interface add wonder0 type monitor 2>>"$LOG" ||
        { log "  light rebuild: could not add wonder0"; return 1; }
    ip link set wonder0 up 2>>"$LOG" || { log "  light rebuild: wonder0 will not come up"; return 1; }
    iw dev wonder0 set channel "$CH" 2>>"$LOG" || { log "  light rebuild: channel $CH refused"; return 1; }
    [ "$(cat /sys/class/net/wondertap0/operstate 2>/dev/null)" = up ] || { log "  light rebuild: wondertap0 down"; return 1; }
    [ "$(rx_param rx_nodrv)" = 0 ] || { log "  light rebuild: rx has no driver"; return 1; }
}

clear_awdl() {
    [ -e /sys/class/net/awdl0 ] || return 0
    ip link set awdl0 down 2>/dev/null
    iw dev awdl0 del 2>/dev/null
}

# --- Liveness of a session that looks healthy -------------------------------
# A hung or frozen daemon leaves every interface in place. While a session is
# up the daemon logs a STATS line every 10 s and tx_action keeps rising
# (it beacons with nobody around); both stopping means the session is dead.
live_at=0; live_stats=""; live_tx=""; stale_strikes=0; tx_strikes=0
reset_liveness() { live_at=$(now); live_stats=""; live_tx=""; stale_strikes=0; tx_strikes=0; }
session_dead() {
    dead_reason=""
    [ $((t - live_at)) -ge "$LIVE_EVERY" ] || return 0
    live_at=$t
    stats=$(tail -c 16384 "$DAEMON_LOG" 2>/dev/null | grep -a 'STATS tx_action' | tail -n 1)
    if [ -z "$stats" ] || [ "$stats" = "$live_stats" ]; then
        stale_strikes=$((stale_strikes + 1))
        [ "$stale_strikes" -ge "$LIVE_STRIKES" ] && dead_reason="daemon has not reported for $((stale_strikes * LIVE_EVERY))s"
        return 0
    fi
    stale_strikes=0; live_stats=$stats
    tx=$(printf '%s\n' "$stats" | sed -n 's/.*STATS tx_action \([0-9]*\).*/\1/p')
    if [ -n "$tx" ] && [ "$tx" = "$live_tx" ]; then
        tx_strikes=$((tx_strikes + 1))
        [ "$tx_strikes" -ge "$LIVE_STRIKES" ] && dead_reason="radio stopped transmitting (tx_action stuck at $tx)"
    else
        tx_strikes=0
    fi
    live_tx=$tx
}

# --- App removed ------------------------------------------------------------
APP=com.owly.android
app_checked_at=0; app_gone_since=""
check_app() {
    [ $((t - app_checked_at)) -ge 60 ] || return 0
    app_checked_at=$t
    [ "$(getprop sys.boot_completed)" = 1 ] && [ -f "$MODDIR/bin/remove.sh" ] && [ -n "$(pm path android 2>/dev/null)" ] || return 0
    if [ -z "$(pm path --user 0 "$APP" 2>/dev/null)" ]; then
        [ -n "$app_gone_since" ] || app_gone_since=$t
        if [ $((t - app_gone_since)) -ge 90 ]; then
            log "app $APP was uninstalled; removing the service"
            setsid sh "$MODDIR/bin/remove.sh" gone </dev/null >/dev/null 2>&1 &
            exit 0
        fi
    else
        app_gone_since=""
    fi
}

# --- Channel ----------------------------------------------------------------
# Follows Wi-Fi and the app's busy marker (channel.sh). A change restarts the
# daemon, so it waits until the new channel has held for CHANNEL_STABLE seconds
# and no transfer is open. Leaving the idle channel 6 for a search or a send
# is the exception: that happens at the next poll.
channel_checked_at=0; channel_candidate=""; channel_since=0
check_channel() {
    busy=""
    [ "$CH" = 6 ] && airdrop_busy && busy=1
    [ -n "$busy" ] || [ $((t - channel_checked_at)) -ge "$CHANNEL_EVERY" ] || return 0
    channel_checked_at=$t
    want=$(wanted_channel)
    if [ "$want" = "$CH" ]; then channel_candidate=""; return 0; fi
    if [ -n "$busy" ] && [ "$want" != 6 ]; then
        channel_candidate=$want
    else
        if [ "$want" != "$channel_candidate" ]; then channel_candidate=$want; channel_since=$t; return 0; fi
        [ $((t - channel_since)) -ge "$CHANNEL_STABLE" ] || return 0
    fi
    airdrop_connection_open && return 0
    set -- $(wifi_link wlan0)
    wifi_desc="off"
    [ -n "${1:-}" ] && wifi_desc="$1 MHz"
    [ -n "${1:-}" ] && [ "${2:-0}" -gt 0 ] && wifi_desc="$1 MHz ${2} MHz wide"
    if stop_owly; then
        why=""; [ -n "$busy" ] && why="busy, "; [ "$want" = 6 ] && [ -n "${1:-}" ] && why="idle, "
        log "channel $CH -> $want (${why}Wi-Fi $wifi_desc)"
        CH=$want; channel_candidate=""
        rm -f "$MARK"; idle_start_at=0; last_rx=""
    else
        log "ERROR could not stop the daemon for a channel change"
    fi
}

# --- Start ------------------------------------------------------------------
# The daemon reads this to stay in shared (coexistence) mode.
: > "$S/coex-on"
rm -f "$S/channel-pin" "$S/policy-yield" "$S/policy-5ghz"
CH=$(wanted_channel)
for pid in $(pidof owly); do
    c=$(channel_of_exe "$(readlink "/proc/$pid/exe")")
    [ -n "$c" ] && CH=$c
done
log "watchdog started (channel $CH, Wi-Fi $(wifi_freq wlan0) MHz)"
was_wanted=""; held_for=""; idle_start_at=0; rebuilds=0; between_rounds=0; hold_since=""; last_rx=""; trim_at=0; nudge_at=0

rebuild_gap() {
    g=$MIN_GAP; n=1
    while [ "$n" -lt "$rebuilds" ] && [ "$g" -lt "$GAP_MAX" ]; do g=$((g * 2)); n=$((n + 1)); done
    [ "$g" -gt "$GAP_MAX" ] && g=$GAP_MAX
    echo "$g"
}

while true; do
    t=$(now)
    check_app
    check_channel
    if [ $((t - trim_at)) -ge 600 ]; then trim_at=$t; trim_logs; fi

    if [ "$(settings get system oshare_state 2>/dev/null)" != 1 ]; then
        if [ "$was_wanted" != no ]; then
            log "receiving off (oshare_state != 1)"
            was_wanted=no
            restore_tcp
        fi
        hold_since=""
        # The daemon still sends while receiving is off.
        if ! pidof owly >/dev/null 2>&1 && [ $((t - idle_start_at)) -ge "$MIN_GAP" ]; then
            idle_start_at=$t
            start_owly
        fi
        # A send with receiving off still needs the busy marker seen quickly.
        if airdrop_busy; then sleep "$POLL_ON"; else sleep "$POLL_OFF"; fi
        continue
    fi

    if [ "$was_wanted" != yes ]; then
        log "receiving on (channel $CH)"
        was_wanted=yes
        tune_tcp
        rm -f "$MARK"
        between_rounds=0
        reset_liveness
    fi

    rx_seen=$(rx_param wonder_rx)
    rx_delta=""
    [ -n "$last_rx" ] && [ "$rx_seen" != "$last_rx" ] && rx_delta=1
    last_rx=$rx_seen

    force=""
    if [ -f "$S/restart-request" ]; then rm -f "$S/restart-request"; force=1; fi

    bad=""
    if [ -n "$force" ]; then bad="restart requested by the app"
    elif [ ! -e /sys/class/net/wonder0 ]; then bad="no wonder0"
    elif [ ! -e /sys/class/net/wondertap0 ]; then bad="no wondertap0"
    elif [ "$(cat /sys/class/net/wondertap0/operstate 2>/dev/null)" != up ]; then bad="wondertap0 is down"
    elif [ ! -e /sys/class/net/awdl0 ]; then bad="no awdl0"
    elif ! pidof owly >/dev/null 2>&1; then bad="owly not running"
    else
        scan_log
        case "$LAST_SESSION" in
            *'session up as'*) session_dead; bad=$dead_reason ;;
            *) reset_liveness ;;
        esac
    fi

    if [ -z "$bad" ]; then
        between_rounds=0; hold_since=""
        if [ "$rebuilds" -gt 0 ] && [ $((t - $(cat "$MARK" 2>/dev/null || echo 0))) -ge "$GAP_RESET" ]; then rebuilds=0; fi
        case "$LAST_SESSION" in
            *'session up as'*) ;;
            *) if [ $((t - nudge_at)) -ge "$MIN_GAP" ]; then nudge_at=$t; nudge_session; fi ;;
        esac
        sleep "$POLL_ON"
        continue
    fi

    # Between two sessions the daemon briefly looks unhealthy; give it a moment.
    case "$force:$LAST_SESSION" in
        :*'session down'*)
            if pidof owly >/dev/null 2>&1 && [ "$between_rounds" -lt "$SESSION_GRACE" ]; then
                between_rounds=$((between_rounds + 1))
                sleep "$POLL_ON"; continue
            fi ;;
    esac

    # Frames are still arriving: a transfer may be running on a stack that only looks broken.
    if [ -n "$rx_delta" ] && [ -z "$force" ]; then
        [ -n "$hold_since" ] || { hold_since=$t; log "unhealthy ($bad) but frames are moving; holding off"; }
        if [ $((t - hold_since)) -lt "$RX_HOLD_MAX" ]; then sleep "$POLL_ON"; continue; fi
        log "traffic kept the watchdog off for $((t - hold_since))s; rebuilding anyway"
    fi
    hold_since=""

    gap=$((t - $(cat "$MARK" 2>/dev/null || echo 0)))
    hold=$(rebuild_gap)
    if [ "$gap" -lt "$hold" ] && [ -z "$force" ]; then
        [ "${held_for:-}" = "$bad" ] || { held_for=$bad; log "unhealthy ($bad); next restart in $((hold - gap))s"; }
        sleep "$POLL_ON"; continue
    fi
    held_for=""

    log "unhealthy ($bad); restarting the stack on channel $CH"
    echo "$t" > "$MARK"
    rebuilds=$((rebuilds + 1))
    last_rx=""
    reset_liveness

    if ! stop_owly; then
        log "ERROR owly will not stop; retrying later"
        sleep "$POLL_ON"; continue
    fi

    before=$(session_count)
    path=""
    case "$bad" in
        'restart requested'*|'daemon has not'*|'radio stopped'*) light=no ;;
        *) light=yes ;;
    esac
    if [ "$light" = yes ] && light_rebuild; then
        clear_awdl
        start_owly
        if wait_session 20 "$before"; then
            path=light
        else
            log "  light rebuild gave no session; reloading the radio"
            stop_owly || { sleep "$POLL_ON"; continue; }
        fi
    fi
    if [ -z "$path" ]; then
        if WONDER_CHANNEL=$CH sh "$MODDIR/bin/stack.sh" up >> "$LOG" 2>&1; then
            clear_awdl
            before=$(session_count)
            start_owly
            if wait_session 30 "$before"; then path=heavy; else log "ERROR radio reloaded but no session came up"; fi
        else
            log "ERROR radio bring-up failed (see radio.log); retrying in $(rebuild_gap)s"
        fi
    fi
    [ -n "$path" ] && log "owly up on channel $CH ($path; $(files); $(rx_summary))"
    sleep "$POLL_ON"
done
