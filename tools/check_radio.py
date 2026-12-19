"""Offline tests. Never invoke privileged scripts or load radio modules."""
from pathlib import Path
import subprocess
from zipfile import ZipFile
from measure import download_mbps

root = Path(__file__).resolve().parents[1]
radio = root / "app/src/main/radio"
for path in radio.glob("*.sh"):
    subprocess.run(["sh", "-n", path], check=True)
with ZipFile(radio.parent / "assets/radio-mt6991.zip") as archive:
    assert archive.testzip() is None
    for name in ("bin/channel.sh", "bin/owly-watch.sh", "bin/speed-watch.sh", "bin/stack.sh", "bin/remove.sh", "service.sh"):
        source = (radio / Path(name).name).read_bytes().replace(b"\r\n", b"\n")
        assert archive.read(name) == source, name
        assert b"\r\n" not in archive.read(name), name
    stack = archive.read("bin/stack.sh")
    assert b"OPD2508|PKT110|PLB110|PLC110" in stack, "PLC110 model check"
    assert b"interface add awdl0" not in stack, "the daemon creates awdl0 as its TAP"
    assert b"owly_coex.ko" in archive.read("bin/owly-watch.sh"), "load owly_coex without the daemon build-id gate"
    from struct import unpack_from
    mov = lambda reg, ch: (0x52800000 | reg | (ch << 5)).to_bytes(4, "little")
    for channel in (6, 44):
        profile = archive.read(f"profiles/{channel}/owly")
        assert profile[0x66068:0x6606C] == profile[0xD0308:0xD030C] == mov(0, channel), f"profile {channel}"
        assert profile[0x66238:0x6623C] == profile[0x11F208:0x11F20C] == mov(4, channel), f"profile {channel}"
        assert archive.read(f"profiles/{channel}/owly_coex.ko") == archive.read("owly_coex.ko")
    assert not any(n.startswith("profiles/48/") for n in archive.namelist()), "no 48 profile"
    for daemon in (archive.read("owly"), archive.read("profiles/6/owly"), archive.read("profiles/44/owly")):
        # An iPhone answers /Ask only after its owner taps Accept (see patient_ask).
        assert unpack_from("<QQ", daemon, 0x648480) == (16, 120), "ask timeout"
        # Gallery files go out through links into shared storage (see shared_storage_outbox).
        assert daemon[0x20C1DC:0x20C1E4] == bytes.fromhex("00441d91a1018052"), "outbox patch"
        assert daemon[0x20C1EC:0x20C1F0] == daemon[0x20C208:0x20C20C] == bytes.fromhex("03008052"), "outbox patch"
    assert archive.read("bin/speed-vcmd") == (radio / "speed-vcmd.bin").read_bytes()
# These Android paths must work without flock or an exact uname build ID.
for name in ("install.sh", "remove.sh", "service.sh", "stack.sh"):
    script = (radio / name).read_text()
    assert "flock -n 9" not in script, name
    assert "Unsupported kernel" not in script, name
print("Radio archive and script checks passed")

# Exercise only the rate decision with a fake clock and fake probe. No radio commands.
speed = (radio / "speed-watch.sh").read_text()
judge = speed[speed.index("judge() {"):speed.index("\nwhile :; do", speed.index("judge() {"))]
constants = "\n".join(line for line in speed.splitlines() if line.startswith(
    ("TOP=", "TRICKLE=", "COLLAPSE=", "PROBE_GAP=", "PROBE_GAP_MAX=", "SAFE_IDX=", "HOLD=", "WIDE_PROVEN=")))
subprocess.run(["sh", "-eu"], input=constants + "\n" + judge + r"""
note() { :; }
reset_window() { :; }
try_step() { trial=$2; trial_from=$idx; ref=$3; idx=$1; }
idx=0; trial=""; marker_fresh=1; hold_until=0; best=0; probe_at=15; probe_gap=$PROBE_GAP
t=14; judge 275000; test "$idx" = 0
t=15; judge 0; test "$idx" = 0
judge 275000; test "$idx" = 1 && test "$trial" = up
t=19; judge 260000; test "$idx" = 0
t=20; judge 275000; test "$idx" = 0
t=55; judge 275000; test "$idx" = 1
t=59; judge 550000; test "$idx" = 1 && test -z "$trial"
# Observed downshift at 269 kB/s to 168 kB/s. The old controller could stall on step 1.
t=62; judge 269000; test "$idx:$trial" = 0:down
t=67; judge 168000; test "$idx" = 1
t=71; judge 0; test "$idx" = 1
t=75; judge 275000; test "$idx:$trial" = 2:up
t=79; judge 766000; test "$idx:$trial" = 2:
t=83; judge 800000; test "$idx" = 2
t=96; judge 850000; test "$idx:$trial" = 3:up
t=100; judge 620000; test "$idx" = 2
t=103; judge 290000; test "$idx:$trial" = 1:down
t=107; judge 200000; test "$idx" = 2
t=111; judge 280000; test "$idx:$trial" = 2:
# Even if backoff ends after the downshift hold, an upward probe gets a turn.
t=140; judge 12500; test "$idx:$trial" = 3:up
t=144; judge 100000; test "$idx:$trial" = 3:
idx=0; t=160; judge 12500; test "$idx:$trial" = 1:up
t=164; judge 1000; test "$idx:$trial" = 0:
t=170; judge 12500; test "$idx:$trial" = 0:
# Steady 100 kB/s at the top and bottom must not rule out intermediate rates.
idx=$TOP; hold_until=0; best=0
t=180; judge 100000; test "$idx:$trial" = 1:down
t=184; judge 99000; test "$idx:$trial:$trial_from" = 2:down:5
t=188; judge 105000; test "$idx:$trial:$trial_from" = 3:down:5
t=192; judge 4250000; test "$idx:$trial" = 3:
idx=$TOP; t=200; judge 100000; test "$idx" = 1
t=204; judge 0; test "$idx:$trial" = 5:
# A fast send that dips for one window near its end keeps the top rate; two dips step down once.
idx=$TOP; trial=""; hold_until=0; best=35000000; drop_n=0; probe_at=999
t=300; judge 9000000; test "$idx:$trial" = 5:
t=303; judge 30000000; test "$idx:$trial" = 5:
t=306; judge 8000000; test "$idx:$trial" = 5:
t=309; judge 7000000; test "$idx:$trial" = 4:down
# A failed upward probe waits at most PROBE_GAP_MAX before the next one.
idx=4; trial=up; trial_from=3; ref=10000000; probe_gap=$PROBE_GAP_MAX
t=320; judge 10000000; test "$idx" = 3 && test "$probe_at" -le $((320 + PROBE_GAP_MAX))
""", text=True, check=True)
print("Low-rate recovery, idle and backoff checks passed")

from tempfile import TemporaryDirectory
with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input=constants + "\n" + judge + """
SEND_MARKER=$PWD/fast-send
t=100; marker_fresh=""; tx_rate=100000; rx_rate=1000; recv_until=0; send_until=0
track_send; test "$send_until" = 0
t=101; track_send; test "$send_until" = 111
t=102; rx_rate=1000000; recv_until=107; track_send; test "$send_until" = 0
reset_session
t=103; tx_rate=12500; track_send; test "$send_until" = 0
t=104; tx_rate=0; track_send
t=105; tx_rate=12500; track_send; test "$send_until" = 0
t=106; track_send; test "$send_until" = 116
mode=send; applied=old; trial=up; saved_channel=149; rsaved_channel=6
reset_session
test "$mode:$applied:$trial:$saved_channel:$rsaved_channel" = "discover::::"
test "$send_until:$recv_until:$tx_rate:$rx_rate" = "0:0:0:0"
# A fresh app marker starts a slow large transfer immediately, including
# before the first byte counter update. Ignore broken, stale and future files.
read_send_marker; test -z "$marker_fresh"
echo sending >fast-send; modified=$(stat -c %Y fast-send)
t=$((modified - 1)); read_send_marker; test -z "$marker_fresh"
t=$modified; read_send_marker; track_send; test "$send_until" = "$((t + 10))"
t=$((modified + 29)); read_send_marker; test -n "$marker_fresh"
t=$((modified + 30)); read_send_marker; test -z "$marker_fresh"
echo invalid >fast-send; t=$(stat -c %Y fast-send); read_send_marker; test -z "$marker_fresh"
""", text=True)
print("Passed slow sends, ACK isolation, session reset and marker expiry")

# Exercise the real channel policy and switching code against simulated links.
watch = (radio / "owly-watch.sh").read_text()
policy = (radio / "channel.sh").read_text()
import re
for banned in ("svc wifi disable", "prefer_wifi_24", "wpa_cli", r"iw dev \S+ disconnect", "cmd wifi "):
    assert not re.search(banned, watch + policy), banned
assert 'bin/channel.sh' in watch and 'bin/channel.sh' in (radio / "stack.sh").read_text()
guard = watch[watch.index("airdrop_connection_open()"):watch.index("rx_param()")]
guard = guard.replace("/proc/net/", "./")
check = watch[watch.index("channel_checked_at=0;"):watch.index("# --- Start")]
with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
MODDIR=$PWD
APP_FILES=$PWD
touch idle-5ghz
mkdir -p profiles/6 profiles/44
touch profiles/6/owly profiles/44/owly
chmod +x profiles/6/owly profiles/44/owly
""" + policy + guard + check + """
# iw dev <if> info prints "channel N (F MHz), width: W MHz, center1: C MHz" for a connected station.
iw() {
    case "$2" in
        wlan0) [ -n "$w0" ] && echo "	channel 0 ($w0), width: $wd0 MHz, center1: $c0 MHz" ;;
        wlan1) [ -n "$w1" ] && echo "	channel 0 ($w1), width: $wd1 MHz, center1: $c1 MHz" ;;
    esac
    return 0
}
w0=""; w1=""; wd0=0; wd1=0; c0=0; c1=0
pick() { w0=$1; wd0=${2:-0}; c0=${3:-0}; preferred_channel; }
test "$(pick '')" = 149                      # no Wi-Fi
test "$(pick '2412 MHz' 20 2412)" = 149       # 2.4 GHz
test "$(pick '5955 MHz' 160 6025)" = 149      # 6 GHz
test "$(pick '5240 MHz' 80 5210)" = 44        # the owner's ch 48 at 80 MHz
test "$(pick '5240 MHz' 40 5230)" = 44        # 44+48
test "$(pick '5240 MHz' 20 5240)" = 6         # 48 alone: no shared block
test "$(pick '5180 MHz' 0 0)" = 44            # width unknown: 80 MHz assumed
test "$(pick '5745 MHz' 80 5775)" = 149
test "$(pick '5805 MHz' 80 5775)" = 149       # 161, same block as 149
test "$(pick '5500 MHz' 80 5530)" = 6         # DFS
test "$(pick '5825 MHz' 20 5825)" = 6         # 165
w1='5745 MHz'; wd1=80; c1=5775
test "$(pick '5240 MHz' 80 5210)" = 6         # two 5 GHz links on different blocks
test "$(pick '2412 MHz' 20 2412)" = 149
w1=""
rm profiles/44/owly; test "$(pick '5240 MHz' 80 5210)" = 149   # an old package without the 44 profile
touch profiles/44/owly; chmod +x profiles/44/owly
test "$(daemon_for 44)" = "$PWD/profiles/44/owly"
test "$(daemon_for 149)" = "$PWD/owly"
test "$(channel_of_exe /data/adb/o13/profiles/44/owly)" = 44
test "$(channel_of_exe /data/adb/o13/owly)" = 149

# Switching: the new channel must hold CHANNEL_STABLE seconds and no transfer may be open.
CHANNEL_EVERY=10; CHANNEL_STABLE=20; MARK=mark
log() { :; }
stop_owly() { echo stopped >>stops; }
ss() { return 1; }
touch tcp tcp6
CH=149; w0='5240 MHz'; wd0=80; c0=5210
t=100; check_channel; test "$CH" = 149
t=105; check_channel; test "$CH" = 149       # within CHANNEL_EVERY
t=110; check_channel; test "$CH" = 149       # held 10 s
echo "1: ABC:2242 DEF:FFFF 01" >tcp6
t=130; check_channel; test "$CH" = 149       # held, but a transfer is open
echo "1: ABC:2242 DEF:FFFF 0A" >tcp6
t=140; check_channel; test "$CH" = 44
test "$(wc -l <stops)" = 1
# A short roam does not flap the channel.
w0='5745 MHz'; c0=5775
t=150; check_channel; w0='5240 MHz'; c0=5210
t=160; check_channel; t=170; check_channel; t=200; check_channel
test "$CH" = 44; test "$(wc -l <stops)" = 1

# Idle next to 5 GHz Wi-Fi: AirDrop waits on 6; busy: the shared channel at once.
rm idle-5ghz
test "$(wanted_channel)" = 6
touch airdrop-busy; test "$(wanted_channel)" = 44
touch -d '@'$(( $(date +%s) - 60 )) airdrop-busy; test "$(wanted_channel)" = 6   # stale marker
touch idle-5ghz; test "$(wanted_channel)" = 44; rm idle-5ghz
w0=""; test "$(wanted_channel)" = 149                                           # no Wi-Fi: nothing to share
w0='2412 MHz'; wd0=20; c0=2412; test "$(wanted_channel)" = 149
w0='5240 MHz'; wd0=80; c0=5210
t=210; check_channel; test "$CH" = 44
t=220; check_channel; test "$CH" = 44
t=230; check_channel; test "$CH" = 6          # idle held CHANNEL_STABLE
test "$(wc -l <stops)" = 2
touch airdrop-busy
t=232; check_channel; test "$CH" = 44         # a search or send moves at the next poll
test "$(wc -l <stops)" = 3
echo "1: ABC:2242 DEF:FFFF 01" >tcp6
CH=6; t=234; check_channel; test "$CH" = 6    # but never under an open transfer
echo "1: ABC:2242 DEF:FFFF 0A" >tcp6
""", text=True)
print("Passed channel policy (same block, DFS, 2.4/6 GHz, dual Wi-Fi), idle on 2.4 GHz and switching")

receive = speed[speed.index("start_receive()"):speed.index("# One finished measurement window at the current rate")]
track = speed[speed.index("track_receive()"):speed.index("while :; do", speed.index("track_receive()"))]
limits = "\n".join(line for line in speed.splitlines() if line.startswith(("RX_MIN=", "RECV_TOP=", "SETTLE=", "REMEMBER=")))
subprocess.run(["sh", "-eu"], check=True, input=limits + "\n" + receive + track + """
note() { :; }
chan=6; t=1000; tx_rate=500; rx_rate=12500; recv_until=0
track_receive; test "$recv_until" = 0
rx_rate=0; track_receive
rx_rate=12500; track_receive; test "$recv_until" = 0
t=1001; track_receive; test "$recv_until" = 1006
start_receive; judge_receive 12500; test "$ridx" = 1
judge_receive 12000; test "$ridx" = 0
end_receive; chan=149; start_receive; test -z "$rdone"
judge_receive 12500; judge_receive 30000; test "$ridx" = 1
end_receive; chan=6; start_receive; test "$ridx" = 0
""", text=True)
print("Passed 0.1 Mbps AWDL receive, ACK rollback and channel isolation")

# Replay width selection and refusal paths with no network device or vendor command.
with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
S=$PWD
""" + speed[speed.index("WIDE=$S/wide"):speed.index("# One line per send")] + """
note() { :; }
rate_of() { echo test; }
set_width() { width=$1; }
apply_rate() { last=$3; test "$3" = 0 || test "$accept" = 1; }
wifi_link() { echo $link; }
link=""; test "$(allowed_width)" = 2                 # no Wi-Fi
link="2412 20 2412"; test "$(allowed_width)" = 2     # Wi-Fi on 2.4 GHz
link="5240 80 5210"; test "$(allowed_width)" = 2
link="5240 40 5230"; test "$(allowed_width)" = 1
link="5240 0 0"; test "$(allowed_width)" = 2
echo 0 >wide; test "$(allowed_width)" = 0; rm wide
mode=send; chan=44; t=100; idx=5; accept=1; send_bw=2
apply_send_width; test "$width:$last:$idx" = 2:2:5
mode=discover; test "$(wanted_width)" = 0
mode=receive; test "$(wanted_width)" = 0
mode=send; chan=6; test "$(wanted_width)" = 0
chan=149; test "$(wanted_width)" = 2
accept=0; apply_send_width; test "$width:$last" = 0:0
t=699; test "$(wanted_width)" = 0
t=700; test "$(wanted_width)" = 2
send_bw=1; test "$(wanted_width)" = 1
""", text=True)
print("Passed 80 MHz selection from Wi-Fi's width, refusal and cooldown checks")

with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
NET=$PWD; mkdir -p wlan0/statistics
note() { echo "$*" >>samples; }
width_name() { echo 80MHz; }
""" + speed[speed.index("low9() {"):speed.index("counter() {")] + speed[speed.index("wifi_rx_bytes()"):speed.index("start_send() {")] + """
echo 6000000000 >wlan0/statistics/rx_bytes
t=10; send_t0=10; send_tx0=$(low9 5000000000); send_wifi0=$(wifi_rx_bytes); best=40000000; idx=5; chan=44; width=2
t=20; tx9=$(low9 5350000000); echo 6000250000 >wlan0/statistics/rx_bytes
send_summary
grep -q 'send 10s: awdl 35000 kB/s avg, peak 40000 kB/s, step 5, 80MHz on ch 44; Wi-Fi rx 25 kB/s' samples
t=21; send_t0=21; send_summary; test "$(wc -l <samples)" -eq 1
""", text=True)
assert download_mbps("6000000000", "6000062500", 5) == 0.1
assert download_mbps("6000000000", "10", 5) == "NA"
assert download_mbps("NA", "10", 5) == "NA"
print("Passed per-send summary across counter wrap")

assert "set power_save" not in speed and "station_awake" not in speed
print("No station power-save control in the bundled watcher")

# Simulate an MT6991 upload, including stale 20 MHz reports, channel resets,
# interface recreation and cancellation. The fake command only records widths.
with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
S=$PWD; NET=$PWD; MODDIR=$PWD; OUT=$PWD/log; SEND_MARKER=$PWD/marker
mkdir bin wonder0
echo 17 >wonder0/ifindex
cat >bin/speed-vcmd <<'SH'
#!/bin/sh
test "$1 $2 $3" = "wonder0 1 $FREQ" || exit 1
echo "$4" >>calls
SH
chmod +x bin/speed-vcmd
note() { echo "$*" >>log; }
iw() { echo "Interface wonder0 channel $channel ($freq MHz), width: $actual MHz, center1: 5775 MHz"; }
""" + speed[speed.index("WIDE=$S/wide"):speed.index("apply_send_width() {")] + """
export FREQ=5745
session=17:ok; t=100; chan=149; channel=149; freq=5745; actual=20
set_width 2
t=105; set_width 2
actual=80
while [ "$t" -lt 175 ]; do t=$((t+1)); set_width 2; done
test "$(cat calls)" = 2
test "$confirmed_width" = 2
actual=20; t=180; set_width 2
t=185; set_width 2
test "$(wc -l <calls)" = 2
actual=80; t=190; set_width 2
set_width 0
test "$(tail -1 calls)" = 0
test "$(wc -l <calls)" = 3
set_width 2; test "$width" = 2
test "$(wc -l <calls)" = 3
echo 23 >wonder0/ifindex
! set_width 0
session=23:ok; channel=6; freq=2437
! set_width 0
test "$(wc -l <calls)" = 3
""", text=True)
print("Passed native 149 width readback, drift, cancellation and interface guards")

with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
S=$PWD; NET=$PWD; MODDIR=$PWD; OUT=$PWD/log
mkdir bin wonder0; echo 17 >wonder0/ifindex
printf '#!/bin/sh\\ntest "$1 $2 $3" = "wonder0 1 5220" || exit 1\\necho "$4" >>calls\\n' >bin/speed-vcmd
chmod +x bin/speed-vcmd
note() { :; }
iw() { echo "Interface wonder0 channel 44 (5220 MHz), width: $actual MHz, center1: 5210 MHz"; }
""" + speed[speed.index("WIDE=$S/wide"):speed.index("apply_send_width() {")] + """
session=17:ok; t=100; chan=44; actual=20
set_width 2; test "$(cat calls)" = 2
actual=80; t=110; set_width 2; test "$confirmed_width" = 2
""", text=True)
print("Passed channel 44 width request")
