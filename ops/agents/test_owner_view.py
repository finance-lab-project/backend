import contextlib
import datetime as dt
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from board_status import transition
from owner_view import latest_product_event, render


class OwnerViewTests(unittest.TestCase):
    def test_legacy_progress_replay_timeline_and_decisions(self):
        state = {}
        def report(stage):
            transition(state, stage, "synthetic reason", "check fixture", lambda: None,
                       "https://github.com/finance-lab-project/finance-lab/pull/7", 8)

        for stage in ("dependency", "working", "ci", "waiting", "blocked", "blocked"):
            report(stage)
        now = dt.datetime.now(dt.timezone.utc)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "8.json").write_text(json.dumps(state))
            (root / "heartbeat.json").write_text(json.dumps({"at": now.isoformat()}))
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                render(root, [8], now, 8)
            history = output.getvalue()
            for stage in ("dependency", "working", "ci", "waiting", "blocked"):
                self.assertEqual(1, history.count(f"  {stage}  "))
            self.assertIn("(fresh)", history)
            self.assertIn("/pull/7/checks", history)
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                render(root, [8], now + dt.timedelta(hours=1))
            self.assertIn("(stale)", output.getvalue())
            self.assertIn("#8  Maintainer: check fixture", output.getvalue())

    def test_operator_report_supersedes_product_checkpoint_and_ignores_previous_blocker(self):
        import board_status
        import owner_view
        issue = {"number": 8}
        body = (board_status.MARKER + "\n**Sprint status · dependency**\n\nWaiting on #4.\n\n"
                "Next action: Check #4.\n\nResponsible: Release operator\n\n"
                "<details>Next action: old blocker</details>")
        comment = {"body": body, "user": {"login": "anton415"}, "updated_at": "2026-11-29T01:00:00Z"}
        with patch.object(owner_view.worker, "gh", return_value=json.dumps([[comment]])):
            event = owner_view.published_event(issue)
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()) as out:
            root = Path(tmp)
            (root / "8.json").write_text(json.dumps({"progress": {"stage": "blocked"}}))
            render(root, [8], dt.datetime.now(dt.timezone.utc), lanes={8: "release"}, published={8: event})
        self.assertIn("Release operator", out.getvalue())
        self.assertIn("dependency  (Todo)", out.getvalue())
        self.assertNotIn("old blocker", out.getvalue())
        self.assertEqual("Maintainer", owner_view.responsible({"stage": "blocked"}))

    def test_newer_published_release_of_dependency_replaces_stale_local_report(self):
        earlier = dict(stage="dependency", at="2026-11-28T10:00:00+00:00", actor="worker",
                       reason="Waiting on #80", next_action="Check #80.")
        later = dict(stage="queued", at="2026-11-29T15:00:00Z", actor="maintainer",
                     reason="Both prerequisites are closed", next_action="Claim the issue.")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "86.json").write_text(json.dumps({"progress": earlier}))
            now = dt.datetime.now(dt.timezone.utc)
            with contextlib.redirect_stdout(io.StringIO()) as out:
                render(root, [86], now, published={86: later})
            self.assertIn("Claim the issue.", out.getvalue())
            self.assertNotIn("Waiting on #80", out.getvalue())
            with contextlib.redirect_stdout(io.StringIO()) as out:
                render(root, [86], now, 86, published={86: later})
            self.assertLess(out.getvalue().index("Waiting on #80"), out.getvalue().index("Claim the issue."))
            self.assertIs(later, latest_product_event(later, earlier))

    def test_owner_edit_retaining_controller_footer_and_delayed_unchanged_publication(self):
        import board_status
        import owner_view
        at = "2026-11-28T15:00:00+00:00"
        old = dict(stage="dependency", at=at, actor="worker", reason="Waiting.", next_action="Check again.")
        new = dict(stage="working", at="2026-11-29T13:00:00+00:00", actor="worker", reason="Ready.", next_action="Work.")
        body = (board_status.MARKER + "\n**Sprint status · dependency**\n\nWaiting.\n\nNext action: Check again."
                "\n\nResponsible: Prerequisite issue owners\n\nFinance Lab sprint controller · " + at)
        for text, edited in [(body, False), (body.replace("dependency", "queued"), True),
                             (body.replace("Prerequisite issue owners", "Infrastructure executor"), True)]:
            comment = {"body": text, "user": {"login": "anton415"}, "updated_at": "2026-11-29T15:00:00Z"}
            with patch.object(owner_view.worker, "gh", return_value=json.dumps([[comment]])):
                remote = owner_view.published_event({"number": 86})
            self.assertIs(remote if edited else old, latest_product_event(old, remote))
            self.assertIs(remote if edited else new, latest_product_event(new, remote, [old]))

    def test_transferred_product_report_is_historical_until_receiving_executor_reports(self):
        import board_status
        import owner_view
        body = (board_status.MARKER + "\n**Sprint status · blocked**\n\nMissing input.\n\nNext action: Edit issue."
                "\n\nResponsible: Maintainer\n\nFinance Lab sprint controller · 2026-11-28T10:00:00+00:00")
        comment = {"body": body, "user": {"login": "anton415"}, "updated_at": "2026-11-28T10:00:00Z"}
        with patch.object(owner_view.worker, "gh", return_value=json.dumps([[comment]])):
            old = owner_view.published_event({"number": 8})
        with tempfile.TemporaryDirectory() as tmp:
            now = dt.datetime.now(dt.timezone.utc)
            for lane, name in [("infrastructure", "Infrastructure executor"), ("release", "Release operator")]:
                with contextlib.redirect_stdout(io.StringIO()) as out:
                    render(Path(tmp), [8], now, lanes={8: lane}, published={8: old})
                self.assertIn("queued  (Todo) | Responsible: " + name, out.getvalue())
                self.assertNotIn("Edit issue.", out.getvalue())
                with contextlib.redirect_stdout(io.StringIO()) as out:
                    render(Path(tmp), [8], now, 8, {8: lane}, {8: old})
                self.assertLess(out.getvalue().index("Edit issue."), out.getvalue().index("queued  (Todo)"))

    def test_delayed_release_update_preserves_current_product_work_and_decisions(self):
        release = dict(stage="queued", at="2026-11-29T15:00:00Z", lane="release", actor="operator",
                       reason="Old release work.", next_action="Prepare release.")
        now = dt.datetime.now(dt.timezone.utc)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for stage in ("working", "blocked"):
                local = dict(stage=stage, at="2026-11-29T13:00:00+00:00", actor="worker",
                             reason="Current product work.", next_action="Check product.")
                (root / "8.json").write_text(json.dumps({"progress": local}))
                with contextlib.redirect_stdout(io.StringIO()) as out:
                    render(root, [8], now, lanes={8: "product"}, published={8: release})
                self.assertIn("Current product work.", out.getvalue())
                self.assertNotIn("Prepare release.", out.getvalue())
                self.assertEqual(stage == "blocked", "#8  Maintainer: Check product." in out.getvalue())
