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
        self.assertIn("OVER", dr.summary([1, 4_000], dr.LATE_LIMIT_MS))
        self.assertEqual("no data", dr.summary([], 1))

    def test_a_timer_without_outcome_is_found(self):
        silent = night("B")[:2] + [line(2 * HOUR, "alive ready=true battery=80 power=true")]
        self.assertEqual(1, len(dr.unexplained(entries(silent))))
        self.assertEqual([], dr.unexplained(entries(night("B"))))
        self.assertEqual([], dr.unexplained(entries(night("B")[:2])), "its time has not come")
        moved = silent[:2] + [line(-HOUR, f"armed occ=a round=0 rev=2 due={DUE + 9 * HOUR}")] + silent[2:]
        self.assertEqual([], dr.unexplained(entries(moved)), "the plan was moved")
        deleted = silent[:2] + [line(-60_000, "off occ=a round=0 rev=1")] + silent[2:]
        self.assertEqual([], dr.unexplained(entries(deleted)))
        suppressed = silent[:2] + [line(0, "closed occ=a round=0 rev=1 phase=SUPPRESSED")] + silent[2:]
        self.assertEqual([], dr.unexplained(entries(suppressed)))

    def test_stop_on_another_device(self):
        both = {"B": entries(night("B") + PRESSED), "O": entries(night("O") + HEARD)}
        self.assertEqual(([900], 0), dr.stop_delays(both))
        lost = {"B": both["B"], "O": entries(night("O") + [line(60_000, "silent occ=a round=0 rev=1")])}
        self.assertEqual(([], 1), dr.stop_delays(lost))
        quiet = {"B": both["B"], "O": entries(night("O")[:2])}
        self.assertEqual(([], 0), dr.stop_delays(quiet), "nothing sounded there")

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
            self.assertIn("n=1 p50=800", text)
            self.assertEqual(1, self.call(f"B={root / 'B'}", f"O={root / 'O.log'}")[0], "a ring without sound")
            self.assertEqual(2, self.call(f"X={root / 'missing'}")[0])

    @staticmethod
    def call(*argv: str) -> tuple[int, str]:
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            return dr.main(list(argv)), out.getvalue()


if __name__ == "__main__":
    unittest.main()
