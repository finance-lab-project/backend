"""Select a transferred sprint issue, with one outstanding owner per repository."""
import argparse
import json
import re
import subprocess
from datetime import datetime, timezone

ORG = "finance-lab-project"
LEGACY = "finance-lab"
LEDGER = "repos/finance-lab-project/backend/issues/5/comments"
TRACKS = (
    (235, "frontend"), (241, "frontend"), (246, "backend"), (208, "frontend"),
    (209, "frontend"), (210, "frontend"), (242, "frontend"), (238, "docs"),
    (239, "observability"), (247, "docs"), (244, "observability"),
    (212, "frontend"), (217, "frontend"), (227, "frontend"),
)
START = datetime(2026, 12, 5, 3, tzinfo=timezone.utc)
END = datetime(2026, 12, 12, 21, tzinfo=timezone.utc)
CLAIM = re.compile(r"<!-- finance-lab:split-claim:v1 legacy=(\d+) issue=(https://github\.com/[\w./-]+) -->")
READY, CLAIMED, REVIEWED = "copilot:ready", "codex:claimed", "copilot:reviewed"


def api(path, *, paginate=False, body=None):
    command = ["gh", "api"]
    if paginate:
        command.extend(["--paginate", "--slurp"])
    if body is not None:
        command.extend(["--method", "POST", "-f", "body=" + body])
    value = json.loads(subprocess.check_output([*command, path], text=True))
    return [item for page in value for item in page] if paginate else value


def labels(issue):
    return {entry["name"] for entry in issue["labels"]}


def offered(issue):
    names = labels(issue)
    return (issue["state"] == "open" and not issue["assignees"] and READY in names
            and not names.intersection({CLAIMED, REVIEWED})
            and not any("blocked" in name.lower() for name in names))


def transferred(number, repo, read, *, allow_pending=False):
    issue = read(f"repos/{ORG}/{LEGACY}/issues/{number}")
    if "url" in issue and issue.get("message") == "Moved Permanently":
        prefix = f"https://api.github.com/repos/{ORG}/{repo}/issues/"
        if not issue["url"].startswith(prefix) or not issue["url"][len(prefix):].isdigit():
            raise ValueError(f"Unexpected transfer for legacy #{number}")
        issue = read(issue["url"].removeprefix("https://api.github.com/"))
    if allow_pending and issue.get("html_url") == f"https://github.com/{ORG}/{LEGACY}/issues/{number}":
        return None
    # gh may already have followed an official permanent redirect.
    if issue["html_url"] != f"https://github.com/{ORG}/{repo}/issues/{issue['number']}":
        raise ValueError(f"Transfer of legacy #{number} to {repo} is unverified")
    if "pull_request" in issue:
        raise ValueError(f"Expected an issue for legacy #{number}")
    return issue


def outstanding_ledger(comments, issues):
    for comment in comments:
        author = comment["user"]
        if author["login"] != "github-actions[bot]" or author["type"] != "Bot":
            continue
        match = CLAIM.match(comment["body"])
        if not match:
            continue
        number = int(match[1])
        if number not in dict(TRACKS):
            raise ValueError(f"Unknown issue in authenticated claim: #{number}")
        if number not in issues:
            continue
        issue = issues.get(number)
        if not issue:
            raise ValueError(f"Outstanding claim cannot be reconciled with legacy #{number}")
        if issue["html_url"] != match[2]:
            raise ValueError("An existing claim refers to a different issue")
        if REVIEWED not in labels(issue):
            return comment
    return None


def original_pickup_drained(read):
    repo = f"repos/{ORG}/{LEGACY}"
    workflow = repo + "/actions/workflows/copilot-sprint-pickup.yml"
    if not read(repo)["archived"] and read(workflow)["state"] != "disabled_manually":
        return False
    for state in ("queued", "in_progress", "waiting", "requested", "pending"):
        if read(f"{workflow}/runs?status={state}&per_page=1")["total_count"]:
            return False
    return True


def choose(read, repository=None, *, preview=False):
    if not preview and not original_pickup_drained(read):
        return None, "Original selector remains active or has an unfinished pickup run."
    tracks = {n: repo for n, repo in TRACKS if repository is None or repo == repository}
    issues = {n: transferred(n, repo, read, allow_pending=True) for n, repo in tracks.items()}
    pending = outstanding_ledger(read(LEDGER + "?per_page=100", paginate=True), issues)
    if pending:
        return None, "Resume the existing handoff and record its acceptance: " + pending["body"].splitlines()[0]
    for repo in [LEGACY, *sorted(set(tracks.values()))]:
        for label in (CLAIMED, READY):
            entries = read(f"repos/{ORG}/{repo}/issues?state=all&labels={label.replace(':', '%3A')}&per_page=100", paginate=True)
            for item in entries:
                if "pull_request" in item or REVIEWED in labels(item):
                    continue
                if repo == LEGACY and repository and dict(TRACKS).get(item["number"], repository) != repository:
                    continue
                if CLAIMED in labels(item) or (label == READY and (item["state"] == "closed" or item["assignees"])):
                    return None, f"Resume the existing handoff at {item['html_url']}."
    for number, repo in tracks.items():
        issue = issues[number]
        if issue is None or not offered(issue):
            continue
        if number == 241:
            preflight = transferred(237, "backend", read, allow_pending=True)
            if not preflight or not issues.get(235) or REVIEWED not in labels(issues[235]):
                continue
            if (preflight["state"], preflight.get("state_reason")) != ("closed", "completed"):
                evidence = read(f"repos/{ORG}/backend/issues/{preflight['number']}/comments?per_page=100", paginate=True)
                if not any(entry["user"]["login"] == "anton415" and
                           entry["body"].startswith("<!-- finance-lab:preflight:241:accepted -->") and
                           re.search(r"https://github\.com/finance-lab-project/(frontend|backend)/actions/runs/\d+", entry["body"])
                           for entry in evidence):
                    continue
        path = f"repos/{ORG}/{repo}/issues/{issue['number']}"
        events = read(path + "/timeline?per_page=100", paginate=True)
        if any(link.get("pull_request") and link.get("state") == "open"
               for event in events for link in [(event.get("source") or {}).get("issue") or {}]):
            continue
        deps = read(path + "/dependencies/blocked_by?per_page=100", paginate=True)
        if any(dep["state"] == "open" for dep in deps):
            continue
        if not offered(read(path)):
            return None, "Readiness changed during selection."
        return (number, issue["html_url"]), "Eligible transferred handoff."
    return None, "No eligible sprint handoff."


def in_sprint_window():
    return START <= datetime.now(timezone.utc) < END


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--claim", action="store_true")
    parser.add_argument("--repository", choices=sorted({repo for _, repo in TRACKS}))
    args = parser.parse_args()
    if args.claim and not in_sprint_window():
        print("Outside the Moscow sprint window.")
        return
    selected, reason = choose(api, args.repository, preview=not args.claim)
    print(reason)
    if selected and not args.claim:
        print("Read-only probe selected", selected[1])
    if selected and args.claim:
        number, url = selected
        marker = f"<!-- finance-lab:split-claim:v1 legacy={number} issue={url} -->"
        if not in_sprint_window():
            print("Sprint window closed during selection. Skipping claim.")
            return
        if not original_pickup_drained(api):
            print("Original selector resumed during selection. Skipping claim.")
            return
        if not in_sprint_window():
            print("Sprint window closed before claim. Skipping claim.")
            return
        comment = api(LEDGER, body=marker + "\nGitHub Actions selected " + url + " for the hosted Codex worker.")
        if comment["body"].splitlines()[0] != marker or comment["user"]["login"] != "github-actions[bot]":
            raise ValueError("GitHub did not confirm the intended claim")
        print(comment["html_url"])


if __name__ == "__main__":
    main()
