"""Offline tests. Never invoke privileged scripts or load radio modules."""
from pathlib import Path
import re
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
    for name in ("wonder", "mtk_wonder_dev"):
        version = re.search(rb"vermagic=([^ ]+)", archive.read(f"kernel/{name}.ko"))[1]
        assert version.startswith(b"6.6.118-android15-8-") and version.endswith(b"-4k")
# Execute only the release gate, substituting uname without touching a real radio.
for script in ("service", "install", "stack"):
    source = (radio / f"{script}.sh").read_text()
    gate = source[source.index("release=$(uname -r)"):]
    gate = gate[:gate.index("esac") + 4]
    for release, expected in [
        (version.decode(), 0),
        ("6.6.118-android15-8-g9bc34d5b0c79-abogki537459655-4k", 0),
        ("6.6.118-android15-80-test-4k", 2),
        ("6.6.118-android15-8-test-16k", 2),
        ("6.6.119-android15-8-test-4k", 2),
        ("6.6.118-android15-8--4k", 2),
    ]:
        result = subprocess.run(["sh", "-c", 'uname() { echo "$fixture"; }\n' + gate],
                                env={"fixture": release}, capture_output=True)
        assert result.returncode == expected, (script, release, result)
stack = (radio / "stack.sh").read_text()
assert "kptr_restrict" not in stack and "PRIV_OFFSET" not in stack
installer = (radio / "install.sh").read_text()
assert installer.index('stack.sh" check') < installer.index("STOPPED=1")
for name in ("owly-watch", "remove"):
    script = (radio / f"{name}.sh").read_text()
    logic = script[script.index("packages=$(pm"):].split('[ "$?" = 1 ]')[0] + '[ "$?" = 1 ]'
    for output, code, missing in [
        ("", 0, False), ("package:android", 1, False),
        ("package:android\nException", 0, False),
        ("package:android\npackage:com.owly.android", 0, False),
        ("package:android\npackage:com.example", 0, True),
    ]:
        result = subprocess.run(["sh", "-c", 'APP=com.owly.android\npm() { echo "$listing"; return "$rc"; }\ncheck() {\n' + logic + '\n}\ncheck'],
                                env={"listing": output, "rc": str(code), "PATH": "/bin:/usr/bin"})
        assert result.returncode == int(not missing), (name, output)
print("Radio archive, kernel guards and package detection passed")
