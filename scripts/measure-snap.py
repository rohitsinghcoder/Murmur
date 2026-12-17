"""Read numeric Quick Dictate timings over ADB. Run with python3 in Termux."""

import argparse
import re
import statistics
import subprocess
import sys


def parse(lines):
    for line in lines:
        if re.fullmatch(r"SnapTiming (?:[a-zA-Z]+=-?\d+ *)+", line.strip()):
            yield {k: int(v) for k, v in re.findall(r"([a-zA-Z]+)=(-?\d+)", line)}


def summary(rows):
    def duration(end, start=None):
        values = []
        for row in rows:
            origin = row.get(start, -1) if start else 0
            if row.get(end, -1) >= origin >= 0:
                values.append(row[end] - origin)
        return f"{statistics.median(values):.0f}" if values else "-"

    def count(field, value):
        return sum(r.get(field) == value for r in rows)

    copied = sum(r.get("copied", -1) >= 0 for r in rows)
    print(f"Beta {rows[-1].get('build', 18)} · {len(rows)} samples · {copied} copies")
    print(f"Median ms   First audio {duration('firstAudio')}   Stop to copy {duration('copied')}")
    print(f"Key detection {duration('detect')}   Open mic {duration('allocated', 'allocStart')}")
    print(f"Live wait {duration('liveDone', 'liveEnd')}   Copy {duration('copied', 'recognized')}")
    print(f"Live timeouts {count('liveErr', 12)}   Early retries {count('liveErr', 24)}")
    if any('tailMs' in r for r in rows):
        print(f"Quiet stops {count('tailMs', 0)}   Local silence {count('localSilence', 1)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--last", type=int, choices=range(1, 49), metavar="1-48", default=48)
    args = parser.parse_args()
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])
    service = "com.murmur.app.beta/com.murmur.app.DictationService"
    result = subprocess.run(adb + ["shell", f"dumpsys activity service {service} | grep 'SnapTiming '"],
                            stdout=subprocess.PIPE, text=True)
    rows = list(parse(result.stdout.splitlines()))[-args.last:]
    if not rows:
        sys.exit("No timings. Check ADB and finish a Quick Dictate session with the system alert.")
    for build in sorted({r.get("build", 18) for r in rows}):
        summary([r for r in rows if r.get("build", 18) == build])


if __name__ == "__main__":
    main()
