import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "monitoring"))
import operations_metrics as metrics


class OperationsMetricsTest(unittest.TestCase):
    def test_verified_failed_and_missing_inputs_replace_old_samples(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(metrics.subprocess, "run") as command:
            directory = Path(tmp)
            pulse = directory / "heartbeat.json"
            pulse.write_text(json.dumps({"at": "2026-01-01T00:00:00+00:00", "private": "omitted"}))
            for result, success in [("success", 1), ("exit-code", 0)]:
                command.return_value.stdout = (f"Result={result}\nLoadState=loaded\n"
                    "ExecMainExitTimestamp=Thu 2026-01-01 00:00:00 UTC\n")
                metrics.publish(directory, pulse)
                self.assertEqual((directory / "operations.prom").read_text().splitlines(), [
                    "pilot_backup_finished_seconds 1767225600", f"pilot_backup_success {success}",
                    "pilot_agent_heartbeat_seconds 1767225600"])
            command.return_value.stdout = "LoadState=not-found\n"
            pulse.write_text('{"at":"bad"}')
            metrics.publish(directory, pulse)
            self.assertEqual("", (directory / "operations.prom").read_text())
