import concurrent.futures
import email
import email.policy
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import weekly_notice


class WeeklyNoticeTests(unittest.TestCase):
    window = "2026-12-05"

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.state = self.root / "state"
        self.sink = self.root / "sink"

    def test_public_cli_delivers_each_sanitized_outcome_to_synthetic_sink_once(self):
        for day, outcome, backup, release, stage in (
            ("05", "released", "Verified", "Released and verified", "release verification"),
            ("12", "no-candidate", "Verified", "No candidate", "candidate selection"),
            ("19", "backup-failed", "Failed", "Deferred", "backup verification"),
            ("26", "deployment-failed", "Verified", "Failed", "deployment or post-deployment verification"),
        ):
            window = "2026-12-" + day
            cmd = [sys.executable, weekly_notice.__file__, window, outcome, "--state-dir",
                   str(self.state), "--sink", str(self.sink)]
            for expected in ("Submitted", "Already submitted"):
                self.assertEqual(subprocess.check_output(cmd, text=True).strip(), expected)
            msg = email.message_from_bytes((self.sink / (window + ".eml")).read_bytes(),
                                            policy=email.policy.default)
            self.assertEqual("owner@example.invalid", str(msg["To"]))
            self.assertEqual(msg.get_content().splitlines(), [
                f"Moscow maintenance window: {window}", f"Backup: {backup}", f"Release: {release}",
                f"Stage: {stage}", f"Private operations record: weekly/{window}"])
        self.assertEqual(4, len(list(self.sink.iterdir())))

    def test_ambiguous_ack_and_concurrent_replay_do_not_resubmit(self):
        address = self.root / "recipient"
        address.write_text("owner@example.invalid")
        def send():
            return weekly_notice.submit(self.window, "released", self.state, recipient_file=address)
        with patch.object(weekly_notice.subprocess, "run", side_effect=subprocess.TimeoutExpired("fake", 1)) as mail:
            with self.assertRaises(subprocess.TimeoutExpired):
                send()
            with self.assertRaisesRegex(ValueError, "unconfirmed"):
                send()
            mail.assert_called_once()

        def sink(_):
            try:
                return weekly_notice.submit(self.window, "released", self.state, sink=self.sink)
            except ValueError as exc:
                return str(exc)
        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            self.assertEqual(1, list(pool.map(sink, range(4))).count("Submitted"))
        with self.assertRaisesRegex(ValueError, "Conflicting"):
            weekly_notice.submit(self.window, "backup-failed", self.state, sink=self.sink)
