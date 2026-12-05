import datetime as dt
import json
import unittest
from pathlib import Path
from unittest.mock import patch

import worker


class RoutingTests(unittest.TestCase):
    def test_forms_route_only_to_their_executor(self):
        forms = Path(__file__).resolve().parents[2] / ".github" / "ISSUE_TEMPLATE"
        today = dt.date(2026, 11, 29)
        for lane, filename in (("product", "sprint"), ("infrastructure", "infrastructure"), ("release", "release")):
            labels = [line.strip()[7:] for line in (forms / (filename + ".yml")).read_text().splitlines()
                      if line.strip().startswith("label: ")]
            body = "\r\n".join("### " + heading + "\r\n\r\n" + value for heading, value in
                               zip(labels, ["2026-11-29", "Outcome", "Evidence", "_No response_"]))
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
