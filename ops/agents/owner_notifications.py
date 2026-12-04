"""Owner notices derive from the sprint controller's private checkpoints."""
import json
import subprocess
import sys


KINDS = {
    "review": "Ready for review",
    "done": "Completed",
    "verification": "Verification requested",
    "blocked": "Blocked",
    "conflict": "Branch conflict",
    "owner": "Owner action needed",
    "sign-in": "Sign-in needed",
}
HUMAN = {"blocked", "conflict", "owner", "sign-in"}

# Pass all issue content as arguments, never as AppleScript source.
BANNER_SCRIPT = """on run argv
    display notification (item 2 of argv) with title (item 1 of argv)
end run"""


def notice_kind(stage, previous_stage):
    if stage == "queued" and previous_stage in HUMAN:
        return "Owner prompt cleared"
    return KINDS.get(stage)


def message(repo, number, event, current):
    lines = [f"https://github.com/{repo}/issues/{number}"]
    if event.get("pr"):
        lines.append(event["pr"])
    if current:
        lines.append(event["reason"])
        lines.append(f"{event['unblocker']}: {event['next_action']}")
    else:
        lines.append("Superseded. See the issue for the current action.")
    return "\n".join(lines)


def checkpoints(root):
    for path in sorted(root.glob("[0-9]*.json")):
        if path.stem.isdecimal():
            yield path, json.loads(path.read_text())


def show_inbox(root, repo):
    for path, state in checkpoints(root):
        current = state.get("progress", {})
        if current.get("notice"):
            print(f"#{path.stem} · {current['notice']}")
            print(message(repo, path.stem, current, True), end="\n\n")


def mac_banner(title, body):
    subprocess.run(["/usr/bin/osascript", "-e", BANNER_SCRIPT, "--", title, body],
                   check=True, timeout=10)


def dispatch(root, repo, save, send=mac_banner):
    # Called under the existing controller lock, after checkpoint updates.
    for path, state in checkpoints(root):
        current = state.get("progress", {})
        for event in [*state.get("history", []), current]:
            if not event.get("notice") or event.get("banner_attempted"):
                continue
            title = f"Finance Lab #{path.stem} · {event['notice']}"
            body = message(repo, path.stem, event, event is current)
            # Notification Center has no acknowledgement query. Reserve one banner
            # attempt before sending. The notice itself stays in the checkpoint.
            event["banner_attempted"] = True
            save(path, state)
            try:
                send(title, body)
            except OSError as error:
                # The process could not start. Retry on the next poll.
                del event["banner_attempted"]
                save(path, state)
                print(f"Could not start owner notification for #{path.stem}: {type(error).__name__}",
                      file=sys.stderr)
            except subprocess.SubprocessError as error:
                print(f"Owner banner for #{path.stem} unconfirmed ({type(error).__name__}). "
                      "The local inbox retains the notice.", file=sys.stderr)
