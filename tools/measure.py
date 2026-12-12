"""Run with python3 tools/measure.py SECONDS > samples.csv on an adb host.
Use wireless adb with the charger unplugged. Measure idle and active separately.
Interface traffic includes protocol overhead. Battery readings cover the whole device.
"""
import csv
import subprocess
import sys
import time

def main(seconds):
    if seconds <= 0:
        raise SystemExit("Duration must be positive")
    writer = csv.writer(sys.stdout)
    writer.writerow(["elapsed_s", "tx_bytes", "rx_bytes", "charge_counter_uAh", "current_uA"])
    start = time.monotonic()
    while True:
        out = subprocess.check_output(["adb", "shell",
            "for f in /sys/class/net/awdl0/statistics/{tx,rx}_bytes /sys/class/power_supply/battery/{charge_counter,current_now}; do cat $f 2>/dev/null || echo NA; done"],
            text=True, timeout=10).split()
        if len(out) != 4:
            raise SystemExit("Unexpected device response")
        elapsed = time.monotonic() - start
        writer.writerow([round(elapsed, 3), *out])
        sys.stdout.flush()
        if elapsed >= seconds:
            return
        time.sleep(min(5, seconds - elapsed))

if __name__ == "__main__":
    main(int(sys.argv[1]))
