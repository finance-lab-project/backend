import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import board_status
import worker
from test_worker import pr_case


class BranchConflictTests(unittest.TestCase):
    def test_update_only_classifies_confirmed_conflicts(self):
        pr = pr_case()
        with patch("worker.subprocess.run") as command:
            with self.assertRaises(worker.BranchConflict):
                worker.update_branch(dict(pr, mergeable=False))
            command.assert_not_called()
            for code, diagnostic, error in [
                    (0, "", None),
                    (1, "gh: merge conflict between base and head (HTTP 422)", worker.BranchConflict),
                    (1, "gh: expected head SHA differs (HTTP 422)", subprocess.CalledProcessError),
                    (1, "gh: connection failed", subprocess.CalledProcessError)]:
                with self.subTest(diagnostic=diagnostic):
                    command.return_value = subprocess.CompletedProcess(["gh"], code, "", diagnostic)
                    if error:
                        with self.assertRaises(error):
                            worker.update_branch(pr)
                    else:
                        worker.update_branch(pr)
                    self.assertIn("expected_head_sha=" + pr["head"]["sha"], command.call_args.args[0])

    def test_conflict_yields_the_slot_and_recovers_without_an_issue_edit(self):
        def issue(number):
            return {"number": number, "title": "Test product change", "body": "### Dependencies\n_No response_"}

        pr = pr_case()
        first, other = issue(83), issue(84)
        items = [first, other]
        def api(path, *args):
            if path == "user":
                return {"login": worker.OWNER}
            if path.endswith("/pulls/" + str(pr["number"])):
                return pr
            if "pulls?head=" in path:
                return [pr]
            if "/compare/" in path:
                return {"behind_by": 1}
            self.fail(path)

        with tempfile.TemporaryDirectory() as tmp, patch.object(worker, "ROOT", Path(tmp)), \
                patch.object(worker, "scheduled_issues", side_effect=lambda _: list(items)), \
                patch.object(worker, "api", side_effect=api), patch.object(worker, "protected"), \
                patch.object(board_status, "publish_board"), patch.object(board_status, "publish_comment"), \
                patch("worker.subprocess.run", return_value=subprocess.CompletedProcess(
                    ["gh"], 1, "", "gh: merge conflict between base and head (HTTP 422)")) as update:
            advance = worker.advance
            claimed = []
            def dispatch(candidate, *args):
                claimed.append(candidate["number"])
                if candidate == first and len(claimed) == 1:
                    advance(candidate, *args)
            with patch.object(worker, "advance", side_effect=dispatch):
                worker.tick()
                state = lambda: json.loads((Path(tmp) / "83.json").read_text())
                self.assertEqual([83, 84], claimed)
                self.assertEqual(84, json.loads((Path(tmp) / "active.json").read_text()))
                self.assertEqual("Blocked", board_status.COLUMNS[state()["progress"]["stage"]])
                self.assertEqual(pr["head"]["sha"], state()["branch_conflict"]["sha"])
                items.remove(other)
                for mergeable in (None, False):
                    pr["mergeable"] = mergeable
                    worker.tick()
                update.assert_called_once()
                self.assertEqual([83, 84], claimed)
                pr["mergeable"] = True
                worker.tick()
                self.assertEqual([83, 84, 83], claimed)
                self.assertNotIn("branch_conflict", state())
                self.assertEqual("working", state()["progress"]["stage"])
