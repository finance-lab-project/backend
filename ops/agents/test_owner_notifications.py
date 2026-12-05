import hashlib
import io
import json
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import Mock, patch

import board_status
import owner_notifications as notices
import worker


class OwnerNotificationTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.path = self.root / "700.json"
        self.issue = {"number": 700, "title": "Synthetic choice", "body": "Choose a rounding rule"}
        self.pr = "https://example.invalid/pull/701"
        self.send = Mock()

    def report(self, stage, reason, action):
        state = json.loads(self.path.read_text()) if self.path.exists() else {}
        board_status.transition(state, stage, reason, action, lambda: worker.save(self.path, state),
                                self.pr, self.issue["number"])

    def poll(self):
        notices.dispatch(self.root, worker.REPO, worker.save, self.send)

    def test_ready_verified_blocked_and_completed_are_delivered_once_per_transition(self):
        for count, stage in enumerate(("review", "verification", "blocked", "owner", "review", "done"), 1):
            for replay in range(2):
                self.report(stage, "Synthetic result", "Check sample")
                self.poll()
                self.assertEqual(count, self.send.call_count)
                title, body = self.send.call_args.args
                self.assertIn(notices.KINDS[stage], title)
                for part in ("issues/700", self.pr, "Synthetic result", "Check sample",
                             board_status.UNBLOCKER[stage]):
                    self.assertIn(part, body)

    def test_owner_edit_requeues_and_clears_stale_prompt_before_delivery(self):
        with patch.object(worker, "ROOT", self.root), patch.object(worker, "deliver"):
            state = worker.prepare_status(self.issue)
            state["blocked"] = state["spec"]
            worker.save(self.path, state)
            self.report("blocked", "Missing precision", "Choose the precision")
            self.issue["body"] += ". Use two decimal places."
            state = worker.prepare_status(self.issue)
            self.assertEqual("queued", state["progress"]["stage"])
            self.assertNotIn("blocked", state)
            self.poll()
            self.poll()
            self.assertEqual(2, self.send.call_count)
            for call in self.send.call_args_list:
                self.assertNotIn("Choose the precision", call.args[1])
            self.assertIn("Owner prompt cleared", self.send.call_args.args[0])
            with redirect_stdout(io.StringIO()) as output:
                notices.show_inbox(self.root, worker.REPO)
            self.assertIn("Owner prompt cleared", output.getvalue())
            self.assertNotIn("Missing precision", output.getvalue())

    def test_unknown_acknowledgement_retains_notice_without_resend(self):
        self.report("owner", "Missing format", "Choose a format")
        self.send.side_effect = subprocess.TimeoutExpired("synthetic-banner", 10)
        self.poll()
        self.poll()
        self.send.assert_called_once()
        with redirect_stdout(io.StringIO()) as output:
            notices.show_inbox(self.root, worker.REPO)
        self.assertIn("Choose a format", output.getvalue())

    def test_legacy_checkpoints_do_not_replay_and_unstarted_banner_retries(self):
        worker.save(self.path, {"progress": {"stage": "blocked", "reason": "old"}})
        self.poll()
        self.send.assert_not_called()
        self.report("verification", "Hosted check", "Run synthetic scenario")
        self.send.side_effect = [FileNotFoundError(), None]
        self.poll()
        self.poll()
        self.poll()
        self.assertEqual(2, self.send.call_count)

    def test_merged_pr_disappears_from_intake_and_notifies_once(self):
        from test_worker import pr_case

        pr = pr_case()
        sha = pr["head"]["sha"]
        review = {"decision": "approve", "summary": "Synthetic acceptance passed", "sha": sha}
        digest = hashlib.sha256((self.issue["title"] + self.issue["body"]).encode()).hexdigest()
        recorded = {"commit_id": sha, "state": "APPROVED", "user": {"login": worker.REVIEWER},
                    "body": review["summary"]}
        self.report("review", "Ready", "Review")
        self.poll()
        state = json.loads(self.path.read_text())
        state.update(spec=digest, review=review, pr_url=pr["html_url"])
        worker.save(self.path, state)
        with patch.object(worker, "ROOT", self.root), patch.object(worker, "ci", return_value=("passed", "")), \
                patch.object(worker, "api", side_effect=[[pr], {"behind_by": 0}]), \
                patch.object(worker, "gh", return_value=json.dumps([[recorded]])) as gh:
            worker.advance(self.issue, state, lambda: worker.save(self.path, state), Mock())
            self.assertIn("--auto", gh.call_args.args)

        live = dict(self.issue, state="closed", state_reason="completed")
        merged = dict(pr, state="closed", merged=True, base={"ref": "main"},
                      head=dict(pr["head"], ref="sprint/issue-700"))
        with patch.object(worker, "ROOT", self.root), patch.object(worker, "scheduled_issues", side_effect=[[self.issue], []]), \
                patch.object(worker, "api", side_effect=[{"login": worker.OWNER}, live, merged]), \
                patch.object(board_status, "publish_board"), patch.object(board_status, "publish_comment"):
            # GitHub closed the issue between the open intake read and receipt reconciliation.
            worker.tick()
            self.poll()
            worker.tick()
            self.poll()
        self.assertEqual(2, self.send.call_count)
        title, body = self.send.call_args.args
        self.assertIn("Completed", title)
        self.assertIn(sha, body)
        self.assertIn(pr["html_url"], body)
