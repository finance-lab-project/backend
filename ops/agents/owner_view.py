"""Read the private product worker checkpoints and show owner actions."""
import argparse
import datetime as dt
import json
import re

import owner_notifications
import board_status
import worker


EXECUTORS = {"product": "Product worker", "infrastructure": "Infrastructure executor", "release": "Release operator"}


def responsible(event):
    return event.get("unblocker") or board_status.UNBLOCKER[event["stage"]]


def published_event(issue):
    path = worker.endpoint(f"issues/{issue['number']}/comments")
    pages = json.loads(worker.gh("api", "--paginate", "--slurp", path))
    for page in pages:
        for comment in page:
            body = comment["body"]
            if comment["user"]["login"] != worker.OWNER or not body.startswith(board_status.MARKER):
                continue
            current = body.split("<details>", 1)[0]
            stage = re.search(r"^\*\*Sprint status · ([\w-]+)\*\*$", current, re.M)
            if not stage or stage[1] not in board_status.COLUMNS:
                continue
            reason = re.split(r"^Next action:|^Responsible:", current[stage.end():], maxsplit=1, flags=re.M)[0].strip()
            recorded = re.search(r"^Finance Lab sprint controller · (\d{4}-\d{2}-\d{2}T[0-9:+.Z-]+)$", current, re.M)

            def field(label):
                match = re.search(r"^" + label + r": (.+)$", current, re.M)
                return match[1].strip() if match else "See " + comment.get("html_url", issue.get("html_url", "issue status comment"))

            pr = re.search(r"\[(?:Pull request|PR #\d+)\]\((https://[^)]+)\)", current, re.I)
            owner = field("Responsible")
            tag = re.search(r"^<!-- finance-lab:executor=(product|infrastructure|release) -->$", current, re.M)
            lane = tag[1] if tag else None
            if not lane and recorded:
                lane = "product"
            if not lane:
                lane = next((key for key, name in EXECUTORS.items() if name.lower() in owner.lower()), None)
            return dict(stage=stage[1], at=comment.get("updated_at") or (recorded[1] if recorded else None),
                        controller_at=recorded[1] if recorded else None, lane=lane, actor=worker.OWNER,
                        reason=reason, next_action=field("Next action"), unblocker=owner,
                        pr=pr[1] if pr else None)
    return None


def show_event(event):
    stage = event["stage"]
    print(f"  {event.get('at') or 'Time unavailable'}  {stage}  ({board_status.COLUMNS[stage]})")
    print(f"  Reported by {event['actor']} | Responsible: {responsible(event)}")
    print(f"  {event['reason']}\n  Next: {event['next_action']}")
    pr = event.get("pr")
    if pr and re.fullmatch(r"https://github\.com/" + re.escape(worker.REPO) + r"/pull/[1-9][0-9]*", pr):
        print(f"  {pr}  {pr}/checks")


def reported_at(event):
    stamp = event.get("at")
    return dt.datetime.fromisoformat(stamp.replace("Z", "+00:00")) if stamp else dt.datetime.min.replace(tzinfo=dt.timezone.utc)


def same_publication(checkpoint, published):
    return (checkpoint.get("at") == published.get("controller_at")
            and all(checkpoint.get(key) == published.get(key) for key in ("stage", "reason", "next_action", "pr"))
            and responsible(checkpoint) == responsible(published))


def latest_product_event(local, published, history=()):
    if not local or not published:
        return local or published
    if any(same_publication(checkpoint, published) for checkpoint in [local, *history]):
        return local
    return published if reported_at(published) > reported_at(local) else local


def render(root, numbers, now, timeline=None, lanes=None, published=None):
    heartbeat = root / "heartbeat.json"
    if heartbeat.exists():
        at = dt.datetime.fromisoformat(json.loads(heartbeat.read_text())["at"])
        age = now - at
        status = "fresh" if dt.timedelta() <= age <= dt.timedelta(minutes=15) else "stale"
        print(f"Last product worker poll: {at.isoformat()} ({status})")
    else:
        print("Last product worker poll: unknown")
    decisions = []
    for number in sorted(numbers):
        path = root / f"{number}.json"
        state = json.loads(path.read_text()) if path.exists() else {}
        lane = (lanes or {}).get(number, "product")
        local = state.get("progress")
        history = state.get("history", [])
        remote = (published or {}).get(number)
        foreign = remote and remote.get("lane") and remote["lane"] != lane
        current_report = None if foreign else remote
        event = latest_product_event(local, current_report, history) if lane == "product" else current_report
        print(f"\nhttps://github.com/{worker.REPO}/issues/{number}")
        if timeline is not None:
            for prior in history:
                show_event(prior)
            if local and event is not local:
                show_event(local)
            if foreign and not any(same_publication(e, remote) for e in [*history, local] if e):
                show_event(remote)
        if lane != "product":
            print("  Operator heartbeat unavailable.")
        if not event and (lane != "product" or foreign):
            name = EXECUTORS[lane]
            print(f"  queued  (Todo) | Responsible: {name}")
            print(f"  Next: {name} checks prerequisites and claims the issue.")
            continue
        if not event:
            print("  Awaiting controller report")
            continue
        show_event(event)
        if board_status.COLUMNS[event["stage"]] == "Blocked":
            decisions.append(f"#{number}  {responsible(event)}: {event['next_action']}")
    if timeline is None:
        print("\nHuman decisions")
        print("\n".join(decisions) or "None reported")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--notifications", action="store_true", help="Read current owner notices on this Mac")
    modes.add_argument("--timeline", type=int, help="View retained reports for one issue")
    args = parser.parse_args()
    if args.notifications:
        owner_notifications.show_inbox(worker.ROOT, worker.REPO)
        return
    lanes = {}
    published = {}
    if args.timeline is None:
        pages = json.loads(worker.gh("api", "--paginate", "--slurp", worker.endpoint(
            f"issues?state=open&creator={worker.OWNER}&per_page=100")))
        today = dt.datetime.now(dt.timezone(dt.timedelta(hours=3))).date()
        numbers = []
        for page in pages:
            for issue in page:
                for lane in worker.START_FIELDS:
                    if worker.eligible(issue, today, lane):
                        numbers.append(issue["number"])
                        lanes[issue["number"]] = lane
                        published[issue["number"]] = published_event(issue)
                        break
    else:
        if args.timeline < 1:
            parser.error("Issue number must be positive")
        numbers = [args.timeline]
        issue = worker.api(worker.endpoint(f"issues/{args.timeline}"))
        headings = worker.START_HEADING.findall((issue.get("body") or "").replace("\r", ""))
        if issue["user"]["login"] == worker.OWNER and len(headings) == 1:
            lanes[args.timeline] = next(lane for lane, heading in worker.START_FIELDS.items() if heading == headings[0])
            published[args.timeline] = published_event(issue)
    render(worker.ROOT, numbers, dt.datetime.now(dt.timezone.utc), args.timeline, lanes, published)


if __name__ == "__main__":
    main()
