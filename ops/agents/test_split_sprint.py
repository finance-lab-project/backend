import copy
import unittest
from datetime import timedelta
from unittest.mock import patch

from split_sprint import CLAIMED, END, LEDGER, ORG, READY, REVIEWED, TRACKS, choose, main


class Fixture:
    def __init__(self):
        self.legacy = "disabled_manually"
        self.pending_state = None
        self.comments = []
        self.preflight = []
        self.dependencies = []
        self.events = []
        self.outside = []
        self.outside_by_repo = {}
        self.recheck = None
        self.issues = {}
        for number, repo in [*TRACKS, (237, "backend")]:
            self.issues[number] = dict(number=number, state="open", assignees=[], labels=[],
                                       html_url=f"https://github.com/{ORG}/{repo}/issues/{number}")
        self.label(235, READY)

    def label(self, number, name):
        self.issues[number]["labels"].append({"name": name})

    def read(self, path, *, paginate=False):
        if path == f"repos/{ORG}/finance-lab":
            return {"archived": False}
        if "/runs?status=" in path:
            return {"total_count": int(self.pending_state == path.split("status=")[1].split("&")[0])}
        if "/actions/workflows/" in path:
            return {"state": self.legacy}
        if path.startswith(LEDGER):
            return self.comments
        if "/237/comments?" in path:
            return self.preflight
        if "/timeline?" in path:
            return self.events
        if "/blocked_by?" in path:
            return self.dependencies
        if "?state=all" in path:
            repo = path.split("/")[2]
            return self.outside_by_repo.get(repo, self.outside) if "codex%3Aclaimed" in path else []
        number = int(path.rsplit("/", 1)[1])
        issue = self.issues[number]
        if "/finance-lab/issues/" in path:
            return {"message": "Moved Permanently", "url": issue["html_url"].replace("github.com/", "api.github.com/repos/")}
        if self.recheck and path.endswith("/235"):
            self.recheck += 1
            if self.recheck > 2:
                return dict(issue, labels=[])
        return issue


class SelectionTest(unittest.TestCase):
    def setUp(self):
        self.fixture = Fixture()

    def selection(self):
        return choose(self.fixture.read)[0]

    def test_first_selection_and_exact_destination(self):
        self.assertEqual(self.selection(), (235, self.fixture.issues[235]["html_url"]))

    def test_original_selector_must_be_off(self):
        self.fixture.legacy = "active"
        self.assertIsNone(self.selection())

    def test_sprint_closes_while_choosing(self):
        with (patch("sys.argv", ["split_sprint.py", "--claim"]),
              patch("split_sprint.datetime") as clock,
              patch("split_sprint.api", side_effect=self.fixture.read) as api):
            clock.now.side_effect = [END - timedelta(seconds=1), END]
            main()
        self.assertTrue(api.called)
        self.assertFalse(any("body" in call.kwargs for call in api.call_args_list))

    def test_unrelated_destination_rejected(self):
        self.fixture.issues[235]["html_url"] = "https://github.com/other/frontend/issues/235"
        with self.assertRaises(ValueError):
            self.selection()

    def test_open_dependency_and_open_pr(self):
        self.fixture.dependencies = [{"state": "open"}]
        self.assertIsNone(self.selection())
        self.fixture.dependencies.clear()
        self.fixture.events = [{"source": {"issue": {"pull_request": {"url": "pr"}, "state": "open"}}}]
        self.assertIsNone(self.selection())

    def test_withdrawn_ready_with_outstanding_claim(self):
        self.fixture.issues[235]["labels"].clear()
        self.fixture.label(246, READY)
        self.fixture.comments = [{"user": {"login": "github-actions[bot]", "type": "Bot"},
                                  "body": "<!-- finance-lab:split-claim:v1 legacy=235 issue=" +
                                          self.fixture.issues[235]["html_url"] + " -->"}]
        self.assertIsNone(self.selection())
        self.fixture.label(235, REVIEWED)
        self.assertEqual(self.selection()[0], 246)

    def test_untrusted_comment_does_not_claim(self):
        self.fixture.comments = [{"user": {"login": "maintainer", "type": "User"},
                                  "body": "<!-- finance-lab:split-claim:v1 legacy=235 issue=" +
                                          self.fixture.issues[235]["html_url"] + " -->"}]
        self.assertEqual(self.selection()[0], 235)

    def test_unreviewed_claim_elsewhere_holds_queue(self):
        outside = copy.deepcopy(self.fixture.issues[246])
        outside["labels"] = [{"name": CLAIMED}]
        self.fixture.outside.append(outside)
        self.assertIsNone(self.selection())

    def test_separate_gallery_preflight(self):
        self.fixture.label(235, REVIEWED)
        self.fixture.label(241, READY)
        self.assertIsNone(self.selection())
        self.fixture.issues[237].update(state="closed", state_reason="completed")
        self.assertEqual(self.selection()[0], 241)

    def test_staged_preflight_can_leave_broader_issue_open(self):
        self.fixture.label(235, REVIEWED)
        self.fixture.label(241, READY)
        self.fixture.preflight = [{"user": {"login": "anton415"},
                                  "body": "<!-- finance-lab:preflight:241:accepted -->\n"
                                          "https://github.com/finance-lab-project/frontend/actions/runs/101"}]
        self.assertEqual(self.selection()[0], 241)

    def test_readiness_withdrawn_during_selection(self):
        self.fixture.recheck = 1
        self.assertIsNone(self.selection())

    def test_failed_inventory_read_stops_selection(self):
        def read(path, **kwargs):
            if "issues?state=all" in path:
                raise RuntimeError("unavailable")
            return self.fixture.read(path, **kwargs)
        with self.assertRaises(RuntimeError):
            choose(read)

    def test_claim_blocks_its_repository_and_leaves_others_available(self):
        self.fixture.label(246, READY)
        url = self.fixture.issues[235]["html_url"]
        self.fixture.comments = [{"user": {"login": "github-actions[bot]", "type": "Bot"},
                                  "body": f"<!-- finance-lab:split-claim:v1 legacy=235 issue={url} -->"}]
        self.assertIsNone(choose(self.fixture.read, "frontend")[0])
        self.assertEqual(choose(self.fixture.read, "backend")[0][0], 246)

    def test_existing_legacy_claim_is_recoverable_and_its_repository_is_reserved(self):
        self.fixture.label(246, READY)
        old = dict(self.fixture.issues[235], html_url=f"https://github.com/{ORG}/finance-lab/issues/235",
                   labels=[{"name": CLAIMED}])
        self.fixture.outside_by_repo["finance-lab"] = [old]
        self.assertIn(old["html_url"], choose(self.fixture.read, "frontend")[1])
        self.assertEqual(choose(self.fixture.read, "backend")[0][0], 246)
        old["number"] = 999
        self.assertIsNone(choose(self.fixture.read, "backend")[0])

    def test_original_selector_remains_exclusive_during_live_probe(self):
        self.fixture.legacy = "active"
        self.fixture.label(238, READY)
        self.assertIsNone(choose(self.fixture.read, "docs")[0])
        self.assertEqual(choose(self.fixture.read, "docs", preview=True)[0][0], 238)

    def test_pending_transfer_is_skipped_without_reserving_another_repository(self):
        self.fixture.label(209, READY)
        def read(path, **kwargs):
            if path == f"repos/{ORG}/finance-lab/issues/235":
                return dict(self.fixture.issues[235], html_url=f"https://github.com/{ORG}/finance-lab/issues/235")
            return self.fixture.read(path, **kwargs)
        self.assertEqual(choose(read, "frontend")[0][0], 209)

    def test_disabled_original_with_queued_run_cannot_claim(self):
        self.fixture.pending_state = "queued"
        self.assertIsNone(choose(self.fixture.read, "frontend")[0])
        self.assertEqual(choose(self.fixture.read, "frontend", preview=True)[0][0], 235)
