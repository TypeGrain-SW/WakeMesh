#!/usr/bin/env python3
"""Pilot metrics (RFC section 22) from the diaries of one or more devices. See README.md."""
from __future__ import annotations

import argparse
import math
import sys
from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path

LATE_LIMIT_MS = 3_000
STOP_LIMIT_MS = 2_000
GAP_MS = 3 * 3_600_000
# A timer may still fire or be explained a little after its time.
DUE_GRACE_MS = 60_000
OUTCOMES = {"ring", "stop", "snooze", "closed", "off", "left-group"}


@dataclass(frozen=True)
class Entry:
    utc: int
    event: str
    data: dict[str, str]

    def number(self, key: str) -> int | None:
        value = self.data.get(key, "")
        return int(value) if value.lstrip("-").isdigit() else None


def parse(lines: Iterable[str]) -> tuple[list[Entry], int]:
    """Entries in the order of writing, and the number of lines that are not readable."""
    entries, broken = [], 0
    for line in lines:
        fields = line.split()
        if len(fields) < 4 or not fields[0].isdigit() or any("=" not in field for field in fields[4:]):
            broken += 1
            continue
        entries.append(Entry(int(fields[0]), fields[3], dict(field.split("=", 1) for field in fields[4:])))
    return entries, broken


def read(path: Path) -> tuple[list[Entry], int]:
    files = sorted(path.glob("*.log")) if path.is_dir() else [path]
    if not files:
        raise OSError(f"no diary in {path}")
    return parse(line for file in files for line in file.read_text(encoding="utf-8").splitlines())


def percentile(values: list[int], share: float) -> int:
    """Nearest rank: always a value that was really measured."""
    return sorted(values)[max(0, math.ceil(share * len(values)) - 1)]


def summary(values: list[int], limit: int) -> str:
    if not values:
        return "no data"
    p95 = percentile(values, 0.95)
    verdict = "within" if p95 <= limit else "OVER"
    return f"n={len(values)} p50={percentile(values, 0.5)} p95={p95} p99={percentile(values, 0.99)} max={max(values)} ms, {verdict} {limit} ms"


def key(entry: Entry) -> tuple[str | None, str | None]:
    return entry.data.get("occ"), entry.data.get("round")


def ring_delays(entries: list[Entry]) -> tuple[list[int], int]:
    """From the planned time to the first movement of the player, and the rings without it."""
    delays, mute = [], 0
    for index, ring in enumerate(entries):
        due = ring.number("due")
        if ring.event != "ring" or due is None:
            continue
        sound = next((e for e in entries[index:] if e.event == "sound" and key(e) == key(ring)), None)
        if sound is None:
            mute += 1
        else:
            delays.append(abs(sound.utc - due))
    return delays, mute


def unexplained(entries: list[Entry]) -> list[Entry]:
    """Timers whose time has passed without a ring or any other outcome on this device."""
    if not entries:
        return []
    end = max(entry.utc for entry in entries)
    missing = []
    for index, armed in enumerate(entries):
        due = armed.number("due")
        if armed.event != "armed" or due is None or due + DUE_GRACE_MS > end:
            continue
        later = [e for e in entries[index + 1:] if e.event == "left-group" or e.data.get("occ") == armed.data.get("occ")]
        if not any(e.event in OUTCOMES or e.event in ("armed", "arm-failed") for e in later):
            missing.append(armed)
    return missing


def gaps(entries: list[Entry]) -> list[int]:
    """The process writes every hour while it lives, so a long pause means that it did not or that the device slept."""
    times = [entry.utc for entry in entries]
    return [after - before for before, after in zip(times, times[1:]) if after - before >= GAP_MS]


def stop_delays(diaries: dict[str, list[Entry]]) -> tuple[list[int], int]:
    """From Stop on one device to the silence on another, and the Stops that a ringing device has never got."""
    own = {name: {e.data.get("self") for e in entries if e.event == "open"} for name, entries in diaries.items()}
    delays, lost = [], 0
    for name, entries in diaries.items():
        pressed = [e for e in entries if e.event == "stop" and e.data.get("by") in own[name]]
        for stop in pressed:
            for other, heard in diaries.items():
                if other == name or not rings_at(heard, stop):
                    continue
                silent = silence_after(heard, stop)
                if silent is None:
                    lost += 1
                else:
                    delays.append(max(0, silent - stop.utc))
    return delays, lost


def rings_at(entries: list[Entry], stop: Entry) -> bool:
    """Whether the sound was on when Stop was pressed elsewhere."""
    state = False
    for entry in entries:
        if entry.utc > stop.utc:
            break
        if entry.data.get("occ") == stop.data.get("occ") and entry.event in ("sound", "silent"):
            state = entry.event == "sound"
    return state


def silence_after(entries: list[Entry], stop: Entry) -> int | None:
    taken = next((i for i, e in enumerate(entries) if e.event == "stop" and e.data.get("msg") == stop.data.get("msg")), None)
    if taken is None:
        return None
    return next((e.utc for e in entries[taken:] if e.event == "silent" and e.data.get("occ") == stop.data.get("occ")), None)


def report(diaries: dict[str, list[Entry]], broken: dict[str, int]) -> tuple[list[str], bool]:
    """The text, and whether something needs an explanation."""
    lines, problems = [], False
    for name, entries in diaries.items():
        counts = defaultdict(int)
        for entry in entries:
            counts[entry.event] += 1
        delays, mute = ring_delays(entries)
        missing = unexplained(entries)
        pauses = gaps(entries)
        lines += [
            f"{name}: " + ", ".join(f"{event} {counts[event]}" for event in sorted(counts)),
            f"  planned time to sound: {summary(delays, LATE_LIMIT_MS)}",
            f"  rings without sound: {mute}, timers without outcome: {len(missing)}, closed without Stop: {counts['closed']}",
            f"  pauses over 3 h: {len(pauses)}, longest {max(pauses, default=0) // 60_000} min, unreadable lines: {broken[name]}",
        ]
        lines += [f"  NO OUTCOME occ={e.data.get('occ')} due={e.data.get('due')}" for e in missing]
        problems |= bool(mute or missing or broken[name])
    if len(diaries) > 1:
        delays, lost = stop_delays(diaries)
        lines += [
            f"Stop to silence on another device: {summary(delays, STOP_LIMIT_MS)}, not delivered: {lost}",
            "  The clocks of the devices differ, so this delay has the error of their difference.",
        ]
        problems |= lost > 0
    lines.append("The player moved, which does not prove an audible sound (R5).")
    return lines, problems


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("diary", nargs="+", help="NAME=PATH of a directory or a file")
    options = parser.parse_args(argv)
    diaries, broken = {}, {}
    for item in options.diary:
        name, separator, path = item.partition("=")
        if not separator or not name or name in diaries:
            parser.error(f"expected a unique NAME=PATH, got {item}")
        try:
            diaries[name], broken[name] = read(Path(path))
        except (OSError, UnicodeDecodeError) as error:
            print(f"Cannot read {path}: {error}", file=sys.stderr)
            return 2
    lines, problems = report(diaries, broken)
    print("\n".join(lines))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
