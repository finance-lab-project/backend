"""Render the latest private operations signals for node_exporter's textfile collector."""
import argparse
import datetime as dt
import json
import os
import subprocess
import tempfile
import time
from pathlib import Path


def read_backup():
    result = subprocess.run(["systemctl", "show", "finance-budget-backup.service",
                             "--property=Result,ExecMainExitTimestamp,LoadState"],
                            capture_output=True, check=True, text=True,
                            env={**os.environ, "TZ": "UTC", "LC_ALL": "C"})
    fields = dict(line.split("=", 1) for line in result.stdout.splitlines())
    if fields["LoadState"] != "loaded" or not fields["ExecMainExitTimestamp"]:
        return {}
    end = dt.datetime.strptime(fields["ExecMainExitTimestamp"], "%a %Y-%m-%d %H:%M:%S UTC")
    return {"pilot_backup_finished_seconds": int(end.replace(tzinfo=dt.timezone.utc).timestamp()),
            "pilot_backup_success": int(fields["Result"] == "success")}


def heartbeat(path):
    at = dt.datetime.fromisoformat(json.loads(path.read_text())["at"].replace("Z", "+00:00"))
    if at.tzinfo is None or not 0 < at.timestamp() <= time.time():
        raise ValueError("invalid heartbeat")
    return int(at.timestamp())


def publish(directory, heartbeat_path):
    try:
        values = read_backup()
    except (ValueError, KeyError, OSError, subprocess.SubprocessError):
        values = {}
    try:
        values["pilot_agent_heartbeat_seconds"] = heartbeat(heartbeat_path)
    except (TypeError, ValueError, KeyError, AttributeError, OSError):
        pass
    with tempfile.NamedTemporaryFile(mode="w", dir=directory, delete=False) as temp:
        for name, value in values.items():
            temp.write(f"{name} {value}\n")
    os.chmod(temp.name, 0o640)
    os.replace(temp.name, directory / "operations.prom")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("textfile_directory", type=Path)
    parser.add_argument("heartbeat_copy", type=Path)
    args = parser.parse_args()
    publish(args.textfile_directory, args.heartbeat_copy)
