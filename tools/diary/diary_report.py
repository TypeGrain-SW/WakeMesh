#!/usr/bin/env python3
"""Pilot metrics (RFC section 22) from the diaries of one or more devices. See README.md."""
from __future__ import annotations

import argparse
import math
import sys
import time
from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path

LATE_LIMIT_MS = 3_000
STOP_LIMIT_MS = 2_000
GAP_MS = 3 * 3_600_000
# A timer may still fire or be explained a little after its time.
DUE_GRACE_MS = 60_000
# They replace or end a timer before its time.
CHANGES = {"stop", "armed", "arm-failed", "off", "snooze"}
LOST = -1
MIN_RINGS, MIN_STOPS = 30, 100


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


def is_over(values: list[int], limit: int) -> bool:
    return bool(values) and percentile(values, 0.95) > limit


def summary(values: list[int], limit: int, enough: int) -> str:
    if not values:
        return "no data"
    verdict = "OVER" if is_over(values, limit) else "within"
    few = f" (too few, {enough} are needed)" if len(values) < enough else ""
    return f"n={len(values)}{few} p50={percentile(values, 0.5)} p95={percentile(values, 0.95)} p99={percentile(values, 0.99)} max={max(values)} ms, {verdict} {limit} ms"


def key(entry: Entry) -> tuple[str | None, ...]:
    """One ring: a date that was moved rings again in the same round with a newer revision."""
    return tuple(entry.data.get(name) for name in ("occ", "round", "rev"))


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


def unexplained(entries: list[Entry], until: int) -> list[Entry]:
    """Alarms that did not ring on this device although nobody has ended them, until the time of the report.

    A diary that simply ends before the alarm is no excuse: the process may have died.
    """
    missing = []
    for index, entry in enumerate(entries):
        due = entry.number("resume" if entry.event == "snooze" else "due")
        later = [e for e in entries[index + 1:] if e.data.get("occ") == entry.data.get("occ")]
        if entry.event == "closed":
            # Silence because of presence is a decision, and TIMED_OUT comes after a ring.
            is_missing = entry.data.get("phase") == "MISSED" and not any(e.event == "ring" and key(e) == key(entry) for e in later)
        elif entry.event == "arm-failed":
            is_missing = not is_explained(entry, due, later)
        elif entry.event == "armed" or entry.event == "snooze" and was_waiting(entries[:index], entry):
            is_missing = due is not None and due + DUE_GRACE_MS <= until and not is_explained(entry, due, later)
        else:
            is_missing = False
        if is_missing:
            missing.append(entry)
    return missing


def is_explained(entry: Entry, due: int | None, later: list[Entry]) -> bool:
    """Only the ring or the end of this very plan, or a change before its time.

    What comes afterwards is no excuse: a Stop on another device also reaches a station that has overslept.
    """
    return any(
        e.event in ("ring", "closed") and key(e) == key(entry)
        or e.event in CHANGES and due is not None and e.utc <= due + LATE_LIMIT_MS
        for e in later
    )


def was_waiting(earlier: list[Entry], snooze: Entry) -> bool:
    """A device that follows the alarm without ringing also hears about a Snooze."""
    about = (e.event for e in reversed(earlier) if e.data.get("occ") == snooze.data.get("occ"))
    last = next((event for event in about if event not in ("silent", "snooze")), None)
    return last in ("armed", "arm-failed", "ring", "sound", "sound-failed")


def gaps(entries: list[Entry]) -> list[int]:
    """The process writes every hour while it lives, so a long pause means that it did not or that the device slept."""
    times = [entry.utc for entry in entries]
    return [after - before for before, after in zip(times, times[1:]) if after - before >= GAP_MS]


def identities(entries: list[Entry]) -> set[str]:
    return {e.data["self"] for e in entries if "self" in e.data}


def stop_delays(diaries: dict[str, list[Entry]]) -> tuple[list[int], int]:
    """From Stop on one device to the silence on another, and the Stops that another device has not got."""
    delays, lost = [], 0
    for name, entries in diaries.items():
        own = identities(entries)
        for stop in (e for e in entries if e.event == "stop" and e.data.get("by") in own):
            for other in (diary for known, diary in diaries.items() if known != name):
                about = [e for e in other if e.data.get("occ") == stop.data.get("occ")]
                outcome = reaction(about, stop)
                if outcome == LOST:
                    lost += 1
                elif outcome is not None:
                    delays.append(max(0, outcome - stop.utc))
    return delays, lost


def reaction(about: list[Entry], stop: Entry) -> int | None:
    """When the sound ended because of [stop], LOST, or None when this device had nothing to end."""
    taken = next((i for i, e in enumerate(about) if e.event == "stop" and e.data.get("msg") == stop.data.get("msg")), None)
    until = len(about) if taken is None else taken
    was_on = rings_at(about, stop)
    after = [
        e.utc for e in about[:until] if e.event == "ring" and e.utc > stop.utc and (e.number("rev") or 0) <= (stop.number("rev") or 0)
    ]
    if not was_on and not after:
        return None
    if taken is not None:
        silent = next((e.utc for e in about[taken:] if e.event == "silent"), None)
        # While the Stop was on its way a ring may still begin.
        is_late = any(utc > stop.utc + STOP_LIMIT_MS for utc in after)
        return LOST if silent is None or is_late else silent
    # Two people may press at the same time. A later press means that the first one had not worked.
    together = any(e.event == "stop" and abs(e.utc - stop.utc) <= STOP_LIMIT_MS for e in about)
    return None if together else LOST


def rings_at(about: list[Entry], stop: Entry) -> bool:
    """Whether the sound was on when Stop was pressed elsewhere."""
    state = False
    for entry in about:
        if entry.utc > stop.utc:
            break
        if entry.event in ("sound", "silent"):
            state = entry.event == "sound"
    return state


def report(diaries: dict[str, list[Entry]], broken: dict[str, int], until: int) -> tuple[list[str], bool]:
    """The text, and whether something needs an explanation."""
    lines, problems = [], False
    for name, entries in diaries.items():
        counts = defaultdict(int)
        for entry in entries:
            counts[entry.event] += 1
        delays, mute = ring_delays(entries)
        missing = unexplained(entries, until)
        pauses = gaps(entries)
        lines += [
            f"{name}: " + ", ".join(f"{event} {counts[event]}" for event in sorted(counts)),
            f"  planned time to sound: {summary(delays, LATE_LIMIT_MS, MIN_RINGS)}",
            f"  rings without sound: {mute}, alarms that did not ring: {len(missing)}, ended without Stop: {counts['closed']}",
            f"  pauses over 3 h: {len(pauses)}, longest {max(pauses, default=0) // 60_000} min, unreadable lines: {broken[name]}",
        ]
        lines += [f"  DID NOT RING occ={e.data.get('occ')} after {e.event} at {e.utc}" for e in missing]
        if counts["full"]:
            lines.append("  THE DAY IS CUT: its diary has reached the limit")
        if len(diaries) > 1 and not identities(entries):
            lines.append("  UNKNOWN DEVICE: its own Stops cannot be checked")
            problems = True
        problems |= bool(mute or missing or broken[name] or counts["full"] or is_over(delays, LATE_LIMIT_MS))
    if len(diaries) > 1:
        delays, lost = stop_delays(diaries)
        lines += [
            f"Stop to silence on another device: {summary(delays, STOP_LIMIT_MS, MIN_STOPS)}, not delivered: {lost}",
            "  The clocks of the devices differ, so this delay has the error of their difference.",
        ]
        problems |= lost > 0 or is_over(delays, STOP_LIMIT_MS)
    lines.append("The player moved, which does not prove an audible sound (R5).")
    return lines, problems


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("diary", nargs="+", help="NAME=PATH of a directory or a file")
    parser.add_argument("--until", type=int, help="UTC ms when the diaries were taken, now by default")
    options = parser.parse_args(argv)
    until = int(time.time() * 1000) if options.until is None else options.until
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
        if not diaries[name]:
            print(f"The diary {path} is empty", file=sys.stderr)
            return 2
    lines, problems = report(diaries, broken, until)
    print("\n".join(lines))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
