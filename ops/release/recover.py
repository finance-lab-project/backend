"""Verify the exact encrypted backup in a disposable off-VM recovery directory."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def recover(receipt, directory):
    data = json.loads(receipt.read_text())
    digest = data["sha256"]
    if not re.fullmatch(r"[a-f0-9]{64}", digest) or not re.fullmatch(
        r"database/sqlite/\d{8}T\d{6}Z-" + digest + r"\.sqlite\.age", data["key"]
    ):
        raise ValueError("Invalid backup receipt")
    identity = directory / "identity"
    reference = directory / "reference.json"
    identity.write_text(os.environ["RECOVERY_AGE_IDENTITY"])
    reference.write_text(os.environ["RECOVERY_REFERENCE"])
    archive = directory / "snapshot.age"
    snapshot = directory / "snapshot.sqlite"
    copy = directory / "recovered.sqlite"
    subprocess.run(["aws", "--endpoint-url", os.environ["S3_ENDPOINT"], "s3", "cp",
                    "s3://" + os.environ["BACKUP_BUCKET"] + "/" + data["key"], archive,
                    "--only-show-errors"], check=True)
    with archive.open("rb") as src:
        if hashlib.file_digest(src, "sha256").hexdigest() != digest:
            raise ValueError("Stored object digest mismatch")
    subprocess.run(["age", "-d", "-i", identity, "-o", snapshot, archive], check=True)
    tool = Path(__file__).resolve().parents[1] / "budget-snapshot.py"
    for args in (["check", snapshot, "--reference", reference], ["create", snapshot, copy],
                 ["check", copy, "--reference", reference]):
        subprocess.run([sys.executable, tool, *args], check=True, stdout=subprocess.DEVNULL)
    with snapshot.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


if __name__ == "__main__":
    os.umask(0o077)
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as td:
        print(recover(Path(sys.argv[1]), Path(td)))
