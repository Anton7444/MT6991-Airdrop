"""Offline tests. Never invoke privileged scripts or load radio modules."""
from pathlib import Path
import subprocess
from zipfile import ZipFile

root = Path(__file__).resolve().parents[1]
radio = root / "app/src/main/radio"
for path in radio.glob("*.sh"):
    subprocess.run(["sh", "-n", path], check=True)
with ZipFile(radio.parent / "assets/radio-mt6991.zip") as archive:
    assert archive.testzip() is None
    for name in ("bin/owly-watch.sh", "bin/speed-watch.sh", "bin/stack.sh", "bin/remove.sh", "service.sh"):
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
""", text=True, check=True)
print("Low-rate recovery, idle and backoff checks passed")

# The pinned mode must stay on 149 during discovery, the Wi-Fi pause and restoration.
from tempfile import TemporaryDirectory
watch = (radio / "owly-watch.sh").read_text()
policy = watch[watch.index("PROFILE_6="):watch.index("# Leave the cgroups")]
with ZipFile(radio.parent / "assets/radio-mt6991.zip") as archive:
    assert {n.split("/")[1] for n in archive.namelist() if n.startswith("profiles/")} == {"6"}
with TemporaryDirectory() as folder:
    subprocess.run(["sh", "-eu"], cwd=folder, check=True, input="""
MODDIR=$PWD
STATE=$PWD
S=$PWD
mkdir -p profiles/6
touch profiles/6/owly coex-on
chmod +x profiles/6/owly
""" + policy + r"""
iw() { echo "   freq: 5240.0"; }
test "$(preferred_channel)" = 6
echo 149 >channel-pin
test "$(preferred_channel)" = 149
rm coex-on
test "$(preferred_channel)" = 149
touch coex-on
test "$(preferred_channel)" = 149
echo retired >channel-pin
test "$(preferred_channel)" = 149
echo 6 >channel-pin
test "$(preferred_channel)" = 6
""", text=True)
print("Passed fixed channel, pause, restoration and retired preference checks")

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
