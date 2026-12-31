"""Read numeric Quick Dictate timings over ADB. Run with python3 in Termux."""

import argparse
import math
import re
import statistics
import subprocess
import sys


def parse(lines):
    for line in lines:
        if re.fullmatch(r"SnapTiming (?:[a-zA-Z]+=-?\d+ *)+", line.strip()):
            yield {k: int(v) for k, v in re.findall(r"([a-zA-Z]+)=(-?\d+)", line)}


def distribution(rows, field, start=None):
    values = []
    for row in rows:
        origin = row.get(start, -1) if start else 0
        if row.get(field, -1) >= origin >= 0:
            values.append(row[field] - origin)
    values.sort()
    if not values:
        return "-"
    return (f"{statistics.median(values):.0f} ms median · "
            f"{values[math.ceil(.95 * len(values)) - 1]} ms p95 · n={len(values)}")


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
    provider = {1: "Gemini", 2: "Live", 3: "Groq", 4: "Offline"}.get(rows[-1].get("provider"), "Unknown")
    print(f"Beta {rows[-1].get('build', 18)} · {provider} · {len(rows)} samples · {copied} copies")
    print(f"Median ms   First audio {duration('firstAudio')}   Stop to copy {duration('copied')}")
    print(f"Key detection {duration('detect')}   Open mic {duration('allocated', 'allocStart')}")
    print(f"Live wait {duration('liveDone', 'liveEnd')}   Copy {duration('copied', 'recognized')}")
    print(f"Mic allocation   {distribution(rows, 'allocated', 'allocStart')}")
    print(f"Android startRecording   {distribution(rows, 'mic', 'startCall')}")
    print(f"First read   {distribution(rows, 'firstAudio', 'mic')}")
    if rows[-1].get("provider") == 2:
        turns = [r for r in rows if r.get("outcome") != 4 and r.get("localSilence") != 1]
        direct = [r for r in turns if r.get("copied", -1) >= 0 and r.get("liveErr") == 0
                  and max(r.get(k, -1) for k in ("batchStart", "groqStart", "fallback")) < 0]
        retries = [r for r in turns if r.get("batchStart", -1) >= 0]
        recovered = [r for r in retries if r.get("copied", -1) >= 0 and r.get("fallback", -1) < 0
                     and r["batchStart"] > r.get("groqStart", -1)]
        faults = sum(r.get("liveErr") == 1011 for r in turns)
        print(f"Live turns {len(turns)}   Direct copies {len(direct)}   1011 errors {faults}")
        if any("liveDroppedAt" in r for r in turns):
            drops = [r for r in turns if r.get("liveDroppedAt", -1) >= 0]
            print(f"Mid-recording disconnects {len(drops)}   Audio before drop {distribution(drops, 'liveDroppedAt')}")
        print(f"Gemini retry copies {len(recovered)}/{len(retries)}   Groq attempts {count('groqRetry', 1)}")
        print(f"Direct 30s+   {distribution([r for r in direct if r.get('audioMs', 0) >= 30000], 'copied')}")
        print(f"Gemini recovery   {distribution(recovered, 'copied')}")
        for code, name in ((1, 'Wi-Fi'), (2, 'Mobile'), (3, 'VPN'), (4, 'Other')):
            group = [r for r in turns if r.get("network") == code]
            if group:
                print(f"{name}   1011 errors {sum(r.get('liveErr') == 1011 for r in group)}/{len(group)}"
                      f"   Stop to copy {distribution(group, 'copied')}")
    if any("encodeStart" in r for r in rows):
        early = [r for r in rows if r.get("speculative") == 1]
        used = sum(r.get("batchStart", -1) >= 0 for r in early)
        print(f"Early encodes requested {len(early)}   Used for retry {used}")
        print(f"Encoding wall time   {distribution(rows, 'encodeDone', 'encodeStart')}")
        print(f"Encoder thread CPU   {distribution(rows, 'encodeCpu')}")
    if any(r.get("batchStart", -1) >= 0 for r in rows):
        print(f"Stop to batch upload {duration('batchStart')}   Batch request {distribution(rows, 'batchDone', 'batchStart')}")
    print(f"Live timeouts {count('liveErr', 12)}   Early retries {count('liveErr', 24)}")
    if any('tailMs' in r for r in rows):
        print(f"Quiet stops {count('tailMs', 0)}   Local silence {count('localSilence', 1)}")

    if any("outcome" in r for r in rows):
        empty = [r for r in rows if r.get("outcome") == 2]
        long_clips = [r for r in rows if r.get("audioMs", -1) >= 30_000]
        print(f"No words {len(empty)}   Failed {count('outcome', 3)}   Cancelled {count('outcome', 4)}")
        print(f"Ambient timeouts {count('liveErr', 25)}   Batch retries {count('batchRetry', 1)}")
        print(f"Press to handoff   {distribution(rows, 'handoff')}")
        if any("checkPosted" in row for row in rows):
            print(f"Stop to checkmark {distribution(rows, 'checkPosted')}")
        if any("pillOff" in row for row in rows):
            print(f"Stop to dismiss request {distribution(rows, 'pillOff')}")
        print(f"Stop to processing {distribution(rows, 'processing')}")
        print(f"Stop to close (no words)   {distribution(empty, 'closed')}")
        print(f"Stop to copy (30s+)   {distribution(long_clips, 'copied')}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--days", type=int, choices=range(1, 91), metavar="1-90",
                        help="Read all sessions within this many UTC days (Beta 29+)")
    parser.add_argument("--last", type=int, help="Keep only the last N results (default dump has 48)")
    args = parser.parse_args()
    if args.last is not None and args.last < 1:
        parser.error("--last must be positive")
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])
    service = "com.murmur.app.beta/com.murmur.app.DictationService"
    if args.days:
        service += f" --snap-days={args.days}"
    result = subprocess.run(adb + ["shell", f"dumpsys activity service {service} | grep 'SnapTiming '"],
                            stdout=subprocess.PIPE, text=True)
    rows = list(parse(result.stdout.splitlines()))
    if args.days and rows and any("age" not in row for row in rows):
        sys.exit("No dated archive in this dump. Check that Murmur Beta 29 or later is running.")
    if args.last:
        rows = rows[-args.last:]
    if not rows:
        sys.exit("No timings. Check ADB and finish a Quick Dictate session with the system alert.")
    groups = {}
    for row in rows:
        groups.setdefault((row.get("build", 18), row.get("provider", 0)), []).append(row)
    for key in sorted(groups):
        summary(groups[key])


if __name__ == "__main__":
    main()
