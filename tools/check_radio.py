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
