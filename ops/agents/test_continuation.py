import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import worker


class ContinuationTests(unittest.TestCase):
    issue = {"number": 84, "title": "Show plan", "user": {"login": worker.OWNER}, "state": "open",
             "body": "### Sprint start (Moscow)\n2020-01-01\n### User outcome\nShow plan\n### Acceptance examples\nOne plan"}
    revision = "a" * 40

    def test_recover_existing_block_once_without_edit(self):
        digest = hashlib.sha256((self.issue["title"] + self.issue["body"]).encode()).hexdigest()
        for reason, expected in [("Implementation produced no changes. Existing tests pass.", "inspect_main"),
                                 ("Two repair attempts exhausted. Reproduce paste at caret.", "repair_feedback"),
                                 ("Select a currency.", None)]:
            with self.subTest(reason=reason), tempfile.TemporaryDirectory() as d, \
                    patch.object(worker, "ROOT", Path(d)), patch.object(worker, "deliver"):
                state = {"spec": digest, "blocked": digest, "attempts": 3,
                         "progress": {"stage": "blocked", "reason": reason}}
                worker.save(Path(d, "84.json"), state)
                first = worker.prepare_status(self.issue)
                self.assertEqual(worker.prepare_status(self.issue), first)
                if expected:
                    self.assertNotIn("blocked", first)
                    self.assertTrue(first[expected])
                    self.assertEqual(first["attempts"], 3)
                else:
                    self.assertEqual(state, first)

    def test_verify_main_is_independent_and_rechecks_live_state(self):
        for live_issue, head, should_close in [
                (self.issue, self.revision, True),
                ({**self.issue, "title": "New criteria"}, self.revision, False),
                (self.issue, "b" * 40, False)]:
            state = {"inspect_main": True, "spec": "current"}
            def api(path, *options):
                if path.endswith("/issues/84"):
                    return live_issue
                if path.endswith("/branches/main"):
                    return {"commit": {"sha": head}}
                return []
            with tempfile.TemporaryDirectory() as d, patch.object(worker, "ROOT", Path(d)), \
                    patch.object(worker, "api", side_effect=api) as github, patch.object(worker, "gh"), \
                    patch.object(worker, "git", return_value=self.revision), patch.object(worker, "snapshot"), \
                    patch.object(worker, "ci", return_value=("passed", "https://checks/84")), \
                    patch.object(worker, "agent", return_value={"decision": "approve", "summary": "Test verifies one plan."}) as model:
                worker.check_main(self.issue, state, Mock(), Mock(), None)
                self.assertIs(model.call_args.args[3], False)
                writes = [call for call in github.call_args_list if "PATCH" in call.args]
                self.assertEqual(bool(writes), should_close)

    def test_terminal_publication_recovers_after_close_without_open_work(self):
        digest = hashlib.sha256((self.issue["title"] + self.issue["body"]).encode()).hexdigest()
        with tempfile.TemporaryDirectory() as d, patch.object(worker, "ROOT", Path(d)), \
                patch.object(worker, "scheduled_issues", return_value=[]), patch.object(worker, "api") as api, \
                patch("board_status.publish_board", side_effect=[OSError("offline"), None]) as board, \
                patch("board_status.publish_comment") as comment, patch.object(worker, "agent") as agent:
            api.side_effect = lambda endpoint: ({"login": worker.OWNER} if endpoint == "user" else
                                               dict(self.issue, state="closed", state_reason="completed"))
            state_path, receipt = Path(d, "84.json"), Path(d, "completion-84.json")
            worker.save(state_path, {"spec": digest})
            worker.save(receipt, {"spec": digest, "number": 84, "evidence": "Reviewed current main"})
            worker.tick()
            self.assertTrue(receipt.exists())
            self.assertEqual(["comment"], json.loads(state_path.read_text())["progress"]["delivered"])
            worker.tick()
            worker.tick()
            self.assertFalse(receipt.exists())
            self.assertEqual(2, board.call_count)
            comment.assert_called_once()
            agent.assert_not_called()

    def test_specialist_receives_exact_finding_and_reuses_the_pr(self):
        from test_worker import pr_case
        pr = pr_case()
        sha = pr["head"]["sha"]
        review = {"sha": sha, "decision": "changes", "summary": "Paste 30000 after digit one and assert caret."}
        state = {"attempts": 3, "review": review}
        recorded = {"commit_id": sha, "user": {"login": worker.REVIEWER}, "state": "CHANGES_REQUESTED",
                    "body": review["summary"]}
        def git(checkout, *cmd):
            if cmd[0] == "rev-parse":
                return sha
            if cmd[:2] == ("diff", "--cached"):
                return "src/editor.js"
            return ""
        with tempfile.TemporaryDirectory() as d, patch.object(worker, "ROOT", Path(d)), \
                patch.object(worker, "api", side_effect=[[pr], {"behind_by": 0}]), \
                patch.object(worker, "ci", return_value=("passed", "test")), \
                patch.object(worker, "gh", return_value=json.dumps([[recorded]])), \
                patch.object(worker, "git", side_effect=git) as commands, patch.object(worker, "snapshot"), \
                patch.object(worker, "apply_edits"), patch.object(worker, "open_pr") as create, \
                patch.object(worker, "agent", return_value={"decision": "implemented", "summary": "Fixed."}) as agent:
            worker.advance(self.issue, state, Mock(), Mock())
            self.assertIn("fresh repair specialist", agent.call_args.args[1])
            self.assertIn(review["summary"], agent.call_args.args[1])
            self.assertIs(agent.call_args.args[3], True)
            self.assertEqual(1, state["specialist_tries"])
            self.assertIn(("push", "origin", "HEAD:refs/heads/sprint/issue-84"),
                          [call.args[1:] for call in commands.call_args_list])
            create.assert_not_called()
