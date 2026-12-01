import io
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import operating_report as report
import subscription


class OperatingReportTests(unittest.TestCase):
    def test_export_filters_period_and_project_and_preserves_partial_credits(self):
        source = io.StringIO("""folder_id,date,resource_id,currency,cost,credit
project,2026-11-01,vm,RUB,10.10,-2.01
project,2026-11-30,vm,RUB,1.00,0
project,2026-11-30,vm,RUB,,0
project,2026-11-30,,USD,0,0
project,2026-11-30,disk,USD,NaN,0
elsewhere,2026-11-30,vm,RUB,999,0
project,2026-12-01,vm,RUB,999,0
""")
        vm, shared, disk = report.cloud_expense(source, "project", "2026-11")
        self.assertEqual(("9.09", 3, 1), (vm["known_net_charge"], vm["rows"], vm["missing_amount_rows"]))
        self.assertEqual((None, "USD", "0"), (shared["resource"], shared["currency"], shared["known_net_charge"]))
        self.assertIsNone(disk["known_net_charge"])

    def test_real_agent_boundary_counts_retry_duration_and_only_its_own_tokens(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ledger = root / "runs.sqlite"
            meta = (ledger, 102, "implementation", "synthetic-revision", False)
            def invoke(cmd, **kwargs):
                self.assertIn("--json", cmd)
                kwargs["stdout"].write(b'{"type":"item.completed","text":"private sample"}\n'
                    b'{"type":"turn.completed","usage":{"input_tokens":40,"output_tokens":3}}\n'
                    b'{"type":"turn.completed","usage":{"input_tokens":5,"output_tokens":0}}\n')
                Path(cmd[cmd.index("-o")+1]).write_text('{"decision":"implemented","summary":"private answer"}')
                return type("Result", (), {"returncode": 0})()
            with patch.object(subscription, "preflight", side_effect=subscription.Waiting("reserve")):
                with self.assertRaises(subscription.Waiting):
                    subscription.agent(root, "private sample", ["decision", "summary"], True, measurement=meta)
            self.assertFalse(ledger.exists())
            with patch.object(subscription, "preflight"), patch.object(subscription.subprocess, "run",
                                                                       side_effect=invoke):
                subscription.agent(root, "private sample", ["decision", "summary"], True, measurement=meta)
            with patch.object(subscription, "preflight"), patch.object(subscription.subprocess, "run",
                                                                       side_effect=TimeoutError):
                with self.assertRaises(TimeoutError):
                    subscription.agent(root, "private sample", ["decision", "summary"], True, measurement=meta)
            report.begin_run(ledger, 104, "pr-review", "other", False)
            with sqlite3.connect(ledger) as db:
                month = db.execute("SELECT substr(started,1,7) FROM runs WHERE id=1").fetchone()[0]
                self.assertNotIn("private", " ".join(db.iterdump()))
            rows = report.included_usage(ledger, month)["issues"]
            self.assertEqual([102, 104], [row["issue"] for row in rows])
            self.assertEqual((2, 1, 1), tuple(rows[0][key] for key in ("runs", "retries", "failed")))
            self.assertEqual(2, rows[0]["seconds"]["samples"])
            self.assertEqual({"known_total": 45, "samples": 1, "missing": 1}, rows[0]["input_tokens"])
            self.assertEqual(3, rows[0]["output_tokens"]["known_total"])
            self.assertEqual(1, rows[1]["unfinished"])
            self.assertEqual(0, rows[1]["seconds"]["samples"])
            self.assertFalse(report.included_usage(root / "missing", month)["ledger_available"])

    def test_missing_or_invalid_usage_is_not_zero(self):
        self.assertEqual((None, 0), report.turn_tokens(io.BytesIO(
            b'{"type":"turn.completed","usage":{"output_tokens":0}}\n')))
        self.assertEqual((None, None), report.turn_tokens(io.BytesIO(b'not-json\n')))
