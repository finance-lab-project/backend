import contextlib
import json
from pathlib import Path
import runpy
import sqlite3
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parent))
import window
import recover

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
TAG = "v0.5.0"
WEEK = "2026-W49"
SPEC = json.loads((HERE / "windows" / (WEEK + ".json")).read_text())
RELEASE = {"tag_name": TAG, "id": 7, "draft": True, "prerelease": False,
           "target_commitish": SPEC["commit"], "assets": [{"id": 3, "state": "uploaded",
           "name": "finance-lab-0.5.0.jar", "digest": "sha256:" + SPEC["jar_sha256"]}]}


class WindowTests(unittest.TestCase):
    def test_draft_on_preserved_candidate_branch(self):
        candidate_branch = "release-candidates/" + TAG + "-source"
        draft = {**RELEASE, "target_commitish": candidate_branch}
        weekly = {"ref": "refs/heads/release/" + WEEK, "object": {"sha": SPEC["commit"]}}
        for target in (SPEC["commit"], "0" * 40):
            candidate = {"object": {"type": "commit", "sha": target, "url": "fixture"}}
            with self.subTest(target=target), patch.object(window, "api", side_effect=[
                    [], candidate, [weekly]]) as api, patch.object(
                    window, "gh", return_value=json.dumps([[draft]])):
                if target == SPEC["commit"]:
                    self.assertEqual(window.select(WEEK, HERE)["release_id"], 7)
                else:
                    with self.assertRaisesRegex(ValueError, "reviewed commit"):
                        window.select(WEEK, HERE)
                api.assert_any_call("git/ref/heads/" + candidate_branch)

    def test_draft_weekly_branch_and_conflicting_tag(self):
        branch = {"ref": "refs/heads/release/" + WEEK, "object": {"sha": SPEC["commit"]}}
        with patch.object(window, "api", side_effect=[[], [branch]]), patch.object(
                window, "gh", return_value=json.dumps([[RELEASE]])):
            self.assertEqual(window.select(WEEK, HERE)["release_id"], 7)
        with patch.object(window, "api", side_effect=[[{"ref": "refs/tags/" + TAG,
                "object": {"type": "commit", "sha": "0" * 40}}]]), patch.object(
                window, "gh", return_value=json.dumps([[RELEASE]])):
            with self.assertRaisesRegex(ValueError, "points elsewhere"):
                window.select(WEEK, HERE)
        self.assertIsNone(window.select("2042-W01", HERE))

    def test_existing_release_is_not_selected_for_redeployment(self):
        branch = {"ref": "refs/heads/release/" + WEEK, "object": {"sha": SPEC["commit"]}}
        tag = {"ref": "refs/tags/" + TAG,"object": {"type":"commit","sha": SPEC["commit"]}}
        with patch.object(window, "api", side_effect=[[tag],[branch]]), patch.object(
                window, "gh", return_value=json.dumps([[{**RELEASE,"draft":False}]])):
            self.assertFalse(window.select(WEEK, HERE)["draft"])

    def test_receipt_needs_the_digest_of_the_named_object(self):
        with tempfile.TemporaryDirectory() as td:
            base = Path(td)
            receipt = base / "receipt"
            receipt.write_text(json.dumps({"sha256":"0"*64, "key":"database/sqlite/other.age"}))
            with self.assertRaisesRegex(ValueError, "Invalid backup receipt"):
                recover.recover(receipt, base)

    def test_backup_parser_rejects_arbitrary_ssh_commands(self):
        pilot = runpy.run_path(str(HERE / "pilot-command.py"))
        with self.assertRaises(ValueError):
            pilot["parse_command"]("sh -i")
        self.assertEqual(pilot["parse_command"]("backup 12-1"), ["backup", "12-1"])

    def test_real_snapshot_verifier_checks_both_pilot_owner_generations(self):
        snapshot = runpy.run_path(str(ROOT / "ops/budget-snapshot.py"))
        reference = {"month":"2020-03","category":"food","plan":4000,"actual":2500,
                     "opening_buffer":0,"yearly_spending":2500}
        with contextlib.closing(sqlite3.connect(":memory:")) as db:
            db.executescript((ROOT / "src/main/resources/sql/init/schema.sql").read_text())
            for owner in (snapshot["LEGACY_PILOT_OWNER"], snapshot["STABLE_PILOT_OWNER"]):
                db.execute("DELETE FROM category_month")
                db.execute("INSERT INTO category_month(owner,period,category,plan,actual) "
                           "VALUES (?, '2020-03','food',4000,2500)", (owner,))
                snapshot["check_figures"](db,reference)
                with self.assertRaisesRegex(snapshot["SnapshotError"], "mismatch for actual"):
                    snapshot["check_figures"](db,{**reference,"actual":2501})
            db.execute("INSERT INTO category_month(owner,period,category,plan,actual) "
                       "VALUES (?, '2020-03','food',4000,2500)", (snapshot["LEGACY_PILOT_OWNER"],))
            with self.assertRaisesRegex(snapshot["SnapshotError"], "ambiguous"):
                snapshot["check_figures"](db,reference)


if __name__ == "__main__":
    unittest.main()
