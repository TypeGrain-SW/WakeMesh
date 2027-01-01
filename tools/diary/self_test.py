"""Self-test of diary_report on invented diaries."""
from __future__ import annotations

import contextlib
import io
import tempfile
import unittest
from pathlib import Path

import diary_report as dr

DUE = 1_800_000_000_000
HOUR = 3_600_000


def line(offset: int, text: str) -> str:
    return f"{DUE + offset} 1000 b00t {text}"


def night(name: str, sound: int = 800) -> list[str]:
    return [
        line(-HOUR, f"open mode=FULL source=BOOT self={name}"),
        line(-HOUR, f"armed occ=a round=0 rev=1 due={DUE}"),
        line(200, f"ring occ=a round=0 rev=1 due={DUE}"),
        line(sound, "sound occ=a round=0 rev=1"),
    ]


def entries(lines: list[str]) -> list[dr.Entry]:
    parsed, broken = dr.parse(lines)
    assert broken == 0
    return parsed


PRESSED = [line(5_000, "stop occ=a round=0 rev=1 by=B msg=m"), line(5_050, "silent occ=a round=0 rev=1")]
HEARD = [line(5_400, "stop occ=a round=0 rev=1 by=B msg=m"), line(5_900, "silent occ=a round=0 rev=1")]


class DiaryReportTest(unittest.TestCase):
    def test_delay_from_the_planned_time_to_the_sound(self):
        self.assertEqual(([800], 0), dr.ring_delays(entries(night("B"))))
        self.assertEqual(([], 1), dr.ring_delays(entries(night("B")[:3])))

    def test_percentile_is_a_measured_value(self):
        values = list(range(1, 101))
        self.assertEqual([50, 95, 99], [dr.percentile(values, share) for share in (0.5, 0.95, 0.99)])
        self.assertEqual(7, dr.percentile([7], 0.95))
        self.assertIn("OVER", dr.summary([1, 4_000], dr.LATE_LIMIT_MS, 30))
        self.assertIn("too few", dr.summary([1] * 29, 1, 30))
        self.assertNotIn("too few", dr.summary([1] * 30, 1, 30))
        self.assertEqual("no data", dr.summary([], 1, 1))

    def missing(self, *lines: str, until: int = 2 * HOUR) -> list[str]:
        start = night("B")[:2]
        return [e.event for e in dr.unexplained(entries(start + list(lines)), DUE + until)]

    def test_an_alarm_that_did_not_ring_is_found(self):
        alive = line(2 * HOUR, "alive ready=true battery=80 power=true self=B")
        self.assertEqual(["armed"], self.missing(alive))
        self.assertEqual(["armed"], self.missing(), "the process died in the evening")
        self.assertEqual([], self.missing(until=0), "its time has not come")
        self.assertEqual([], self.missing(*night("B")[2:]))
        self.assertEqual(["armed"], self.missing(line(-HOUR, "left-group"), alive), "its own alarm stays")
        self.assertEqual(["closed"], self.missing(line(HOUR, "closed occ=a round=0 rev=1 phase=MISSED")))
        self.assertEqual([], self.missing(line(0, "closed occ=a round=0 rev=1 phase=SUPPRESSED")))
        self.assertEqual([], self.missing(line(-60_000, "off occ=a round=0 rev=1")))
        later = line(-HOUR, f"armed occ=a round=0 rev=2 due={DUE + 9 * HOUR}")
        self.assertEqual([], self.missing(later), "the plan was moved")

    def test_a_late_event_is_no_excuse(self):
        closed = line(HOUR, "closed occ=a round=0 rev=1 phase=MISSED")
        stop = "stop occ=a round=0 rev=1 by=P msg=m"
        snooze = f"snooze occ=a round=1 rev=1 resume={DUE + 600_000} by=P msg=s"
        self.assertEqual(["closed"], self.missing(closed, line(HOUR, stop)), "the station was off")
        self.assertEqual(["closed"], self.missing(closed, line(HOUR, snooze)))
        self.assertEqual(["armed"], self.missing(line(20_000, stop)), "the timer was lost")
        self.assertEqual([], self.missing(line(-60_000, stop)), "stopped before its time")
        self.assertEqual(["armed"], self.missing(line(300_000, snooze), line(600_000, f"ring occ=a round=1 rev=1 due={DUE + 600_000}")))
        again = [line(HOUR, f"armed occ=a round=0 rev=2 due={DUE + HOUR + 60_000}")]
        again += [line(HOUR + 60_000, f"ring occ=a round=0 rev=2 due={DUE + HOUR + 60_000}")]
        self.assertEqual(["closed"], self.missing(closed, *again), "a new plan does not excuse the old one")
        self.assertEqual(["armed"], self.missing(*again))
        self.assertEqual([], self.missing(line(HOUR, f"ring occ=a round=0 rev=1 due={DUE}")), "late, which the delay shows")
        refused = line(-HOUR, f"arm-failed occ=a round=0 rev=1 due={DUE}")
        self.assertEqual(["arm-failed"], self.missing(refused, line(20_000, stop)))

    def test_a_refused_timer_is_found(self):
        refused = line(-HOUR, f"arm-failed occ=a round=0 rev=1 due={DUE}")
        self.assertEqual(["arm-failed"], self.missing(refused, until=-HOUR))
        self.assertEqual(["arm-failed"], self.missing(refused), "one alarm is reported once")
        self.assertEqual([], self.missing(refused, line(-60_000, f"armed occ=a round=0 rev=1 due={DUE}"), until=0))

    def test_a_snooze_needs_a_timer(self):
        snooze = line(9_000, f"snooze occ=a round=1 rev=1 resume={DUE + 600_000} by=B msg=s")
        again = [line(9_100, f"armed occ=a round=1 rev=1 due={DUE + 600_000}"), line(600_100, f"ring occ=a round=1 rev=1 due={DUE + 600_000}")]
        self.assertEqual(["snooze"], self.missing(*night("B")[2:], snooze))
        self.assertEqual([], self.missing(*night("B")[2:], snooze, *again))
        twice = line(9_500, f"snooze occ=a round=2 rev=1 resume={DUE + 900_000} by=B msg=t")
        self.assertEqual(["snooze"], self.missing(*night("B")[2:], snooze, line(9_050, "silent occ=a round=0 rev=1"), twice))
        timed_out = [line(600_000, "closed occ=a round=0 rev=1 phase=TIMED_OUT"), line(600_050, "silent occ=a round=0 rev=1")]
        self.assertEqual([], self.missing(*night("B")[2:], *timed_out, line(601_000, snooze.split(" ", 3)[3])))
        suppressed = line(0, "closed occ=a round=0 rev=1 phase=SUPPRESSED")
        self.assertEqual([], self.missing(suppressed, snooze), "this device stays silent")

    def test_a_moved_date_does_not_lend_its_sound(self):
        second = [line(HOUR, f"ring occ=a round=0 rev=2 due={DUE + HOUR}"), line(HOUR + 500, "sound occ=a round=0 rev=2")]
        self.assertEqual(([500], 1), dr.ring_delays(entries(night("B")[:3] + second)))

    def stops(self, *other: str, pressed: list[str] | None = None) -> tuple[list[int], int]:
        return dr.stop_delays({"B": entries(night("B") + (pressed or PRESSED)), "O": entries(list(other))})

    def test_stop_on_another_device(self):
        self.assertEqual(([900], 0), self.stops(*night("O"), *HEARD))
        self.assertEqual(([], 1), self.stops(*night("O"), line(60_000, "silent occ=a round=0 rev=1")))
        self.assertEqual(([], 0), self.stops(*night("O")[:2]), "nothing sounded there")
        self.assertEqual(([], 1), self.stops(*night("O"), HEARD[0]), "the sound went on")

    def test_two_stops(self):
        own = [line(5_200, "stop occ=a round=0 rev=1 by=O msg=n"), line(5_250, "silent occ=a round=0 rev=1")]
        self.assertEqual(([], 0), self.stops(*night("O"), *own))
        late = [line(65_000, "stop occ=a round=0 rev=1 by=O msg=n"), line(65_050, "silent occ=a round=0 rev=1")]
        self.assertEqual(1, self.stops(*night("O"), *late)[1], "the first Stop had not worked")

    def test_a_ring_that_begins_while_the_stop_is_on_its_way(self):
        ring = [line(5_500, f"ring occ=a round=0 rev=1 due={DUE}"), line(6_000, "sound occ=a round=0 rev=1")]
        taken = [line(6_500, "stop occ=a round=0 rev=1 by=B msg=m"), line(6_550, "silent occ=a round=0 rev=1")]
        self.assertEqual(([1_550], 0), self.stops(*night("O")[:2], *ring, *taken))
        self.assertEqual(([], 1), self.stops(*night("O")[:2], *ring), "it never came")

    def test_a_ring_after_the_stop(self):
        ring = [line(300_000, f"ring occ=a round=0 rev=1 due={DUE + 300_000}"), line(300_500, "sound occ=a round=0 rev=1")]
        self.assertEqual(([], 1), self.stops(*night("O")[:2], *ring))
        caught_up = [line(302_000, "stop occ=a round=0 rev=1 by=B msg=m"), line(302_050, "silent occ=a round=0 rev=1")]
        self.assertEqual(([], 1), self.stops(*night("O")[:2], *ring, *caught_up), "it came too late")
        moved = [text.replace("rev=1", "rev=2") for text in ring]
        self.assertEqual(([], 0), self.stops(*night("O")[:2], *moved), "the phone has moved the date")

    def test_pauses_and_broken_lines(self):
        self.assertEqual([4 * HOUR], dr.gaps(entries([line(0, "alive"), line(4 * HOUR, "alive"), line(5 * HOUR, "alive")])))
        self.assertEqual(3, dr.parse(["", "half a", line(0, "ring occ")])[1])

    def test_command_line(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "B").mkdir()
            (root / "B" / "2027-01-15.log").write_text("\n".join(night("B") + PRESSED), encoding="utf-8")
            (root / "O.log").write_text("\n".join(night("O")[:3]), encoding="utf-8")
            code, text = self.call(f"B={root / 'B'}")
            self.assertEqual(0, code)
            self.assertIn("p50=800", text)
            self.assertEqual(1, self.call(f"B={root / 'B'}", f"O={root / 'O.log'}")[0], "a ring without sound")
            self.assertEqual(2, self.call(f"X={root / 'missing'}")[0])
            (root / "late.log").write_text("\n".join(night("B", sound=3_001) + PRESSED), encoding="utf-8")
            self.assertEqual(1, self.call(f"B={root / 'late.log'}")[0], "the sound was late")
            slow = night("O") + [HEARD[0], line(7_001, "silent occ=a round=0 rev=1")]
            (root / "slow.log").write_text("\n".join(slow), encoding="utf-8")
            code, text = self.call(f"B={root / 'B'}", f"O={root / 'slow.log'}")
            self.assertEqual(1, code, "Stop was slow")
            self.assertIn("OVER 2000 ms", text)
            (root / "empty.log").write_text("", encoding="utf-8")
            self.assertEqual(2, self.call(f"X={root / 'empty.log'}")[0])
            (root / "cut.log").write_text("\n".join(night("B") + PRESSED + [line(HOUR, "full")]), encoding="utf-8")
            self.assertEqual(1, self.call(f"B={root / 'cut.log'}")[0])
            (root / "nobody.log").write_text("\n".join((night("O") + HEARD)[1:]), encoding="utf-8")
            code, text = self.call(f"B={root / 'B'}", f"O={root / 'nobody.log'}")
            self.assertEqual(1, code)
            self.assertIn("UNKNOWN DEVICE", text)
            hourly = (night("O") + HEARD)[1:] + [line(HOUR, "alive ready=true self=O")]
            (root / "week.log").write_text("\n".join(hourly), encoding="utf-8")
            self.assertEqual(0, self.call(f"B={root / 'B'}", f"O={root / 'week.log'}")[0])

    @staticmethod
    def call(*argv: str) -> tuple[int, str]:
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            return dr.main(["--until", str(DUE + 2 * HOUR), *argv]), out.getvalue()


if __name__ == "__main__":
    unittest.main()
