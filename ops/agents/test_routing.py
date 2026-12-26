import datetime as dt
import json
import unittest
from pathlib import Path
from unittest.mock import patch

import worker


class RoutingTests(unittest.TestCase):
    def test_public_intake_routes_to_product_and_private_reporting(self):
        forms = Path(__file__).resolve().parents[2] / ".github" / "ISSUE_TEMPLATE"
        templates = {p.name for p in forms.iterdir() if p.suffix in {".yml", ".yaml", ".md"}}
        self.assertEqual({"config.yml"}, templates)
        config = (forms / "config.yml").read_text()
        self.assertIn("blank_issues_enabled: false", config)
        self.assertIn("https://github.com/finance-lab-project/product/issues/new?template=work.yml&labels=component%3Abackend", config)
        self.assertIn("https://github.com/finance-lab-project/finance-lab/security/advisories/new", config)

    def test_legacy_issues_route_only_to_their_executor(self):
        today = dt.date(2026, 11, 29)
        for lane, name in (("product", "Sprint"), ("infrastructure", "Infrastructure"), ("release", "Release")):
            body = (f"### {name} start (Moscow)\r\n\r\n2026-11-29\r\n"
                    "### User outcome\r\n\r\nOutcome\r\n### Acceptance examples\r\n\r\nEvidence\r\n"
                    "### Dependencies\r\n\r\n_No response_")
            issue = {"user": {"login": worker.OWNER}, "body": body}
            with self.subTest(lane=lane):
                self.assertEqual([lane], [x for x in worker.START_FIELDS if worker.eligible(issue, today, x)])
                self.assertFalse(worker.eligible(issue, today - dt.timedelta(days=1), lane))
                self.assertFalse(worker.eligible(dict(issue, pull_request={}), today, lane))
                self.assertFalse(worker.eligible(dict(issue, user={"login": "another-user"}), today, lane))
                ambiguous = body + "\n### Sprint start (Moscow)\n2026-11-29"
                self.assertFalse(any(worker.eligible(dict(issue, body=ambiguous), today, x)
                                     for x in worker.START_FIELDS))

    def test_migrated_blocker_leaves_product_scheduler_and_appears_in_operator_queue(self):
        def issue(n, heading):
            return {"number": n, "title": "Work", "user": {"login": worker.OWNER},
                    "body": f"### {heading} start (Moscow)\n2020-01-01\n### User outcome\nX\n### Acceptance examples\nY"}
        pages = [[issue(118, "Release")], [issue(96, "Infrastructure")]]
        with patch.object(worker, "gh", return_value=json.dumps(pages)), patch.object(worker, "prepare_status") as prepare:
            worker.tick()
            prepare.assert_not_called()
            self.assertEqual([96], [i["number"] for i in worker.scheduled_issues("infrastructure")])
            self.assertEqual([118], [i["number"] for i in worker.scheduled_issues("release")])
