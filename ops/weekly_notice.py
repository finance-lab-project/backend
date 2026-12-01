"""Submit the weekly operator's final outcome once per Moscow maintenance window."""
import argparse
import datetime as dt
import os
import re
import sqlite3
import subprocess
from email.message import EmailMessage
from pathlib import Path

OUTCOMES = {
    "released": ("Verified", "Released and verified", "release verification"),
    "no-candidate": ("Verified", "No candidate", "candidate selection"),
    "backup-failed": ("Failed", "Deferred", "backup verification"),
    "deployment-failed": ("Verified", "Failed", "deployment or post-deployment verification"),
}
SENDMAIL = "/usr/sbin/sendmail"


def submit(window, outcome, state_dir, recipient_file=None, sink=None):
    date = dt.date.fromisoformat(window)
    if date.isoformat() != window or date.weekday() != 5:
        raise ValueError("Use the ISO date of the scheduled Moscow Saturday.")
    backup, release, stage = OUTCOMES[outcome]
    reference = f"weekly/{window}"
    message = EmailMessage()
    if sink is None:
        address = recipient_file.read_text().strip()
        if not re.fullmatch(r"[a-zA-Z0-9_.+%-]+@[a-zA-Z0-9.-]+", address):
            raise ValueError("Configure one plain private recipient address.")
    else:
        address = "owner@example.invalid"
    message["To"] = address
    message["Subject"] = f"Finance Lab weekly maintenance · {window}"
    message["Message-ID"] = f"<finance-lab.weekly.{window}@finance-lab.invalid>"
    message.set_content(f"Moscow maintenance window: {window}\nBackup: {backup}\n"
                        f"Release: {release}\nStage: {stage}\nPrivate operations record: {reference}\n")

    state_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    # Development receipts must never suppress a real notification.
    database = "sink.sqlite" if sink is not None else "mail.sqlite"
    with sqlite3.connect(state_dir / database) as db:
        db.execute("CREATE TABLE IF NOT EXISTS notices "
                   "(window TEXT PRIMARY KEY, outcome TEXT NOT NULL, status TEXT NOT NULL)")
        db.execute("BEGIN IMMEDIATE")
        previous = db.execute("SELECT outcome, status FROM notices WHERE window=?", (window,)).fetchone()
        if previous:
            if previous[0] != outcome:
                raise ValueError("Conflicting final outcome for this window. Check its private record.")
            if previous[1] == "submitted":
                return "Already submitted"
            raise ValueError("Delivery is unconfirmed. Reconcile the Message-ID with the private mail queue.")
        db.execute("INSERT INTO notices VALUES (?, ?, 'reserved')", (window, outcome))
        db.commit()
        try:
            if sink is None:
                subprocess.run([SENDMAIL, "-oi", "-t"], input=bytes(message), check=True,
                               timeout=60, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            else:
                sink.mkdir(mode=0o700, parents=True, exist_ok=True)
                with (sink / f"{window}.eml").open("xb") as output:
                    output.write(bytes(message))
        except FileNotFoundError:
            db.execute("DELETE FROM notices WHERE window=?", (window,))
            db.commit()
            raise
        db.execute("UPDATE notices SET status='submitted' WHERE window=?", (window,))
    return "Submitted"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("window", help="Scheduled Saturday in Europe/Moscow (YYYY-MM-DD)")
    parser.add_argument("outcome", choices=OUTCOMES)
    parser.add_argument("--state-dir", type=Path, required=True)
    dest = parser.add_mutually_exclusive_group(required=True)
    dest.add_argument("--recipient-file", type=Path)
    dest.add_argument("--sink", type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    try:
        print(submit(**vars(args)))
    except (OSError, sqlite3.Error, subprocess.SubprocessError) as exc:
        parser.exit(1, f"Notification handoff failed ({type(exc).__name__}). Check the private record.\n")
    except ValueError as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
