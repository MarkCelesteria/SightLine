"""Unit tests for tools/fieldtest/analyze.py (standard library only)."""

from __future__ import annotations

import copy
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CLI = ROOT / "analyze.py"
FIXTURES = ROOT / "fixtures"

sys.path.insert(0, str(ROOT))
import analyze  # noqa: E402


class AnalyzeCliTests(unittest.TestCase):
    def _run_cli(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(CLI), *args],
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=False,
        )

    def test_golden_fixture_and_html_report(self) -> None:
        golden = FIXTURES / "golden_normal.json"
        self.assertTrue(golden.exists(), "Shared golden fixture missing")
        original = golden.read_bytes()
        with tempfile.TemporaryDirectory() as tmp:
            html_out = Path(tmp) / "report.html"
            proc = self._run_cli(str(golden), "--html", str(html_out))
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("COMPLETE", proc.stdout)
            self.assertIn("analyzed=", proc.stdout)
            html_text = html_out.read_text(encoding="utf-8")
            self.assertIn("Content-Security-Policy", html_text)
            self.assertIn("<svg", html_text)
            self.assertNotIn("http://", html_text)
            self.assertNotIn("https://", html_text)
            self.assertNotIn("<script", html_text.lower())
        # Verify input file was not modified.
        self.assertEqual(golden.read_bytes(), original)

    def test_optional_stage_stats_can_be_omitted(self) -> None:
        data = analyze.load_and_validate(FIXTURES / "golden_normal.json")
        del data["stageStats"]
        self.assertNotIn("Stages (mean ms)", analyze.render_text([data]))
        self.assertIn("<svg", analyze.render_html([data]))

    def test_throttled_fixture_reports_early_late_trend(self) -> None:
        proc = self._run_cli(str(FIXTURES / "synthetic_throttled.json"))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("Trend (early vs late", proc.stdout)
        self.assertIn("thermal/fallback active late", proc.stdout)

    def test_interrupted_fixture_shows_unavailable_thermal(self) -> None:
        proc = self._run_cli(str(FIXTURES / "synthetic_interrupted.json"))
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("INTERRUPTED (USER_STOP)", proc.stdout)
        self.assertIn("measured=False", proc.stdout)
        self.assertIn("fallback=2.2s", proc.stdout)

    def test_comparison_flags_incompatibility_and_zero_baseline(self) -> None:
        proc = self._run_cli(
            str(FIXTURES / "golden_normal.json"),
            str(FIXTURES / "synthetic_interrupted.json"),
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("WARNINGS (runs may not be directly comparable)", proc.stdout)
        self.assertIn("Different mode", proc.stdout)
        self.assertIn("Zero baseline", proc.stdout)

    def test_refuses_to_overwrite_input_file(self) -> None:
        golden = FIXTURES / "golden_normal.json"
        original = golden.read_bytes()
        proc = self._run_cli(str(golden), "--html", str(golden))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("refusing to overwrite", proc.stderr.lower())
        self.assertEqual(golden.read_bytes(), original)

    def test_html_injection_is_escaped(self) -> None:
        data = json.loads((FIXTURES / "golden_normal.json").read_text(encoding="utf-8"))
        data["metadata"]["deviceModel"] = '<script>alert("xss")</script>'
        data["caveats"].append('<img src=x onerror="alert(1)">')
        html_out = analyze.render_html([data])
        self.assertNotIn('<script>alert("xss")</script>', html_out)
        self.assertIn("&lt;script&gt;alert(&quot;xss&quot;)&lt;/script&gt;", html_out)
        self.assertNotIn('<img src=x onerror="alert(1)">', html_out)

    def test_invalid_inputs_rejected_with_nonzero_exit(self) -> None:
        base = json.loads((FIXTURES / "golden_normal.json").read_text(encoding="utf-8"))

        def mutate(fn):
            d = copy.deepcopy(base)
            fn(d)
            return json.dumps(d)

        bad_cases = {
            "malformed": "{not valid json",
            "wrong_version": mutate(lambda d: d["metadata"].__setitem__("schemaVersion", "9.9")),
            "negative_count": mutate(lambda d: d["counters"].__setitem__("analyzed", -1)),
            "nan_value": json.dumps(base).replace('"analyzedFps": 2', '"analyzedFps": NaN', 1),
            "bad_ordering": mutate(lambda d: d["latencyMs"].__setitem__("minMs", 999.0)),
            "bool_as_int": mutate(lambda d: d["counters"].__setitem__("delivered", True)),
            "thermal_mismatch": mutate(lambda d: d["thermal"].__setitem__("normalMs", 123)),
            "bucket_gap": mutate(lambda d: d["buckets"][0].__setitem__("durationMs", 4000)),
            "complete_with_reason": mutate(lambda d: d.__setitem__("interruptReason", "USER_STOP")),
            "zero_scored_nonnull_rate": mutate(
                lambda d: (
                    d["recognition"].__setitem__("scoredFrames", 0),
                    d["recognition"].__setitem__("completeMatchRate", 1.0),
                )
            ),
        }

        with tempfile.TemporaryDirectory() as tmp:
            for name, payload in bad_cases.items():
                if name == "nan_value" and "NaN" not in payload:
                    # Force a NaN token regardless of analyzedFps exact literal.
                    d = copy.deepcopy(base)
                    d["analyzedFps"] = "REPLACE_NAN"
                    payload = json.dumps(d).replace('"REPLACE_NAN"', "NaN")
                p = Path(tmp) / f"{name}.json"
                p.write_text(payload, encoding="utf-8")
                proc = self._run_cli(str(p))
                self.assertNotEqual(proc.returncode, 0, f"Case {name} should have failed validation")


if __name__ == "__main__":
    unittest.main()
