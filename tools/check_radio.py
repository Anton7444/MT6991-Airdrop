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
    assert archive.read("bin/speed-vcmd") == (radio / "speed-vcmd.bin").read_bytes()
# These Android paths must work without flock or an exact uname build ID.
for name in ("install.sh", "remove.sh", "service.sh", "stack.sh"):
    script = (radio / name).read_text()
    assert "flock -n 9" not in script, name
    assert "Unsupported kernel" not in script, name
print("Radio archive and script checks passed")
