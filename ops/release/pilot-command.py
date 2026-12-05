#!/usr/bin/python3
"""Root-owned forced SSH command on the production VM."""
from datetime import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
from urllib.request import urlopen
from zoneinfo import ZoneInfo

UNIT = "finance-budget-backup.service"
RECEIPT = re.compile(r"Weekly budget backup verified\. Object key: "
                     r"(database/sqlite/\d{8}T\d{6}Z-([0-9a-f]{64})\.sqlite\.age) SHA-256: \2")
STATE = Path("/var/lib/finance-budget-release")
PROMOTE = "/usr/local/libexec/finance-budget/promote-verified"


def output(*args):
    return subprocess.check_output(args, text=True)


def fresh_backup():
    cursor = output("journalctl", "--show-cursor", "-n", "1", "-o", "cat", "--no-pager").splitlines()[-1]
    if not cursor.startswith("-- cursor: "):
        raise ValueError("Missing journal cursor")
    started = time.time()
    subprocess.run(["systemctl", "start", UNIT], check=True)
    subprocess.run(["journalctl", "--sync"], check=True)
    lines = output("journalctl", "--after-cursor", cursor.removeprefix("-- cursor: "),
                   "_SYSTEMD_UNIT=" + UNIT, "-o", "json", "--no-pager").splitlines()
    matches = [m for line in lines if (m := RECEIPT.fullmatch(json.loads(line).get("MESSAGE", "")))]
    if len(matches) != 1:
        raise ValueError("Expected one fresh verified backup")
    key, digest = matches[0].groups()
    stamp = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(started))
    if key.split("/")[-1][:16] < stamp:
        raise ValueError("Snapshot predates trigger")
    return {"key": key, "sha256": digest}


def parse_command(command):
    parts = command.split()
    if len(parts) < 2 or not re.fullmatch(r"[1-9]\d{0,19}-[1-9]\d{0,6}", parts[1]):
        raise ValueError("Invalid release attempt")
    if parts[0] == "backup" and len(parts) == 2:
        return parts
    if (parts[0] == "deploy" and len(parts) == 7 and re.fullmatch(r"v\d+\.\d+\.\d+", parts[2])
            and re.fullmatch(r"[0-9a-f]{40}", parts[3])
            and all(re.fullmatch(r"[0-9a-f]{64}", item) for item in parts[4:])):
        return parts
    raise ValueError("Invalid operation")


def approved_release():
    day = datetime.now(ZoneInfo("Europe/Moscow")).isocalendar()
    url = ("https://raw.githubusercontent.com/finance-lab-project/backend/main/"
           f"ops/release/windows/{day.year}-W{day.week:02}.json")
    with urlopen(url, timeout=10) as response:
        return json.loads(response.read(8192))


def main():
    os.umask(0o077)
    op, attempt, *args = parse_command(os.environ.get("SSH_ORIGINAL_COMMAND", ""))
    STATE.mkdir(mode=0o700, exist_ok=True)
    with (STATE / "lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        receipt = STATE / (attempt + ".json")
        if op == "backup":
            if receipt.exists():
                raise ValueError("Attempt already used")
            data = fresh_backup()
            with receipt.open("x") as dest:
                json.dump(data, dest)
            print(json.dumps(data))
            return
        tag, commit, jar_digest, previous_digest, snapshot_digest = args
        approved = approved_release()
        if (tag, commit, jar_digest, previous_digest) != tuple(
            approved[k] for k in ("tag", "commit", "jar_sha256", "previous_jar_sha256")
        ):
            raise ValueError("Candidate is not authorized on protected main")
        if not receipt.is_file() or not 0 <= time.time() - receipt.stat().st_mtime < 3600:
            raise ValueError("Missing or expired backup")
        with tempfile.TemporaryDirectory(dir=STATE) as td:
            jar = Path(td) / "candidate.jar"
            with jar.open("xb") as dest:
                while block := sys.stdin.buffer.read(1024 * 1024):
                    dest.write(block)
                    if dest.tell() > 256 * 1024 * 1024:
                        raise ValueError("Candidate exceeds 256 MiB")
            with jar.open("rb") as src:
                if hashlib.file_digest(src, "sha256").hexdigest() != jar_digest:
                    raise ValueError("Candidate digest mismatch")
            # Private ingress fencing and authenticated acceptance are site-specific.
            # The adapter pins the baseline and rechecks the live snapshot under
            # the write fence before changing a binary or accepting new writes.
            subprocess.run([PROMOTE, attempt, tag, commit, jar_digest, previous_digest,
                            snapshot_digest, str(jar), str(receipt)], check=True,
                           stdout=sys.stderr)
        print("DEPLOYED", attempt, tag, commit, jar_digest)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, IndexError, subprocess.SubprocessError):
        sys.exit("Production operation held; consult the private operator record.")
