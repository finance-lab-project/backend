import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import worker


class HostedVerificationTests(unittest.TestCase):
    def run_implementation(self, files, decision):
        issue = {"number": 82, "title": "Date picker", "body": "Keyboard and touch"}
        commands = []
        def git(checkout, *args):
            commands.append(args)
            if args[:2] == ("diff", "--cached"):
                return files
            if args[0] == "rev-parse":
                return "a" * 40
            return ""
        with tempfile.TemporaryDirectory() as d, patch.object(worker, "ROOT", Path(d)), \
                patch.object(worker, "api", return_value=[]), patch.object(worker, "git", side_effect=git), \
                patch.object(worker, "gh"), patch.object(worker, "snapshot"), patch.object(worker, "apply_edits") as apply, \
                patch.object(worker, "open_pr") as pr, patch.object(worker, "agent", return_value={
                    "decision": decision, "summary": "Browser needs hosted execution"}) as agent:
            worker.advance(issue, {}, Mock(), Mock())
            self.assertEqual(":" + "a" * 40, agent.call_args.kwargs["measurement"][3])
            apply.assert_called_once()
            pr.assert_called_once_with(82, "sprint/issue-82")
        self.assertIn(("push", "origin", "HEAD:refs/heads/sprint/issue-82"), commands)

    def test_preserves_patch_and_opens_pr_for_ci(self):
        self.run_implementation("src/test/browser/navigation.test.cjs", "ci_required")

    def test_missing_check_without_diff_goes_to_infrastructure(self):
        with self.assertRaises(worker.VerificationSetup):
            self.run_implementation("", "ci_required")

    def test_product_decision_remains_an_owner_blocker(self):
        with self.assertRaises(worker.Blocked):
            self.run_implementation("", "blocked")

    def test_infrastructure_wait_is_durable_and_does_not_take_next_work_slot(self):
        def issue(n):
            return {"number": n, "title": "Check", "body": "Acceptance"}
        first, second = issue(82), issue(85)
        with tempfile.TemporaryDirectory() as d, patch.object(worker, "ROOT", Path(d)), \
                patch.object(worker, "scheduled_issues", return_value=[first, second]), \
                patch.object(worker, "api", return_value={"login": worker.OWNER}), patch.object(worker, "deliver"), \
                patch.object(worker, "protected"), patch.object(worker, "advance") as advance:
            advance.side_effect = [worker.VerificationSetup("Missing hosted check"), None]
            worker.tick()
            self.assertEqual(advance.call_count, 2)
            state = json.loads(Path(d, "82.json").read_text())
            self.assertEqual(("verification", "Infrastructure executor"),
                             (state["progress"]["stage"], state["progress"]["unblocker"]))
            self.assertEqual(worker.prepare_status(first)["progress"], state["progress"])
            first["body"] += "\nHosted evidence added."
            self.assertNotIn("blocked", worker.prepare_status(first))
