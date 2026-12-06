"""Replay the management comparison's synthetic issue through the status publisher."""
import datetime as dt
import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

import board_status
import owner_view
import worker


class ManagementTraceTests(unittest.TestCase):
    def test_owner_decision_and_lost_comment_acknowledgement(self):
        number = 700
        issue = {"number": number, "title": "Synthetic rounding rule", "body": "Choose precision."}
        pr = "https://example.invalid/pull/701"
        comments, writes, columns = [], [], []
        owner = {"login": worker.OWNER}

        def github(*args):
            if "--paginate" in args:
                return json.dumps([comments])
            verb = args[args.index("-X") + 1]
            body = args[-1].removeprefix("body=")
            if verb == "POST":
                comments.append({"id": 1, "user": owner, "body": body})
            else:
                self.assertEqual(("PATCH", "repos/" + worker.REPO + "/issues/comments/1"), (verb, args[1]))
                comments[0]["body"] = body
            writes.append(verb)

        def board(gh, repo, issue_number, event):
            columns.append(board_status.COLUMNS[event["stage"]])

        with tempfile.TemporaryDirectory() as directory, patch.object(worker, "ROOT", Path(directory)), \
                patch.object(worker, "gh", github), patch.object(board_status, "publish_board", board):
            path = Path(directory, "700.json")
            state = worker.prepare_status(issue)

            def persist():
                worker.save(path, state)

            def publish(stage, reason, action):
                board_status.transition(state, stage, reason, action, persist, pr, number)
                board_status.deliver(state, persist, github, worker.REPO, worker.OWNER, number)

            def decision_queue():
                output = io.StringIO()
                with redirect_stdout(output):
                    owner_view.render(path.parent, [number], dt.datetime.now(dt.timezone.utc))
                return output.getvalue().split("Human decisions\n")[1].strip()

            publish("working", "Claimed synthetic issue.", "Implement rounding.")
            publish("review", "Patch ready.", "Review rounding.")
            state["blocked"] = state["spec"]
            publish("blocked", "Precision unspecified.", "Owner supplies precision.")
            state["progress"]["delivered"].remove("comment")
            persist()
            state = worker.prepare_status(issue)
            self.assertEqual(["POST", "PATCH", "PATCH"], writes)
            self.assertIn("Owner supplies precision.", decision_queue())
            issue["body"] += " Use two decimal places."
            state = worker.prepare_status(issue)
            self.assertEqual("None reported", decision_queue())
            self.assertNotIn("blocked", state)
            self.assertEqual("queued", state["progress"]["stage"])
            self.assertNotIn("Precision unspecified.", comments[0]["body"])
            publish("working", "Claimed clarified issue.", "Implement two decimal places.")
            publish("review", "Synthetic checks passed.", "Independently verify revision.")
            publish("done", "Synthetic acceptance recorded.", "Completed on main.")
            publish("done", "Synthetic acceptance recorded.", "Completed on main.")
            self.assertEqual(["In Progress", "In Progress", "Blocked", "Todo",
                              "In Progress", "In Progress", "Done"], columns)
            self.assertEqual(["POST"] + ["PATCH"] * 6, writes)
            self.assertEqual(1, len(comments))
            self.assertIn(pr, comments[0]["body"])
