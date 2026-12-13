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
        assert archive.read(name) == (radio / Path(name).name).read_bytes(), name
    from struct import unpack_from
    mov = lambda reg, ch: (0x52800000 | reg | (ch << 5)).to_bytes(4, "little")
    for channel in (6,):
        profile = archive.read(f"profiles/{channel}/owly")
        assert profile[0x66068:0x6606C] == profile[0xD0308:0xD030C] == mov(0, channel), f"profile {channel}"
        assert profile[0x66238:0x6623C] == profile[0x11F208:0x11F20C] == mov(4, channel), f"profile {channel}"
        assert archive.read(f"profiles/{channel}/owly_coex.ko") == archive.read("owly_coex.ko")
    assert not any(n.startswith("profiles/48/") for n in archive.namelist()), "no 48 profile"
    for daemon in (archive.read("owly"), archive.read("profiles/6/owly")):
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
    ("TOP=", "TRICKLE=", "COLLAPSE=", "PROBE_GAP=", "PROBE_GAP_MAX=", "SAFE_IDX=", "HOLD=")))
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
mode=send; applied=old; trial=up; saved_channel=149; rsaved_channel=6; sample_at=105
reset_session
test "$mode:$applied:$trial:$saved_channel:$rsaved_channel:$sample_at" = "discover:::::"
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

# Exercise the real selection and switching code against simulated links.
watch = (radio / "owly-watch.sh").read_text()
policy = (radio / "channel.sh").read_text()
assert "svc wifi disable" not in watch
assert 'bin/channel.sh' in watch and 'bin/channel.sh' in (radio / "stack.sh").read_text()
guard = watch[watch.index("airdrop_connection_open()"):watch.index("light_rebuild()")]
guard = guard.replace("/proc/net/", "./")
switch = watch[watch.index("    enabled=0\n    wanted"):watch.index('    if [ "$enabled" = 0 ]; then')]
with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
MODDIR=$PWD
mkdir -p profiles/6
touch profiles/6/owly
chmod +x profiles/6/owly
""" + policy + guard + """
iw() { echo "   freq: $freq"; }
settings() { echo "$active"; }
wanted() { test "$active" = 1; }
active=1
cmd() { echo "WifiInfo: Frequency: ${fallback:-0} MHz"; }
freq=""; fallback=2412; test "$(wifi_freq)" = 2412
fallback=5240; test "$(wifi_freq)" = 5240
fallback=""
echo 6 >channel-pin
for freq in 2412 2437 2462 5180 5240.0 5500 5745 5805 5955 ""; do
    test "$(preferred_channel)" = 149
done
freq=5240; CH=6; MARK=mark
ss() { return 1; }
stop_owly() { echo stopped >>stops; }
log() { :; }
poll() {
""" + switch + """
}
touch tcp tcp6
echo "1: ABC:2242 DEF:FFFF 01" >tcp6
poll; test "$CH" = 6
echo "1: ABC:AAAA DEF:2243 01" >tcp6
poll; test "$CH" = 6
echo "1: ABC:2242 DEF:FFFF 0A" >tcp6
poll; test "$CH" = 149
active=0; poll; test "$CH" = 149
ss() { echo "ESTAB 0 0 [addr%awdl0]:443 [peer]:500"; }
poll; test "$CH" = 149
ss() { echo "ESTAB 0 0 [addr]:443 [peer]:500"; }
poll; test "$CH" = 6
active=1; poll; test "$CH" = 149
test "$(wc -l <stops)" = 3
rm profiles/6/owly; test "$(preferred_channel 0)" = 149

iw() {
    case "$3" in
        link) echo "   freq: 2412"; echo "   SSID: Home Wi-Fi" ;;
        info) echo "type managed" ;;
        scan) cat results ;;
        disconnect) echo "$2" >> releases ;;
    esac
}
ip() { echo 'default via 192.168.1.1'; }
wpa_cli() { echo "$4" > roam; echo OK; }
prefer_wifi_24 2412 5240
test "$(cat releases)" = wlan1
prefer_wifi_24 5240 2437
test "$(tail -1 releases)" = wlan0
ip() { :; }
prefer_wifi_24 2412 5240
test "$(wc -l <releases)" = 2
cat >results <<'SCAN'
BSS 00:11:22:33:44:55(on wlan0)
    last seen: 400 ms ago
    freq: 2412
    signal: -38.50 dBm
    SSID: Home Wi-Fi Plus
BSS 00:11:22:33:44:66(on wlan0)
    last seen: 90000 ms ago
    freq: 2412
    signal: -45.50 dBm
    SSID: Home Wi-Fi
SCAN
prefer_wifi_24 5240 ""
test ! -e roam
sed -i 's/90000/1000/' results
prefer_wifi_24 5240 ""
test "$(cat roam)" = 00:11:22:33:44:66
ss() { echo "ESTAB 0 0 [addr%awdl0]:443 [peer]:500"; }
rm roam
prefer_wifi_24 5240 ""
test ! -e roam
test "$(wc -l <releases)" = 2
""", text=True)
print("Passed active 149, idle release, dual Wi-Fi, same-SSID roam and transfer guards")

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

# Replay the opt-in and refusal paths with no network device or vendor command.
with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
S=$PWD
SEND_MARKER=$S/fast-send
""" + speed[speed.index("WIDE=$S/wide"):speed.index("start_send() {")] + """
note() { :; }
rate_of() { echo test; }
set_width() { width=$1; }
apply_rate() { last=$3; test "$3" = 0 || test "$accept" = 1; }
mode=send; chan=149; t=100; marker_fresh=1; idx=5; accept=1
echo sending >fast-send
apply_send_width; test "$width:$last" = 0:0
echo wide80 >fast-send
apply_send_width; test "$width:$last:$idx" = 2:2:5
idx=2; apply_send_width; test "$idx" = 2
marker_fresh=""; test "$(wanted_width)" = 0
marker_fresh=1; mode=discover; test "$(wanted_width)" = 0
mode=receive; test "$(wanted_width)" = 0
mode=send; chan=6; test "$(wanted_width)" = 0
chan=149; accept=0
apply_send_width; test "$width:$last" = 0:0
t=699; test "$(wanted_width)" = 0
t=700; test "$(wanted_width)" = 2
echo 1 >wide; test "$(wanted_width)" = 1
rm wide fast-send; test "$(wanted_width)" = 0
""", text=True)
print("Passed wide upload selection, stale marker, fallback and cooldown checks")

with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
NET=$PWD; mkdir -p wlan0/statistics
note() { echo "$*" >>samples; }
""" + speed[speed.index("sample_coexistence() {"):speed.index("start_send() {")] + """
marker_fresh=1; t=10; tx=5000000000
echo 6000000000 >wlan0/statistics/rx_bytes
sample_coexistence
t=15; tx=5075000000; echo 6000125000 >wlan0/statistics/rx_bytes
sample_coexistence
grep -q 'wlan0_rx=25000 B/s awdl0_tx=15000000 B/s' samples
t=20; tx=0; sample_coexistence
t=25; marker_fresh=""; sample_coexistence
t=30; marker_fresh=1; sample_coexistence
test "$(wc -l <samples)" -eq 1
""", text=True)
assert download_mbps("6000000000", "6000062500", 5) == 0.1
assert download_mbps("6000000000", "10", 5) == "NA"
assert download_mbps("NA", "10", 5) == "NA"
print("Passed concurrent counter, reset and transfer boundary checks")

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
test "$1 $2 $3" = "wonder0 1 5745" || exit 1
echo "$4" >>calls
SH
chmod +x bin/speed-vcmd
note() { echo "$*" >>log; }
iw() { echo "Interface wonder0 channel $channel ($freq MHz), width: $actual MHz, center1: 5775 MHz"; }
""" + speed[speed.index("WIDE=$S/wide"):speed.index("apply_send_width() {")] + """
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
